# Example 9: ABA and stamped references

## 1. What you will learn

You will see the ABA problem happen on purpose, step by step, and fix it with a stamped reference. **Progress guarantee:** lock-free (both stacks; the broken one is lock-free but wrong). **AMP chapter:** 10.

## 2. The problem

A CAS asks "is the top still the node I read?". That answers "has anything changed?" only if a node, once removed, can never come back. If nodes are recycled, a node can leave and return, and the CAS says yes although the stack below it has changed. That is the ABA problem: the value goes A, then B, then A again, and the CAS cannot tell.

This is not a flaw in ordinary Java stacks. Example 11 allocates a fresh node per push, and the garbage collector never reuses a node while a thread still holds it, so it is safe. ABA matters when you recycle nodes yourself (an object pool, off-heap memory, C or C++).

## 3. The idea

Imagine a coat check. You hand in coat A and are told the next ticket is B. While you queue, someone collects A and B, and a new guest hands in a coat that gets the old hook A. Your ticket "A, next B" still looks valid, but B is gone. A **stamp** is a counter that goes up at every change: your ticket now says "A, stamp 3", the stack says "A, stamp 6", and the check fails.

## 4. Code structure

| Class | What it does |
|---|---|
| `PooledStack<T>` | Interface: `push`, `pop`, `snapshot` (display only), `nodesAllocated`, `describe`. |
| `PooledStackBroken<T>` | Recycles nodes through a FIFO pool; one `AtomicReference` top. Broken on purpose. |
| `PooledStackStamped<T>` | The same, with an `AtomicStampedReference` top; the stamp goes up on every successful push and pop. |
| `Schedule` | The scripted schedule (package-private), used by `Demo` and the tests. |
| `Demo` | Runs the schedule on both stacks, then a random load on the stamped one. |

From `handbook.common` it uses `Hook`, `Backoff` and `StallTest.Gate`; the tests add `LinChecker`, `Conservation`, `Workers` and `Config`. The free pool is the JDK's `ConcurrentLinkedQueue`, a first-in first-out queue, so the node popped first is the first one reused.

## 5. Code walkthrough

**The broken pop** (`PooledStackBroken.pop`, comments trimmed):

```java
Node<T> seen = top.get();
...
Node<T> below = seen.next;
hook.at("pop.afterReadNext");
// LINEARIZATION POINT: when this CAS succeeds the value has left the stack.
if (top.compareAndSet(seen, below)) {
  T value = seen.value;
  pool.add(seen); // only the successful popper recycles a node
  return value;
}
```

**The stamped pop** (`PooledStackStamped.pop`, comments trimmed):

```java
Node<T> seen = top.get(stamp);
...
Node<T> below = seen.next;
hook.at("pop.afterReadNext");
if (top.compareAndSet(seen, below, stamp[0], stamp[0] + 1)) {
  T value = seen.value;
  seen.value = null; // only the CAS winner owns seen; stale readers read value after a win
  pool.add(seen);
  return value;
}
```

**The schedule.** The stack is a, b, c (top first). A victim thread starts a pop, reads top `a` and next `b`, and is frozen at `pop.afterReadNext`. The main thread pops `a`, pops `b`, then pushes `x`; the pool hands back node `a`, so the top is `a` again (now holding `x`). The victim resumes. In the broken stack its CAS from `a` to `b` succeeds, so `b` is on the stack again after it was popped. In the stamped stack the stamp has moved from 3 to 6, the CAS fails, and the pop retries.

## 6. Picture it

```mermaid
sequenceDiagram
  participant V as Victim pop
  participant S as Stack (a, b, c)
  participant R as Rival
  V->>S: read top = a, next = b
  Note over V: frozen
  R->>S: pop a, pop b (both go to the pool)
  R->>S: push x (reuses node a)
  Note over S: top = a (holds x), next = c
  V->>S: CAS(a, b)
  alt plain reference
    S-->>V: succeeds: top = b, which is in the pool
  else stamped reference
    S-->>V: fails (stamp 3 vs 6): retry from a fresh read
  end
```

