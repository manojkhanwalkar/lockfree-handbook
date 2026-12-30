# Example 11: The Treiber stack

> **Before you start.** Level: intro. Read first: [example 1](ex01_progress.md). Terms used: [CAS loop](glossary.md#cas-loop), [node](glossary.md#node), [lock-free](glossary.md#lock-free), [linearization point](glossary.md#linearization-point), [ABA](glossary.md#aba).

## 1. What you will learn

You will build a stack that many threads can push to and pop from at once, with no lock. One compare-and-set (CAS) on a single reference is the whole trick. **Progress guarantee:** lock-free (`peek` is wait-free). **AMP chapter:** 11.

## 2. The problem

A stack is a chain of nodes and one shared variable, `top`. Without any protection, two pushes can overwrite each other:

| Step | Thread 1 pushes X | Thread 2 pushes Y | `top` |
|---|---|---|---|
| 1 | reads top = C | | C |
| 2 | | reads top = C | C |
| 3 | writes top = X (X points to C) | | X |
| 4 | | writes top = Y (Y points to C) | Y |

The stack is now Y, C. **X is lost**, although its push returned normally. Two pops can go wrong in the same way and return the same element twice.

One lock around the stack fixes this. But a thread that stalls while it holds the lock stops every other thread.

## 3. The idea

Think of a stack of plates and one sheet of paper that says which plate is on top. To add a plate:

1. Note which plate the sheet names.
2. Prepare your plate so that it will sit on that one.
3. Change the sheet to name your plate, **only if it still says what you noted**.

If someone changed the sheet meanwhile, step 3 fails. You look again and start over. Nobody waits for another person to finish, and a failed attempt always means that someone else succeeded.

Step 3 is a **compare-and-set** (CAS). Everything before it is private. The CAS is the single moment at which the change becomes visible.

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

**Peek** is one read of `top`.

A failed CAS is not an error. It only says that the top moved, so we read again. The `Backoff` object is created after the first failure, so a push or pop that wins at once allocates nothing extra for it.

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

**Where each call takes effect (linearization points).**

- A push, or a pop that returns a value: its successful CAS.
- A pop that finds the stack empty, and a `peek`: the read of `top`.

Each is one atomic step inside the call. So the calls can be put in one order that respects real time and the last-in, first-out rule. The tests check this with `LinChecker` against a stack model.

**Why the CAS is safe.** Nodes never change after construction. So if `top` still equals the node we read, the stack below it is exactly what we read.

**Why there is no ABA problem.** ABA means that `top` goes from A to B and back to A, with different contents below. That cannot happen here. The garbage collector will not reuse node A while we hold a reference to it, and pushing the same value again creates a fresh node. Example 9 shows ABA with pooled nodes.

**Progress: lock-free.** A CAS fails only if another push or pop succeeded in between, so some call always finishes. A thread frozen before its CAS holds nothing and blocks nobody; the stall tests freeze threads at `push.beforeCas` and `pop.beforeCas`. One thread can in theory lose every race forever. That is why the stack is lock-free and not wait-free.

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

What to notice:

- **Scenario 1.** Attempt 1 is the push that loses, because a rival push (attempt 2) moved the top during the pause. Attempt 3 is the retry. It lands `1` on top of `99`, so `1` pops first.
- **Scenario 2.** Popped plus left over equals everything pushed, with no duplicates.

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
