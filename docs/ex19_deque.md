# Example 19: Work-stealing deque

Package `handbook.ex19_deque`. Source: `Demo.java` here, and the structure itself, `WorkStealingDeque.java`, in `handbook.common.structures` (example 20 reuses it).

## 1. What you will learn

You will build the queue of tasks that one worker owns while other workers steal from it. The owner pushes and pops at one end, thieves take from the other end, and the two only compete when a single item is left. Progress guarantee: **mixed, per method**: `pop` and one `steal` attempt are wait-free, `push` is wait-free apart from the copy when the buffer grows, and a thief that retries after `Aborted` is lock-free. AMP chapter: 16.

## 2. The problem

A work-stealing scheduler gives every worker its own queue of tasks. A worker that runs out of work looks into another worker's queue and takes a task. If each queue is guarded by one lock, a thief that holds the lock slows the owner on every push and pop, and the owner is the thread that should be fastest. The owner's operations are the common case; stealing is the rare case. A good deque makes the owner's work cheap and puts all the competition into one spot.

## 3. The idea

Picture a stack of papers on a desk. The owner works from the top of the stack: newest paper first, which keeps the work warm in the cache. Colleagues who need work reach in from the *bottom* of the stack and take the oldest paper, which is usually the biggest job. The owner and a colleague only get in each other's way when there is exactly one paper left. Then they both grab it, and one single atomic step (a CAS) decides who keeps it. The loser walks away.

Two indices run along a circular array: `bottom` (the owner's end, written only by the owner) and `top` (the thieves' end, moved only by CAS and only forward). Because `top` never goes back, a CAS on it cannot suffer ABA.

## 4. Code structure

| Class | Role |
|---|---|
| `WorkStealingDeque<T>` (in `common.structures`, Javadoc names this example) | The deque: `push`, `pop` (owner only), `steal` (any thread), plus the diagnostics `size()` and `capacity()`. Its private `Buffer` is the circular array of `AtomicReferenceArray` slots. |
| `WorkStealingDeque.Steal<T>` | The three outcomes of `steal`: `Stolen(item)`, `Empty`, `Aborted`. |
| `Demo` | The two ends, growth from 4 slots, the last-item race forced both ways, and a concurrent run. |

Uses from `handbook.common`: `Hook` (pause points `deque.push.afterGrow`, `deque.pop.afterBottom`, `deque.pop.beforeCas`, `deque.steal.afterTop`, `deque.steal.afterBuffer`, `deque.steal.beforeCas`) and, in the demo, `StallTest`, `Workers` and `Config`.

**What example 20 needs to know.**

| Call | Who | Returns |
|---|---|---|
| `push(item)` | owner only | nothing. Throws `NullPointerException` for null, `IllegalStateException` when the deque already holds `maxCapacity` items (nothing changes then). |
| `pop()` | owner only | the newest item, or `null` when the deque is empty **or** a thief took the last item at the same moment. |
| `steal()` | any thread | `Stolen(item)` (the oldest item), `Empty` (saw no item) or `Aborted` (another thread took the item this call was aiming at; the deque may still hold items, so retry or try another victim). |

The class does not check which thread is the owner. Calling `push` or `pop` from two threads breaks the algorithm.

## 5. Code walkthrough

**push.** Read `bottom` (only the owner writes it, so it cannot be stale) and `top`. If the array already holds `capacity` items, copy the live items `top..bottom-1` into an array twice as big and publish it with a volatile write. Then write the item and publish it with the volatile write of `bottom`.

```java
  public void push(T item) {
    Objects.requireNonNull(item, "item");
    // ...
    long b = bottom;
    // ...
    long t = top.get();
    Buffer<T> buf = buffer;
    if (b - t >= buf.capacity()) {
      // ...
      if (buf.capacity() >= maxCapacity) {
        throw new IllegalStateException("deque is full (" + maxCapacity + " items)");
      }
      // ...
      buf = buf.grown(t, b);
      buffer = buf;
      hook.at("deque.push.afterGrow");
    }
    // ...
    buf.put(b, item);
    // ...
    bottom = b + 1;
  }
```