## 7. Why it is correct

**Broken version.** Its CAS succeeds when it should not, so the history has no legal order: `b` is popped by the rival and again later. The tests show this under the scripted schedule every time; they do not claim that random runs hit it often.

**Stamped version.** Every successful push or pop moves the stamp by one, so any change between the victim's read and its CAS makes the stamp differ and the CAS fails. Linearization point: the successful CAS (the read of `null` for an empty pop). Progress: lock-free, because a CAS fails only when another push or pop succeeded; a thread frozen at `pop.afterReadNext` holds nothing, and a stall test checks that the others finish. The stamp is a 32-bit int, so it wraps after 2^32 operations; ABA is possible again only if a thread sleeps across exactly a multiple of 2^32 operations. The stamped reference also allocates a small pair object per CAS.

**What the tests cannot show.** The hook-count test (3 reads in the broken run, 4 in the stamped run) shows one extra read round, not that no other loop exists. Random runs on the stamped stack check conservation and linearizability; they cannot prove the absence of ABA.

## 8. Run it

```
java -cp target/classes handbook.ex09_aba.Demo
```

Sample output (the seed and node count vary):

```
== Scenario 1: plain reference, nodes recycled (broken) ==
  start:                 top -> a -> b -> c
  victim read top=a, next=b and is frozen
  rival pops a:          top -> b -> c
  rival pops b:          top -> c
  rival pushes x (reuses a): top -> x -> c
  victim resumes, returns x: top -> b -> c
  popping the rest gives [b, c]
  b was popped by the rival and is back on the stack: corrupted
== Scenario 2: stamped reference (fixed) ==
  start:                 top -> a -> b -> c   [stamp 3]
  victim read top=a, next=b and is frozen
  rival pops a:          top -> b -> c   [stamp 4]
  rival pops b:          top -> c   [stamp 5]
  rival pushes x (reuses a): top -> x -> c   [stamp 6]
  victim resumes, returns x: top -> c   [stamp 7]
  popping the rest gives [c]
  the stale CAS failed, the victim retried, nothing was lost or doubled
handbook.seed=7557610805852754050 (replay with -Dhandbook.seed=7557610805852754050)
== Scenario 3: stamped stack under load, seed 7557610805852754050 ==
  160000 pushes used 40000 nodes; nothing lost or doubled
OK
```

What to notice: after the victim resumes, the broken stack shows `b` on top although the rival popped it, and the stamped stack shows `c`. The demo runs in about one second.

## 9. Common mistakes

- **Blaming ABA on all lock-free stacks:** with a fresh node per push and garbage collection (example 11) the problem cannot arise.
- **Recycling a node while another thread may still read it:** that is exactly the window ABA needs.
- **Reading the stamp and the node separately:** a general habit to avoid; use `get(stamp)` so both come from one read. This algorithm happens to tolerate it, so do not expect a test to catch it.
- **Thinking the stamp must change on both push and pop:** a node can come back to the top only through at least one push and one pop, so bumping on either alone also prevents ABA in a stack. Bumping on both is this example's choice, and the stamp-count tests pin it.
- **Assuming the stamp can never wrap:** a 32-bit stamp is a limit, not a proof.

## 10. When to use it

In Java, avoid recycling nodes and let the garbage collector handle it. When you must pool (off-heap, native interop), use a stamped or tagged reference, hazard pointers or epoch-based reclamation. `AtomicStampedReference` is in the JDK; `AtomicMarkableReference` carries a flag instead of a counter.

## 11. Try it yourself

1. Make the pool a LIFO stack and rerun the schedule: which node does `x` reuse now, and does the corruption still happen?
2. Replace the stamp with a boolean mark: does the stale CAS still fail?
3. Run the stamped stack with `-Dhandbook.threads=2` and print `nodesAllocated()`; how does it depend on the thread count?
