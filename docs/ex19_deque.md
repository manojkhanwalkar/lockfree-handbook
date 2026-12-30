# Example 19: Work-stealing deque

Package `handbook.ex19_deque`. Source: `Demo.java` here, and the structure itself, `WorkStealingDeque.java`, in `handbook.common.structures` (example 20 reuses it).

> **Before you start.** Level: advanced. Read first: [example 2](ex02_spsc.md) for the circular array, [example 11](ex11_treiber.md) for the CAS. Terms used: [CAS](glossary.md#cas), [volatile](glossary.md#volatile), [ABA](glossary.md#aba), [wait-free](glossary.md#wait-free), [linearization point](glossary.md#linearization-point). A *deque* is a queue with two ends.

## 1. What you will learn

You will build the queue of tasks that one worker owns while other workers steal from it. The owner pushes and pops at one end, and thieves take from the other end. They compete only when a single item is left.

**Progress guarantee:** mixed, per method.

- `pop` and one `steal` attempt are wait-free.
- `push` is wait-free; it takes longer when the buffer grows, because it copies the items.
- A thief that retries after `Aborted` is lock-free.

**AMP chapter:** 16.

## 2. The problem

In a work-stealing scheduler every worker has its own queue of tasks. A worker that runs out of work takes a task from another worker's queue. The owner uses its queue all the time; stealing is rare.

With one lock per queue, a thief that holds the lock delays the owner, the very thread that should be fastest. Without any protection, the last item can be taken twice:

| Step | Owner: `pop()` | Thief: `steal()` | Items |
|---|---|---|---|
| 1 | sees one item, X | | X |
| 2 | | sees one item, X | X |
| 3 | takes X | | |
| 4 | | takes X too | |

A good deque makes the owner's work cheap and puts all the competition into this one spot.

## 3. The idea

Picture a stack of papers on a desk.

- **The owner** works from the top: newest paper first, which is likely still in the processor's cache.
- **Colleagues** who need work take the *bottom* paper: the oldest, which is often the biggest job.
- **When exactly one paper is left**, both may grab it. One atomic step, a CAS, decides who keeps it. The loser walks away.

In code, two indices run along a circular array. Careful with the names, which are upside down compared with the desk:

| Index | Whose end | Written by | Direction |
|---|---|---|---|
| `bottom` | the owner's | only the owner | up and down |
| `top` | the thieves' | anyone, only by CAS | only forward |

Because `top` never goes back, a CAS on it cannot suffer from ABA.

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

**push.**

1. Read `bottom` (only the owner writes it, so it cannot be out of date) and `top`.
2. If the array is full, copy the live items `top..bottom-1` into an array twice as big and publish that with a volatile write.
3. Write the item, then publish it with the volatile write of `bottom`.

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

- **More than one item left** (`b > t`): there is nothing to compete for, and `pop` returns at once.
- **Exactly one item left** (`b == t`): the owner tries the same CAS on `top` as a thief would. Whatever the result, the deque is empty afterwards, so `bottom` ends up at `t + 1`.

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

**Where each call takes effect (linearization points).**

| Call | Linearization point |
|---|---|
| `push` | the volatile write `bottom = b + 1`; a new buffer, if needed, is published before it |
| `pop`, more than one item left | the volatile write `bottom = b`; a thief reads `top` before `bottom`, so after this write it can no longer reach index `b` |
| `pop`, last item, CAS succeeds | that CAS on `top` |
| `pop`, last item, CAS fails (returns `null`) | just after the thief's successful CAS that took the item, which lies inside the `pop` call |
| `pop`, empty deque | the read of `top` that showed `top > b` |
| `steal` returns `Stolen` | its successful CAS on `top` |
| `steal` returns `Aborted` or `Empty` | no single point; see below |

**What `Aborted` and `Empty` tell you.** Only that this call took nothing. There is no single instant at which the deque is certainly in a given state.

- `Aborted` is a failed CAS: another thread moved `top` since this call read it. The deque may well still hold items.
- `Empty` means that `bottom`, when read, was not above the `top` read earlier. That is exact, with one exception. `pop` lowers `bottom` *before* its CAS. A thief that looks inside that window reports `Empty` although the owner is about to get the item. The demo shows it.

The tests use a matching model: a stolen item must be the oldest, a popped item the newest, and `Empty` and `Aborted` are always allowed.

**Progress.**

- `pop` is wait-free: no loop, and at most one CAS, whose failure is not retried.
- One `steal` attempt is wait-free for the same reason. A loop that retries after `Aborted` is lock-free, because an abort means that another thread's CAS on `top` succeeded.
- `push` has no retry loop and waits for nobody. When the buffer is full it copies the live items, at most `maxCapacity` steps. So it is wait-free, but not constant time.

The stall tests freeze thieves inside `steal`, and the owner inside `push` and `pop`, and check that the others still finish. A stall test can refute a progress claim; it cannot prove one.

**Why a slow thief is safe.** Growing copies the items; it never moves or clears them. A thief that read the old buffer still finds its item there. Its CAS on `top` succeeds only if nobody has taken that index, and since `top` only grows, an old `t` can never succeed.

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

What to notice:

- **Scenario 3** forces the last-item race both ways with pause points, so it prints the same every run. The late thief's `Empty` is the window described in section 7.
- **Scenario 4.** The seed and the three counts differ per run. Popped plus stolen is always 200,000.

## 9. Common mistakes

- **Writing `bottom` with release order instead of volatile in `pop`.** The owner writes `bottom` and then reads `top`. With only release order, the processor may do the read before the write becomes visible. Then owner and thief can both read old values and both take the last item. On x86 the 20-round stress test (`everyItemIsTakenExactlyOnceOverManyRounds`) caught this in 4 of 4 runs here (`item N taken 2`). That depends on timing and is not guaranteed; other hardware or compiler choices can miss it. The real check is jcstress (the optional extension in the build order) or an ARM machine.
- **Reading `bottom` before `top` in `steal`.** The thief might see a `bottom` that is older than the owner's lowering of it.
- **Reading the item after the CAS.** The owner may have reused the slot.
- **Overwriting or clearing the old buffer when growing.** A slow thief reads it.
- **Letting two threads push or pop.** Only one thread may own the deque.
- **Treating `Aborted` as "empty".** Items may remain; retry or pick another victim.
- **Expecting a popped or stolen item to be freed at once.** Its slot keeps a reference until it is overwritten or the buffer is replaced.

## 10. When to use it

Prefer the JDK classes in real code. `ConcurrentLinkedDeque` is a lock-free deque that lets every thread work at both ends, and pays for that. `ForkJoinPool` uses a work-stealing deque of this kind inside every worker. Use this one to learn, or when you build a scheduler where one thread owns each queue (example 20).

## 11. Try it yourself

1. Build a deque with `new WorkStealingDeque<>(2, 8, Hook.NONE)`, push nine items and read the exception. Which item is lost, and which are still there?
2. Add a `stealHalf` that takes several items in one CAS by moving `top` by more than one. What must you check about `bottom`?
3. Run the concurrent scenario with `-Dhandbook.threads=2` and with 16. How do the aborted-steal counts change, and why?