The old array is left alone: a slow thief may still be reading it, and the item it wants is in both arrays.

```java
    Buffer<T> grown(long top, long bottom) {
      Buffer<T> bigger = new Buffer<>(capacity() * 2);
      for (long i = top; i < bottom; i++) {
        bigger.put(i, get(i));
      }
      return bigger;
    }
```

**pop.** Lower `bottom` first, *then* read `top`. That order is the heart of the algorithm. After the write, a thief that reads `bottom` sees the item is gone; before it, a thief might already have counted it.

```java
  public T pop() {
    // ...
    long b = bottom - 1;
    // ...
    bottom = b;
    hook.at("deque.pop.afterBottom");
    long t = top.get();
    if (b < t) {
      // ...
      bottom = t;
      return null;
    }
    Buffer<T> buf = buffer;
    T item = buf.get(b);
    if (b > t) {
      // ...
      return item;
    }
    // ...
    hook.at("deque.pop.beforeCas");
    // ...
    boolean won = top.compareAndSet(t, t + 1);
    // ...
    bottom = t + 1;
    // ...
    return won ? item : null;
  }
```

With more than one item left (`b > t`) there is nothing to compete for and `pop` returns at once. With exactly one (`b == t`) the owner CASes `top` like a thief would, and whatever the result `bottom` ends up at `t + 1`: the deque is empty either way.

**steal.** Read `top`, then `bottom`, then the buffer (the order matters), read the item, then CAS `top` forward.

```java
  public Steal<T> steal() {
    // ...
    long t = top.get();
    hook.at("deque.steal.afterTop");
    long b = bottom;
    if (b <= t) {
      // ...
      return empty();
    }
    // ...
    Buffer<T> buf = buffer;
    hook.at("deque.steal.afterBuffer");
    // ...
    T item = buf.get(t);
    hook.at("deque.steal.beforeCas");
    // ...
    if (top.compareAndSet(t, t + 1)) {
      return new Steal.Stolen<>(item);
    }
    // ...
    return aborted();
  }
```

Read the item *before* the CAS: after a successful CAS the owner may reuse the slot.

## 6. Picture it

Five items, capacity 8. Items are at indices 3 to 7:

```
index:    0   1   2   3   4   5   6   7
slot:     .   .   .  [a] [b] [c] [d] [e]
                      ^                  ^
                     top                bottom = 8
thieves take a, b, ...        owner pushes and pops at bottom
```

The last item, owner against thief (`bottom` is lowered first, so a thief that starts late sees an empty deque):

```
owner: pop()                          thief A: steal()          thief B: steal()
                                      t = top (0)
                                      b = bottom (1), buffer, item
b = 0; bottom = 0
t = top (0): b == t, one item left
                                                                t = top (0)
                                                                b = bottom (0): Empty
CAS top 0 -> 1: succeeds (owner wins)
bottom = 1                            CAS top 0 -> 1: fails: Aborted
return item
```

If thief A's CAS came first, the owner's CAS would fail, `pop` would return `null`, and `bottom` would still be set to `t + 1`.

## 7. Why it is correct

**Linearization points** (the moment a call takes effect):

- `push`: the volatile write `bottom = b + 1`. A new buffer, if needed, is published before it.
- `pop` with more than one item left: the volatile write `bottom = b`. A thief reads `top` before `bottom`, so after this write it can no longer reach index `b`.
- `pop` of the last item: the successful CAS on `top`. If the CAS fails, the thief's successful CAS took the item, and the `null` result takes effect just after it, inside the `pop` call. On an empty deque it is the read of `top` that showed `top > b`.
- `steal` that returns `Stolen`: the successful CAS on `top`.
- `steal` that returns `Aborted` or `Empty` takes nothing and has **no single point where the deque is certainly in a given state**. `Aborted` is the failed CAS: another thread moved `top` since this call read it, so the deque may well still hold items. `Empty` is the read of `bottom` that was not above the earlier read of `top`. It is exact, except that `pop` lowers `bottom` *before* its CAS: a thief that starts inside that window reports `Empty` although the owner is about to get the item (the demo shows it). So treat both as "this call took nothing". The tests check this with a model in which a stolen item must be the oldest, a popped item the newest, and `Empty` and `Aborted` are always allowed.

