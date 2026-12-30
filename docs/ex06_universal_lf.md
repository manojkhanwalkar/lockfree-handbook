# Example 6: Lock-free universal construction

Package `handbook.ex06_universal_lf`. Source: `LockFreeUniversal.java`, `UniversalQueue.java`, `UniversalMap.java`, `Demo.java`.

## 1. What you will learn

You will turn any ordinary, single-threaded Java object into one many threads can share, without locks and without writing a new algorithm for it. Progress guarantee: **lock-free** (not wait-free; example 7 adds that). AMP chapter: 6.

## 2. The problem

Wrapping an `ArrayDeque` or `TreeMap` in `synchronized` is easy, but a thread descheduled inside the lock stops everyone. Designing a lock-free version of each structure by hand (examples 11 and 13) is hard and different every time. Can one construction do it for every deterministic object?

## 3. The idea

Think of a shared diary. Instead of everyone editing one page, each person only *appends* a line saying what they did ("push 5", "poll"). The order of lines is the order of events. Everyone keeps a private copy of the object and reads the diary from where they stopped, doing each line on their own copy. Because everyone replays the same lines in the same order, every copy agrees.

The only shared decision is "which line comes next". Each diary line holds a one-shot consensus cell (`OneShotCas`, shared with example 7): the first candidate proposed there wins for everybody.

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

Each thread keeps its copy and position in a `ThreadLocal`, so a call replays only the nodes added since that thread's previous call (a test counts operation runs to prove it). A thread's first call replays the whole log. `next.seq` is written after the predecessor's `next` is decided, so a node is never numbered before it is linked; all writers write the same number.

A thread that runs out of stack or memory while it replays may leave its copy half updated. That error is always passed on, and the thread's later calls are refused: a clear failure is better than answers from a wrong copy.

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

*Linearization point:* the successful `decide` that makes a call's node the successor of the last node. Every thread replays that node at that position, even if its owner freezes before replaying (the stall test dequeues the frozen thread's item from another thread).

*Why results agree:* each `next` is decided once, so there is one chain. Operations are deterministic and each copy replays the same prefix, so a copy at position *p* equals the sequential object after the first *p* operations. An operation's result is computed at its own position, so it is exactly the sequential result.

*Progress:* `decide` is one CAS with no loop. A thread repeats its loop only after the log grew by a node some other thread placed, so some call always finishes (lock-free). One thread can still lose the race for the end of the log again and again, so it is not wait-free. Nobody waits for a frozen thread: its node is already in the log.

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

Notice that scenario 3's other thread dequeues "frozen" while the victim is still frozen: the operation took effect at its `decide`. (Seed, thread count and item counts depend on your machine; the run above used `taskset -c 0`.)

## 9. Common mistakes

- **Replaying from the root on every call.** Cost grows with the whole history; keep the position between calls.
- **Operations that are not deterministic or touch outside state** (clocks, random numbers, a shared list). Replicas then diverge. Operations run once per thread that replays them.
- **Numbering a node before it is linked.** Here `seq` is diagnostic only (no decision reads it), so the order is a tidiness rule and a test pins it. It matters in designs that find the end of the log by sequence number, such as example 7's head array: a thread that sees a number but cannot find the node breaks, so set `next` first, `seq` after.
- **Letting an idle thread hold its position.** Its old position keeps the log behind it reachable. Here the instance also keeps `root`, so the log is never collected at all: memory grows with every operation ever applied (a snapshot-based variant could trim it; this example does not).

## 10. When to use it

Never for production: every thread keeps a full copy of the object, reads are logged and replayed like writes, the log is never trimmed, and a call costs time proportional to what others added since it last ran. Prefer `ConcurrentLinkedDeque`, `ConcurrentSkipListMap` or `ConcurrentHashMap`. Use this to see that lock-free is *possible* for any object, and what it costs. Per-slot padding does not apply: there is no per-thread array, each replica is its own heap object.

## 11. Try it yourself

1. Add a `size()` to `UniversalQueue`. How many lines is it? Compare with a lock-free `size()` on example 13.
2. Make an operation non-deterministic (for example add `System.nanoTime()` to the deque) and run the tests. Which fails first?
3. Freeze two threads at `universal.afterDecide` (`maxFrozen` 2). Can the others still finish?
