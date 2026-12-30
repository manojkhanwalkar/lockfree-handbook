# Example 9: ABA and stamped references

> **Before you start.** Level: core. Read first: [example 11](ex11_treiber.md), the stack that this one breaks. Terms used: [ABA](glossary.md#aba), [node pool](glossary.md#node-pool), [stamp](glossary.md#stamp), [CAS](glossary.md#cas), [lock-free](glossary.md#lock-free).

## 1. What you will learn

You will make the ABA problem happen on purpose, step by step, and then fix it with a stamped reference.

**Progress guarantee:** lock-free, for both stacks. The broken one is lock-free but gives wrong answers. **AMP chapter:** 10.

## 2. The problem

A stack holds a, b, c, with a on top. Removed nodes go to a pool and are used again.

| Step | Victim (one `pop`) | Rival | Stack |
|---|---|---|---|
| 1 | reads top = a, next = b | | a, b, c |
| 2 | *frozen* | pops a | b, c |
| 3 | | pops b | c |
| 4 | | pushes x, reusing node a | a (holds x), c |
| 5 | CAS(a, b) **succeeds** | | **b**, c |

The rival had already popped b, and now it is back on the stack. Anyone who pops it gets it a second time.

The CAS asked "is the top still node a?". The answer was yes. But the real question was "has nothing changed?", and the answer to that was no. The top went from A to something else and back to A, and the CAS cannot tell. That is the **ABA problem**.

Ordinary Java stacks do not have it. Example 11 allocates a fresh node for each push, and the garbage collector never reuses a node that a thread still refers to. ABA matters when you recycle nodes yourself: in an object pool, in off-heap memory, or in C and C++.

## 3. The idea

Imagine a coat check with numbered hooks. You look at the first hook and note: "hook A first, hook B next". While you are away, the coats on A and B are collected, and a new guest's coat is hung on hook A. Your note still looks right, because hook A is first again. But hook B is empty now.

The fix is a **stamp**: a counter next to the first hook that goes up at every change. Your note now says "hook A, stamp 3". The counter says "hook A, stamp 6". They differ, so you know that your note is old.

In code, `AtomicStampedReference` keeps a reference and an `int` together, and one CAS checks and changes both.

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

**The schedule** is the one in section 2, forced with the pause point `pop.afterReadNext`. The pool hands back node `a` for the push of `x`, because it returns the oldest node first. When the victim resumes:

- **Broken stack:** its CAS from `a` to `b` succeeds, and `b` is on the stack again.
- **Stamped stack:** the stamp has moved from 3 to 6. The CAS fails, and the pop retries.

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

**The broken version is wrong.** Its CAS succeeds when it should not. `b` is popped by the rival and again later, and no legal order of the calls explains that. The tests show it under the scripted schedule every time. They do not claim that random runs hit it often.

**The stamped version is right.** Every successful push or pop raises the stamp by one. So any change between the victim's read and its CAS makes the stamp differ, and the CAS fails.

- **Linearization point:** the successful CAS, or for an empty pop the read of `null`.
- **Progress: lock-free.** A CAS fails only when another push or pop succeeded. A thread frozen at `pop.afterReadNext` holds nothing, and a stall test checks that the others finish.

**Limits of the stamp.** It is a 32-bit `int`, so it wraps after 2^32 operations. ABA is possible again only if a thread sleeps across exactly a multiple of 2^32 operations. The stamped reference also allocates a small pair object per CAS.

**What the tests cannot show.** One test counts pause-point calls: 3 reads in the broken run, 4 in the stamped run. That shows one extra round, not that no other loop exists. Random runs on the stamped stack check conservation and linearizability. They cannot prove the absence of ABA.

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
- **Reading the stamp and the node separately:** use `get(stamp)`, so that both come from one read. This algorithm happens to tolerate two reads, so do not expect a test to catch it.
- **Thinking the stamp must change on both push and pop:** a node can come back to the top only through at least one push and one pop. So raising the stamp on either alone also prevents ABA in a stack. Raising it on both is this example's choice, and the stamp-count tests pin it.
- **Assuming the stamp can never wrap:** a 32-bit stamp is a limit, not a proof.

## 10. When to use it

In Java, avoid recycling nodes and let the garbage collector handle it. When you must pool (off-heap, native interop), use a stamped or tagged reference, hazard pointers or epoch-based reclamation. `AtomicStampedReference` is in the JDK; `AtomicMarkableReference` carries a flag instead of a counter.

## 11. Try it yourself

1. Make the pool a LIFO stack and rerun the schedule: which node does `x` reuse now, and does the corruption still happen?
2. Replace the stamp with a boolean mark: does the stale CAS still fail?
3. Run the stamped stack with `-Dhandbook.threads=2` and print `nodesAllocated()`; how does it depend on the thread count?