**Progress.**

- `pop` is wait-free: no loop, and at most one CAS whose failure is not retried.
- One `steal` attempt is wait-free for the same reason. A loop that retries after `Aborted` is lock-free: an abort means some other thread's CAS on `top` succeeded.
- `push` has no retry loop and never waits for another thread. When the buffer is full it copies the live items, at most `maxCapacity` steps, so it is wait-free but not constant time.
- The stall tests freeze thieves inside `steal`, and the owner inside `push` and inside `pop`, and check that the others still finish. A stall test can refute a progress claim; it cannot prove one.

**Why a slow thief is safe.** Growing copies; it never moves or clears. A thief that read the old buffer still finds its item there, and its CAS on `top` succeeds only if nobody has taken that index. `top` only grows, so a stale `t` can never succeed.

## 8. Run it

```
java -cp target/classes handbook.ex19_deque.Demo
```

```
handbook.seed=-365881403438809099 (replay with -Dhandbook.seed=-365881403438809099)
handbook.threads=8, seed -365881403438809099
== Scenario 1: two ends ==
pushed a b c d; pop -> d, steal -> Stolen[item=a]
== Scenario 2: growth from 4 slots ==
capacity after push: 5->8  9->16  17->32  33->64
the owner pops them newest first: [39, 38, 37, 36, 35] ...
== Scenario 3: one item, owner against thief ==
thief froze before its CAS; owner pop -> 7
thief resumes: steal -> Aborted[]
owner froze before its CAS, bottom already lowered; a thief arriving now: Empty[]
thief A resumes (it read bottom earlier): steal -> Stolen[item=8]
owner resumes: pop -> null
== Scenario 4: 1 owner, 7 thieves, 200000 items ==
popped by the owner: 34520, stolen: 165480, aborted steals: 134967, capacity at the end: 2048
every item was taken exactly once; the deque is empty
OK
```

Scenario 3 forces both ends of the last-item race with pause points, so it prints the same every run. The late thief's `Empty` is the window described in section 7. In scenario 4 the seed and the three numbers differ per run; they always add up: popped plus stolen is 200,000.

## 9. Common mistakes

- **Writing `bottom` with release order instead of volatile in `pop`.** The owner writes `bottom` and then reads `top`; a thief reads `top` and then `bottom`. With only release ordering the CPU may let the owner's read of `top` pass its own write of `bottom`, so both sides can read old values and both take the last item. On x86 the 20-round stress test (`everyItemIsTakenExactlyOnceOverManyRounds`) caught this weakening in 4 of 4 runs here (`item N taken 2`), because x86 lets a store pass a later load and a release store emits no fence. That catch is timing-dependent, not guaranteed, and on other hardware or JIT choices the window can be missed; jcstress (the optional extension in the build order) or an ARM machine is the real check.
- **Reading `bottom` before `top` in `steal`.** The thief might see a `bottom` that is older than the owner's lowering of it.
- **Reading the item after the CAS.** The owner may have reused the slot.
- **Overwriting or clearing the old buffer when growing.** A slow thief reads it.
- **Letting two threads push or pop.** Only one thread may own the deque.
- **Treating `Aborted` as "empty".** Items may remain; retry or pick another victim.
- **Expecting a popped or stolen item to be freed at once.** Its slot keeps a reference until it is overwritten or the buffer is replaced.

## 10. When to use it

The JDK has `ConcurrentLinkedDeque`, which is a lock-free deque but lets every thread work at both ends and pays for it. `ForkJoinPool` uses a work-stealing deque of this kind inside every worker. Prefer the JDK classes in real code; use this one to learn, or when you build a scheduler where one thread owns each queue (example 20).

## 11. Try it yourself

1. Build a deque with `new WorkStealingDeque<>(2, 8, Hook.NONE)`, push nine items and read the exception. Which item is lost, and which are still there?
2. Add a `stealHalf` that takes several items in one CAS by moving `top` by more than one. What must you check about `bottom`?
3. Run the concurrent scenario with `-Dhandbook.threads=2` and with 16. How do the aborted-steal counts change, and why?
