# Example 11: The Treiber stack

## 1. What you will learn

You will build a stack that many threads can push to and pop from at once, with no lock. One compare-and-set (CAS) on a single reference is the whole trick. **Progress guarantee:** lock-free (`peek` is wait-free). **AMP chapter:** 11.

## 2. The problem

A stack guarded by one lock is simple, but a thread that is paused while holding the lock (preempted, or stuck in a garbage-collection pause) stops every other thread. A naive stack with no lock is worse: two threads that both read the top and both write the new top silently lose one push, or return the same element twice.

## 3. The idea

Think of a stack of plates with one sign-up sheet that says which plate is on top. To add a plate, you note the current top, put your plate on it, and then change the sheet **only if the sheet still says what you noted**. If someone else changed the sheet meanwhile, your plate is on an old pile: take it back, look again, and retry. Nobody ever waits for another person to finish; a failed attempt always means someone else succeeded.

That "change only if unchanged" step is compare-and-set. Everything private (building the node, reading the node below) happens before it; the CAS is the single moment the change becomes visible.

## 4. Code structure

| Class | What it does |
|---|---|
| `TreiberStack<T>` | The stack. One `AtomicReference<Node<T>> top`; `push`, `pop`, `peek`. |
| `TreiberStack.Node<T>` | Private immutable cell: a value and the node below it. |
| `Demo` | Forces one CAS failure and retry, then runs a mixed load. |

From `handbook.common` it uses `Hook` (pause points for stall tests) and `Backoff` (wait a little after a failed CAS). The tests also use `LinChecker`, `Conservation`, `StallTest`, `Workers` and `Config`.

## 5. Code walkthrough

**Push** (`TreiberStack.push`, comments trimmed):

```java
while (true) {
  Node<T> seen = top.get();                 // 1. copy the current top
  Node<T> node = new Node<>(value, seen);   // 2. build the node privately
  hook.at("push.beforeCas");                // test pause point
  // LINEARIZATION POINT: when this CAS succeeds the value is on the stack.
  if (top.compareAndSet(seen, node)) {      // 3. publish if top is unchanged
    return;
  }
  if (backoff == null) {                    // CAS failed: ease off, retry
    backoff = new Backoff();
  }
  backoff.backoff();
}
```

**Pop** (`TreiberStack.pop`, comments trimmed):

```java
while (true) {
  Node<T> seen = top.get();
  // LINEARIZATION POINT (empty case): the read above saw null.
  if (seen == null) {
    return null;
  }
  Node<T> below = seen.next;                // immutable, so safe to read
  hook.at("pop.beforeCas");
  // LINEARIZATION POINT: when this CAS succeeds the value has left the stack.
  if (top.compareAndSet(seen, below)) {
    return seen.value;
  }
  // ... the CAS failed: back off and retry (same lazy Backoff as push)
}
```

**Peek** is one read of `top`. A failed CAS is never an error: it only says the top moved, so we read again. Backoff is created lazily, so the uncontended path allocates nothing extra.

## 6. Picture it

```mermaid
flowchart LR
  subgraph Before
    T1[top] --> C1[C] --> B1[B] --> A1[A]
  end
  subgraph "push(D) building"
    T2[top] --> C2[C] --> B2[B] --> A2[A]
    D2[D] -.next.-> C2
  end
  subgraph After
    T3[top] --> D3[D] --> C3[C] --> B3[B] --> A3[A]
  end
```

Two threads pushing at once (a CAS fails and retries):

```
Thread 1                       Thread 2                      top
read top = C                                                 C
build X -> C                   read top = C                  C
                               build Y -> C
CAS(C, X) succeeds  <-- LP                                   X
                               CAS(C, Y) fails (top is X)    X
                               back off, read top = X
                               build Y -> X
                               CAS(X, Y) succeeds  <-- LP    Y
```

## 7. Why it is correct

**Linearization points.** A push or a non-empty pop takes effect at its successful CAS; an empty pop and a `peek` take effect at their read of `top`. Each is a single atomic step inside the call, so the calls can be put in one order that obeys real time and the LIFO rules. The tests check this with `LinChecker` against a stack model.

**Why the CAS is safe.** Nodes never change after construction, so if `top` still equals the node we read, the stack below it is exactly what we read. The classic ABA problem (top goes A, B, A again but with different contents below) cannot happen: Java's garbage collector will not reuse node `A` while we hold a reference to it, and a re-pushed value gets a fresh node. Example 9 shows ABA when nodes are pooled.

**Progress.** A CAS fails only if another push or pop succeeded in between, so in every step at least one thread finishes: lock-free. A thread frozen before its CAS holds nothing, so it blocks nobody (the stall tests freeze threads at `push.beforeCas` and `pop.beforeCas`). One thread can in theory lose every race forever, which is why this is lock-free and not wait-free.

## 8. Run it

```
java -cp target/classes handbook.ex11_treiber.Demo
```

Sample output (throughput and counts vary):

```
== Scenario 1: one forced CAS failure and retry ==
  push attempt 1: about to CAS
  (rival pushes 99 now, so the top changes under us)
  push attempt 2: about to CAS
  push attempt 3: about to CAS
  pops: 1, 99, then null
handbook.seed=-7365726750930486818 (replay with -Dhandbook.seed=-7365726750930486818)
== Scenario 2: mixed load, 8 threads, seed -7365726750930486818
treiber push/pop: 931,187 ops/s (indicative only, not a benchmark)
  popped during run: 79803, left on stack: 80197
OK
```

What to notice: attempt 1 is the push that loses, because a rival push (attempt 2) moved the top during the hook. Attempt 3 is the retry, which lands `1` on top of `99`, so `1` pops first. In scenario 2, popped plus left over equals everything pushed, with no duplicates.

## 9. Common mistakes

- **Using `set` instead of `compareAndSet`:** a concurrent push is overwritten and lost.
- **Reading `top` twice:** re-reading `top.get()` for the CAS's expected value makes the CAS always agree with the current top, hiding interference and losing items. Use the one value you read.
- **Mutable nodes:** if `next` could change, `below` might be stale even though `top` matches.
- **Pooling nodes without a guard:** brings back ABA (see example 9).
- **Retrying without backoff:** works, but many threads hammer one cache line.
- **Treating `peek` as a reservation:** the top can change right after you read it.

## 10. When to use it

The nearest JDK class is `java.util.concurrent.ConcurrentLinkedDeque` (use `push`/`pop`). Prefer it in real code. A single-top stack is a contention hot spot, so under heavy load see the elimination stack (example 12).

## 11. Try it yourself

1. Remove the backoff and compare the Demo's throughput with 8 threads (indicative only).
2. Add a `size()` method that reads `top` once and then walks the list. At which instant is its answer exact, and what does it cost? Why would the same walk go wrong if nodes were reused, as in example 9?
3. Replace `Node` with a pooled, reusable node and write a test that triggers ABA.
