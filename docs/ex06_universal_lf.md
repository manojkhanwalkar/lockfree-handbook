# Example 6: Lock-free universal construction

Package `handbook.ex06_universal_lf`. Source: `LockFreeUniversal.java`, `UniversalQueue.java`, `UniversalMap.java`, `Demo.java`.

> **Before you start.** Level: core. Read first: [example 5](ex05_consensus.md). Terms used: [consensus](glossary.md#consensus), [CAS](glossary.md#cas), [node](glossary.md#node), [lock-free](glossary.md#lock-free), [linearization point](glossary.md#linearization-point).

## 1. What you will learn

You will turn an ordinary, single-threaded Java object into one that many threads can share. You need no locks and no new algorithm for each object.

**Progress guarantee:** lock-free, not wait-free; example 7 adds that. **AMP chapter:** 6.

## 2. The problem

You have an `ArrayDeque` or a `TreeMap` and want to share it between threads. If two threads change it at the same time without protection, its internal pointers and counters can end up inconsistent.

- **Wrapping it in `synchronized`** is easy. But a thread that stalls inside the lock stops everyone.
- **Designing a lock-free version by hand** (examples 11 and 13) is hard, and different for every structure.

Is there one construction that works for every object? There is, if the object is **deterministic**: the same operations in the same order always give the same results.

## 3. The idea

Think of a shared diary. Nobody edits a common page. Instead:

1. Each person only *appends* a line that says what they did: "push 5", "poll".
2. Everyone keeps a private copy of the object.
3. To catch up, you read the diary from where you stopped, and do each line on your own copy.

Everyone replays the same lines in the same order. So every copy agrees.

The diary is the **log**, a linked list of operations. The only thing the threads must agree on is "which line comes next". For that, each line holds a one-shot consensus cell (`OneShotCas`, shared with example 7): the first candidate proposed there wins for everybody.

## 4. Code structure

| Class | Role |
|---|---|
| `LockFreeUniversal<S>` | The construction: `apply(Function<S, R>)` logs an operation and returns its result. Private `Node` (operation, successor cell, sequence number) and `Local` (a thread's copy and log position). |
| `UniversalQueue<T>` | An `ArrayDeque` made concurrent: two one-line operations. |
| `UniversalMap<K, V>` | A `TreeMap` made concurrent: four one-line operations. |
| `Demo` | Queue and map under load, then a thread frozen right after `decide`. |

Uses `handbook.common.structures.OneShotCas` (the per-node successor consensus, not copied) and, from `handbook.common`: `Hook` (pause point `universal.afterDecide`), and in the demo `StallTest`, `Workers`, `Conservation`, `Config`.

## 5. Code walkthrough

`apply` makes a candidate node, finds the end of the log from where this thread stopped last time, proposes the node, and replays nodes on the private copy until its own node comes up.

```java
    while (true) {
      // Step 1: look for the successor of the last node we replayed. Other threads may have
      // appended any number of nodes since our previous call.
      Node<S> next = last.next.get();
      if (next == null) {
        // Step 2: we are at the end of the log. Propose our node. LINEARIZATION POINT when the
        // returned node is ours. If another thread proposed first, we get its node back instead
        // and simply replay it; our node is still unplaced.
        hook.at("universal.beforeDecide");
        next = last.next.decide(mine);
        // A stall test freezes a thread here: its node may already be in the log, unreplayed.
        hook.at("universal.afterDecide");
      }
      // Step 3: number the node, after its predecessor's next was decided (that is, after it is
      // linked). Every thread computes the same number, so racing writes agree. HELPING: a
      // thread that finds a node whose owner is frozen numbers it, so the log stays consistent.
      next.seq = last.seq + 1;
      // Step 4: replay on our private copy. Advance the position first so an exception from our
      // own operation cannot make us replay the node twice.
      replica.position = next;
      last = next;
      try {
        if (next == mine) {
          // Our node: its result is what the caller gets.
          return op.apply(replica.state);
        }
        var unused = next.op.apply(replica.state); // result belongs to the owner
      } catch (VirtualMachineError e) {
        // THIS thread ran out of stack or memory, perhaps halfway through the operation. Our copy
        // may now differ from the others, so it must not be used again.
        replica.broken = e;
        throw e;
      } catch (Throwable e) {
        if (next == mine) {
          throw e;
        }
        // The same throwable happened on the owner's replica and went to the owner (also an
        // Error or a sneaky checked exception). It must not escape into this unrelated call.
        // Replicas stay identical because the operation is deterministic: nothing to do.
      }
      // Step 5: our node is not placed yet; look for the next successor.
    }
```

Three details:

- **Cost of a call.** Each thread keeps its copy and its position in a `ThreadLocal`. So a call replays only the nodes added since that thread's previous call; a test counts the operation runs to check this. A thread's first call replays the whole log.
- **Numbering.** `next.seq` is written after the predecessor's `next` is decided. So a node is never numbered before it is linked. Several threads may write the number, but they all write the same one.
- **Running out of memory or stack.** If this happens to a thread during a replay, its copy may be half updated. The error is always passed on, and the thread's later calls are refused. A clear failure is better than answers from a wrong copy.

## 6. Picture it

```
root --> [op1] --> [op2] --> [op3] --> null
 seq 0    seq 1     seq 2     seq 3
A: copy after op3, position [op3]          B: copy after op1, position [op1]
```

Two threads racing for the end of the log:

```
T1 apply(addLast 5)                    T2 apply(pollFirst)
last = [op3], next = null              last = [op3], next = null
decide([op3].next, n1) -> n1  (LP)     decide([op3].next, n2) -> n1   (lost)
replay n1, return                      replay n1 (not mine), loop
                                       last = [n1], next = null
                                       decide([n1].next, n2) -> n2    (LP)
                                       replay n2, return its result
```

## 7. Why it is correct

**Where a call takes effect (linearization point).** The successful `decide` that makes the call's node the successor of the last node. Every thread replays that node at that position, even if its owner freezes before replaying it. The stall test shows this: another thread dequeues the frozen thread's item.

**Why the results agree.**

1. Each `next` is decided once, so there is one chain.
2. Operations are deterministic, and every copy replays the same chain from the start. So a copy at position *p* equals the sequential object after the first *p* operations.
3. An operation's result is computed at its own position. So it is exactly the sequential result.

**Progress: lock-free.** `decide` is one CAS with no loop. A thread repeats its own loop only after the log grew by a node that some other thread placed. So some call always finishes. One thread can still lose the race for the end of the log again and again, so this is not wait-free. Nobody waits for a frozen thread, whose node is either already in the log or not needed by anyone.

## 8. Run it

```
java -cp target/classes handbook.ex06_universal_lf.Demo
```

```
handbook.seed=6561917056519076509 (replay with -Dhandbook.seed=6561917056519076509)
handbook.threads=4, seed 6561917056519076509
== Scenario 1: an ArrayDeque used by many threads ==
4 threads, 20000 items: taken 20000, left 0, none lost or duplicated
== Scenario 2: a TreeMap used by many threads ==
2000 keys, in order = true
== Scenario 3: a thread freezes right after placing its operation ==
victim frozen after decide, before replaying its own operation
another thread dequeued: frozen
victim released and finished
OK
```

What to notice: in scenario 3 the other thread dequeues "frozen" while the victim is still frozen. The victim's operation took effect at its `decide`. The seed, the thread count and the item counts depend on your machine; the run above used `taskset -c 0`.

## 9. Common mistakes

- **Replaying from the root on every call.** Cost grows with the whole history; keep the position between calls.
- **Operations that are not deterministic or touch outside state** (clocks, random numbers, a shared list). Every thread that replays an operation runs it again, so the copies would drift apart.
- **Numbering a node before it is linked.** Here `seq` is only for diagnosis and no decision reads it, so the order is a tidiness rule, pinned by a test. It matters in designs that find the end of the log by number, such as example 7. There, a thread that sees a number but cannot find the node breaks. So set `next` first, `seq` after.
- **Forgetting that the log grows.** An idle thread's old position keeps the log behind it reachable. Here the instance also keeps `root`, so the log is never collected at all: memory grows with every operation ever applied. A variant that takes snapshots could trim the log; this example does not.

## 10. When to use it

Never in production:

- every thread keeps a full copy of the object;
- reads are logged and replayed like writes;
- the log is never trimmed;
- a call costs time proportional to what others added since this thread's last call.

Prefer `ConcurrentLinkedDeque`, `ConcurrentSkipListMap` or `ConcurrentHashMap`. Use this example to see that lock-free is *possible* for any deterministic object, and what it costs.

## 11. Try it yourself

1. Add a `size()` to `UniversalQueue`. How many lines is it? Compare with a lock-free `size()` on example 13.
2. Make an operation non-deterministic (for example add `System.nanoTime()` to the deque) and run the tests. Which fails first?
3. Freeze two threads at `universal.afterDecide` (`maxFrozen` 2). Can the others still finish?
