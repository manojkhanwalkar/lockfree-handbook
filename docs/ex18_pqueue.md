# Example 18: Skip list priority queue

Package `handbook.ex18_pqueue`. Source: `SkipListPriorityQueue.java`, `Demo.java`, `StaleWalk.java`. The skip list it uses is `handbook.common.structures.LockFreeSkipList`, taught in [example 17](ex17_skiplist.md).

> **Before you start.** Level: core, but it uses the skip list of [example 17](ex17_skiplist.md), so read sections 1 to 3 there first. Terms used: [quiescently consistent](glossary.md#quiescently-consistent), [linearizable](glossary.md#linearizable), [weakly consistent](glossary.md#weakly-consistent), [history](glossary.md#history), [lock-free](glossary.md#lock-free).

## 1. What you will learn

You will build a priority queue from the lock-free skip list: `removeMin` walks from the front and claims the first free entry. You will see why this is only **quiescently consistent**, not linearizable, and you will reproduce a history that no sequential queue can explain.

**Progress guarantee:** `add` and `removeMin` are lock-free. **AMP chapter:** 15.

## 2. The problem

A priority queue must give back the smallest item. Three simple designs fall short:

- **A heap with a lock** works, but one stalled thread stops everyone.
- **A sorted lock-free list** has the smallest item at its front, but each add searches about `n / 2` nodes.
- **A set** cannot hold two items of the same priority.

We want fast adds, duplicates, and removers that never wait for each other.

## 3. The idea

People wait at a ticket window, each with a number. The lowest number is served first. Several clerks walk down the line from the front. Each puts a hand on the first person whom nobody else has touched. A clerk who finds a hand already there moves on to the next person.

In code:

- **Entries.** An entry is `(priority, arrival number, value)`. The skip list sorts by priority, then by arrival number. So equal priorities are served first come, first served, and no two keys are equal.
- **Claim.** Each entry has an `AtomicBoolean`. `removeMin` walks the bottom level and tries a CAS on the flag of each free entry. Exactly one caller wins that CAS and gets the value.
- **Unlink.** The winner then removes the entry from the skip list. Others skip claimed entries, so they never wait for the winner.

**The catch.** A new person can join the line *behind* a clerk who is already walking. That clerk never looks back. Section 7 shows what this costs.

## 4. Code structure

| Class | Role |
|---|---|
| `SkipListPriorityQueue<T>` | `add(value, priority)`, `removeMin()`; diagnostics `unclaimed()` and `linked()`. Private `Entry` (priority, arrival number, value, claim flag). |
| `StaleWalk` | The scenario that shows the non-linearizable history, with the sequential model for `LinChecker`. Used by `Demo` and the tests. |
| `Demo` | Four scenarios: order, a frozen claimer, the stale walk, the queue at rest. |

Uses `handbook.common.structures.LockFreeSkipList` (`add`, `remove`, `bottomLevel`, `toList`) and from `handbook.common`: `Hook`, and in the demo and tests `StallTest`, `Workers`, `Conservation`, `History`, `LinChecker`, `Config`. Pause points: `pq.duringWalk`, `pq.afterClaim`; the skip list's `skip.*` points go to the same hook.

## 5. Code walkthrough

**Order.** Entries compare by priority, then arrival number. `Integer.compare` and not subtraction, so `Integer.MIN_VALUE` and `Integer.MAX_VALUE` work:

```java
    public int compareTo(Entry<T> other) {
      // Integer.compare, not subtraction: subtracting overflows for extreme priorities.
      int byPriority = Integer.compare(priority, other.priority);
      return byPriority != 0 ? byPriority : Long.compare(sequence, other.sequence);
    }
```

**add.** One `getAndIncrement` for the arrival number, then the skip list's `add`:

```java
  public void add(T value, int priority) {
    Objects.requireNonNull(value, "value");
    // Step 1: take an arrival number. Two adders of one priority get different numbers, so the
    // keys differ and the skip list stores both. A thread frozen after this line has taken a
    // number but published nothing, so the queue is unaffected.
    long sequence = nextSequence.getAndIncrement();
    // Step 2: link the entry. EFFECT POINT: the skip list's bottom-level CAS.
    entries.add(new Entry<>(priority, sequence, value));
  }
```

**removeMin.** Walk, skip what is claimed, claim by CAS, unlink:

```java
  public T removeMin() {
    // Step 1: a weakly consistent walk over the live bottom level, in sorted order. It never
    // writes, so a slow or frozen walker cannot hold anyone up.
    Iterator<Entry<T>> walk = entries.bottomLevel();
    while (walk.hasNext()) {
      // A stall test freezes the thread here: it has passed everything before the entry it holds,
      // so an entry inserted before that point from now on is behind it and will be missed.
      hook.at("pq.duringWalk");
      Entry<T> candidate = walk.next();
      // Step 2: claim. Another remover may have claimed it since the walk read it; skip it then.
      // The cheap read first saves a CAS on an entry we already know is taken.
      if (!candidate.claimed.get()
          // EFFECT POINT (not a linearization point): exactly one caller's CAS succeeds per entry.
          && candidate.claimed.compareAndSet(false, true)) {
        // A stall test freezes the thread here: claimed, still linked. Walkers skip it.
        hook.at("pq.afterClaim");
        // Step 3: unlink. Only the claimer calls remove, and keys are unique, so it succeeds;
        // any other thread passing this node while it is marked helps unlink it.
        entries.remove(candidate);
        return candidate.value;
      }
      // Lost the race for this entry: another remover owns it, go on to the next one.
    }
    // The walk reached the end without winning a claim. This is not a snapshot of emptiness.
    return null;
  }
```

The walk is the skip list's `bottomLevel()` iterator: sorted, weakly consistent, and it never writes. The iterator always reads one live entry ahead, before `next()` returns the current one. That is why an entry inserted in front of that position is missed.

## 6. Picture it

```
 head -> [3,s0] -> null
 walkers A and B both hold [3,s0] (frozen at pq.duringWalk)
 add(1) links [1,s1] at the front: behind A and B
 add(9) links [9,s2] at the back: ahead of A and B
 head -> [1,s1] -> [3,s0] -> [9,s2] -> null
 A loses the claim on [3,s0], walks on, finds [9,s2], never looks back at [1,s1]
```

Timeline of the demo's stale walk (queue holds 3; `W` and `L` are two removers):

```
W : removeMin ......... [holds 3] ............. claim 3 -> returns 3
L : removeMin ......... [holds 3] ............. claim 3 fails, sees 9 -> returns 9
main:                       add(1) done, add(9) done ^ release
```

## 7. Why it is correct

**What holds.**

- *Each value is returned once.* The claim CAS has one winner per entry, and only the winner unlinks it.
- *No value is lost.* `add` links the entry with the skip list's bottom CAS, and an entry leaves only after it was claimed.
- *The queue is quiescently consistent.* Whenever no call is running, it holds exactly the added values minus the removed ones. Removing from then on returns them in priority order, ties in arrival order.

The tests check this at rest: a drain after parallel adds is sorted, and parallel removal alone takes exactly the smallest `k`.

**What does not hold: linearizability.** A walker reads forward only. It sees an entry linked ahead of it and misses one linked behind it. In the timeline above, `add(1)` finishes before `add(9)` starts, yet `L` returns 9 and misses 1. Try to put the calls in one order:

1. A call that returns 9 must come before `add(1)`, because 1 was not there.
2. It must come after `add(9)`, because 9 was there.
3. But `add(1)` came before `add(9)`.

No order fits. `LinChecker` confirms this on the recorded history. That history includes the setup `add(3)`; without it the model would reject any `removeMin` that returns 3, and prove nothing. A test also checks that the model accepts a legal sequential history built in the same way.

**The claim CAS is not a linearization point.** It is where a returned value takes effect, but the claimed entry need not be the minimum at that instant. A `removeMin` that returns `null` has no single point either. Entries can be queued at every instant of the call and it can still return `null`, as one test shows.

**When does it matter?** This queue is wrong if your program needs strict order across overlapping calls, such as an event simulation that must never process time 9 while time 1 is waiting. It is fine for a scheduler or a work queue. There, an item that was missed is served next time, and exact order is only needed at rest.

**Progress: lock-free.**

- `add` takes its arrival number with one `getAndIncrement` (wait-free where the hardware provides fetch-and-add), and the skip list's `add` is lock-free.
- In `removeMin` the walk only reads, and a failed claim means that another remover claimed that entry.
- A thread frozen at `pq.duringWalk` or `pq.afterClaim` is simply skipped. The stall tests freeze a remover at each point and require three others to finish.

## 8. Run it

```
java -cp target/classes handbook.ex18_pqueue.Demo
```

```
handbook.seed=-8046395928727174686 (replay with -Dhandbook.seed=-8046395928727174686)
handbook.threads=8, seed -8046395928727174686
== Scenario 1: priority order, ties in arrival order ==
removed in order: [urgent-first, urgent-second, middle, low]
== Scenario 2: a remover frozen after its claim ==
victim claimed entry 0 and froze; the others removed 199 of the other 199 and finished: true
== Scenario 3: a walker misses a smaller entry (not linearizable) ==
queue held 3 (its add is in the history); two removers froze holding it; add(1) finished, then add(9) finished
the removers returned [3, 9]; the queue still holds [1]
a legal sequential order of these calls exists: false
Why: a removeMin that returns 9 says 1 was not there yet, but 9 only arrived after add(1) finished.
It matters when callers rely on strict order across overlapping calls (an event simulation, a merge that must never emit 9 before an available 1).
It rarely matters for a scheduler or work queue: an item still waiting is served next, and at rest the order is exact.
== Scenario 4: 8 threads add, then drain at rest ==
removed 8000 in parallel (highest priority taken 249), then the remaining 8000 in one thread (lowest priority left 250)
nothing lost, nothing removed twice; the queue is empty: true
OK
```

What to notice:

- **Scenario 1.** Priority order, with ties in arrival order.
- **Scenario 2.** A remover frozen after it claimed entry 0 stops nobody: the others removed the other 199.
- **Scenario 3.** The stale walk: the two removers return 3 and 9 while 1 is still queued.
- **Scenario 4.** The priorities taken in parallel (up to 249) are not larger than the ones left (from 250), because no add ran at the same time as the removers.

The seed and the thread count differ per run. The demo finishes in about half a second, also under `taskset -c 0`.

## 9. Common mistakes

- **Calling it linearizable.** It is quiescently consistent. A test with `LinChecker` expecting linearizability fails.
- **Treating `null` as "the queue was empty".** It means the walk found nothing to claim.
- **Using `Integer` subtraction to compare priorities.** It overflows for extreme values, and the order breaks.
- **No arrival number.** Equal priorities would be the same key; the skip list would reject the second.
- **Skipping the claim CAS.** Two walkers that hold the same entry would both return it. The parallel-removal and stall tests catch this. The stale walk catches it only sometimes: a mutant that reads the flag and then sets it survived that test in some runs.
- **Waiting for a claimed entry to leave.** The claimer may be stalled; walkers must skip it.

## 10. When to use it

The closest JDK class is `java.util.concurrent.PriorityBlockingQueue` (a lock around a heap, linearizable) and `ConcurrentSkipListMap` for a sorted map. Prefer `PriorityBlockingQueue` when you need strict order across concurrent calls or blocking `take`. Use this design when removers must not block each other and order only has to be exact at rest.

## 11. Try it yourself

1. Change the demo so `add(9)` runs before `add(1)`. What do the removers return, and is the history linearizable?
2. Make `removeMin` restart the walk from the head once if it ends with nothing claimed. Does the stale walk still return 9? Can a `removeMin` still return `null` while an entry is queued?
3. Add a `peekMin` that returns the first unclaimed value. Which of its results can be wrong, and when?
