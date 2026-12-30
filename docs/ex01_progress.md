# Example 1: Progress guarantees side by side

> **Before you start.** Level: intro. Read first: nothing, start here. You need Java threads and what `volatile` does. Terms used: [CAS](glossary.md#cas), [fetch-and-add](glossary.md#fetch-and-add), [progress guarantee](glossary.md#progress-guarantee), [linearization point](glossary.md#linearization-point).

## 1. What you will learn

You will build the same counter three ways and freeze one thread inside each. That shows three of the four progress guarantees as running code: blocking, lock-free and wait-free. A fourth class, a consistent read of two fields, shows the remaining one: obstruction-free.

**Progress guarantees:** all four compared. **AMP chapter:** 3 (AMP is the textbook the [README](../README.md) names).

## 2. The problem

Two threads add one to a shared counter with plain reads and writes:

| Step | Thread 1 | Thread 2 | Counter |
|---|---|---|---|
| 1 | reads 5 | | 5 |
| 2 | | reads 5 | 5 |
| 3 | writes 6 | | 6 |
| 4 | | writes 6 | 6 |

Two increments, but the counter went up by one. One update is lost.

The easy fix is a lock. But a lock has a hidden cost. The thread that holds it may stall: the system takes its CPU away, or it waits for a page of memory. Then every other thread that needs the lock waits too.

"How fast is it?" does not reveal this. The useful question is: **what happens to everyone else when one thread stalls at the worst moment?**

## 3. The idea

A **progress guarantee** answers that question.

| Guarantee | Who is certain to finish when threads stall | Here |
|---|---|---|
| Blocking | Nobody: one stalled thread can stop everyone | `LockCounter` |
| Obstruction-free | A thread that eventually runs alone | `StablePair.read` |
| Lock-free | Some thread, always (one may retry forever) | `CasCounter` |
| Wait-free | Every thread, in a bounded number of its own steps | `FetchAddCounter` |

Think of a signing desk with one shared page.

- **Lock:** there is a single pen. Whoever holds it blocks the queue if they wander off.
- **CAS** (compare-and-set): everyone writes a draft in private. The only shared action is "stamp my draft if the page has not changed". If your stamp fails, someone else's succeeded, so the queue always moves.
- **Fetch-and-add:** the desk hands out numbered tickets. One step, no retry.
- **Double collect:** you want to copy two notes that belong together. You copy both, then copy both again, and trust the result only if nothing changed in between. A busy writer can keep you copying. When the writer pauses, you finish.

## 4. Code structure

| Class | What it does |
|---|---|
| `Counter` | Interface: `increment()` returns the new value, `get()` reads. |
| `LockCounter` | Blocking baseline. One `ReentrantLock` around a plain `long`. Labelled `BLOCKING BASELINE:`. |
| `CasCounter` | Lock-free. `AtomicLong`, read, add, CAS, retry. Counts failed CASes for the demo. |
| `FetchAddCounter` | Wait-free (where the hardware has fetch-and-add). One `getAndIncrement`. |
| `StablePair` | Obstruction-free consistent read of two volatile fields with version numbers (single writer per field). |
| `Demo` | Freezes one thread in each counter, then a contended run and a starved pair read. |

From `handbook.common` it uses `Hook` (pause points), `StallTest` (`Gate` freezes a thread at a point, `othersFinish` checks that the rest carry on), `Workers`, `Config` and `Stopwatch`.

The pause points are `lock.held`, `cas.beforeCas`, `fai.beforeAdd`, `pair.midCollect` and `pair.betweenCollects`.

## 5. Code walkthrough

**Lock counter** (`LockCounter.increment`): the pause point sits inside the critical section, so a frozen thread holds the lock.

```java
public long increment() {
  lock.lock();
  try {
    // The pause point sits inside the critical section: a frozen thread here holds the lock.
    hook.at("lock.held");
    // LINEARIZATION POINT: the update is done while no other thread can touch the value.
    return ++value;
  } finally {
    lock.unlock();
  }
}
```

**CAS counter** (`CasCounter.increment`): read, compute privately, publish with one CAS, retry with a fresh read if it failed.

```java
public long increment() {
  while (true) {
    // Step 1: take a private copy. Other threads may change the value from now on.
    long seen = value.get();
    // Step 2: compute the new value. Nothing is visible to others yet.
    long updated = seen + 1;
    // Test pause point: a thread frozen here has published nothing and holds nothing.
    hook.at("cas.beforeCas");
    // Step 3: publish only if the value is still what we saw.
    // LINEARIZATION POINT: when this CAS succeeds, the increment has happened.
    if (value.compareAndSet(seen, updated)) {
      return updated;
    }
    // The CAS failed: another thread incremented first, so our copy is stale and no update is
    // lost. Count it, hint to the CPU that we are spinning, and go round with a fresh read.
    failedCas.increment();
    Thread.onSpinWait();
  }
}
```

**Fetch-and-add counter** (`FetchAddCounter.increment`): no loop at all.

```java
public long increment() {
  // Test pause point: a frozen thread has done nothing yet, and there is nothing to wait for.
  hook.at("fai.beforeAdd");
  // LINEARIZATION POINT: the add cannot fail and cannot be undone, so no retry exists.
  return value.getAndIncrement() + 1;
}
```

**Pair read** (`StablePair.read`): collect both fields, collect again, compare versions. Every write raises the version of its field, so even writing the same value again is noticed.

```java
public Pair read() {
  // Collect once up front; each loop turn collects again and compares with the previous one.
  Cell a1 = first;
  hook.at("pair.midCollect");
  Cell b1 = second;
  while (true) {
    // Test pause point: a writer scheduled here changes the pair between our two collects.
    hook.at("pair.betweenCollects");
    Cell a2 = first;
    hook.at("pair.midCollect");
    Cell b2 = second;
    // Equal versions mean neither field was written between the two reads of it. The first
    // field held a1 from its first read to a2's read, the second held b1 from b1's read to b2's
    // read, and b1's read came before a2's read. LINEARIZATION POINT: any instant in between.
    if (a1.version() == a2.version() && b1.version() == b2.version()) {
      return new Pair(a1.value(), b1.value());
    }
    // Something changed, so the earlier collect may be torn. Use the newer collect as the base
    // and compare again with a fresh one. This loop ends only when a window with no writes
    // appears: that is exactly obstruction-freedom.
    a1 = a2;
    b1 = b2;
    Thread.onSpinWait();
  }
}
```

In `CasCounter`, a failed CAS is not an error. It says that another increment succeeded, so we read again. Retrying costs time, but no increment is lost.

## 6. Picture it

```mermaid
flowchart LR
  subgraph "LockCounter: thread A frozen at lock.held"
    A1[A holds the lock] --> B1[B waits]
    A1 --> C1[C waits]
  end
  subgraph "CasCounter: A frozen at cas.beforeCas"
    A2[A holds nothing] -.-> V2[(value)]
    B2[B CAS succeeds] --> V2
    C2[C CAS succeeds] --> V2
  end
```

Two threads on the CAS counter. One CAS fails and is retried. `LP` marks the linearization point, the instant at which a call takes effect:

```
Thread 1                        Thread 2                       value
read value = 4                                                 4
                                read value = 4                 4
CAS(4, 5) succeeds  <-- LP                                     5
                                CAS(4, 5) fails (value is 5)   5
                                read value = 5, CAS(5, 6) ok   6
```

Two collects of `StablePair.read` with a writer in between:

```
Reader                          Writer                         first / second
collect #1: first v0, second v0                                0 / 0
                                write(1): first, then second   1 / 1
collect #2: first v1 (changed)                                 1 / 1
retry: collect #3: v1, v1       (no write)
collects match -> return (1, 1)
```

## 7. Why it is correct

**Where each call takes effect (linearization points).**

| Method | Linearization point |
|---|---|
| `LockCounter.increment` | the update inside the critical section |
| `CasCounter.increment` | the successful CAS |
| `FetchAddCounter.increment` | the fetch-and-add |
| `StablePair.read` | any instant after the earlier collect read the second field and before the later collect read the first field |

Why the last one is right: if the versions match, both fields held exactly the returned values at that instant. Versions only grow, so seeing one twice means the field did not change in between. There is no [ABA](glossary.md#aba) problem.

**Who finishes (progress).**

- *Blocking:* a thread that stalls with the lock stops everyone. The stall test freezes one at `lock.held`, and the others time out.
- *Lock-free:* a CAS fails only because another increment succeeded. The stall test freezes threads at `cas.beforeCas`. They hold nothing, so the others finish, even when all but one thread is frozen.
- *Wait-free:* the body has no loop, so each call takes one atomic step. Precisely, it is wait-free where the hardware provides fetch-and-add; on x86 it is one `lock xadd`.
- *Obstruction-free:* if the writer changes the pair between every two collects, the reader retries forever. The test makes it retry 500 times and then lets it finish. When the writer pauses, the read returns.

**What the tests cannot show.** A stall test can refute a progress claim but never prove one, and it cannot tell lock-free from wait-free. So a second test counts pause-point passes and requires exactly one per call under contention. Even that test could not see a loop placed after the pause point. For that you read the source.

## 8. Run it

```
java -cp target/classes handbook.ex01_progress.Demo
```

Sample output (the seed, throughput and retry count vary):

```
handbook.seed=-2490700228889551242 (replay with -Dhandbook.seed=-2490700228889551242)
handbook.threads=8, seed -2490700228889551242
== LockCounter (blocking): freeze one thread at lock.held ==
  (expected: blocked threads' stack dumps may follow on stderr; they are the stalled others)
  other threads finished while it was frozen: NO (stalled)
  after release: count = 3001 (expected 3001)
== CasCounter (lock-free): freeze one thread at cas.beforeCas ==
  other threads finished while it was frozen: YES
  after release: count = 3001 (expected 3001)
== FetchAddCounter (wait-free): freeze one thread at fai.beforeAdd ==
  other threads finished while it was frozen: YES
  after release: count = 3001 (expected 3001)
== CasCounter under contention: 8 threads ==
cas increments: 7,584,446 ops/s (indicative only, not a benchmark)
  count = 800000, failed CASes (retries) = 957394
== StablePair: a writer interferes with every collect ==
  the read retried 1000 times while writes kept landing, then returned Pair[first=1000, second=1000] once the writer stopped
OK
```

What to notice:
- The lock version really stops. The three other threads cannot finish, so the demo gives up after 0.5 seconds and releases the frozen thread. After that the count is exact. The harness also prints the stuck threads' stacks (parked in `ReentrantLock.lock`) to stderr, 48 lines that are not shown here.
- The CAS and fetch-and-add versions finish with a thread frozen inside them.
- The retry count in the contended run is how often a CAS lost a race. Nothing was lost: the count is exactly 800000.
- The pair read retries 1000 times while the writer keeps writing, then returns the last pair once it stops.

## 9. Common mistakes

- **Calling a retry loop wait-free:** a CAS loop can starve one thread, so it is lock-free.
- **Reading the value again for the CAS's expected value:** the CAS then always agrees with the current value and updates are lost. Use the one value you read.
- **Calling `getAndAdd` wait-free everywhere:** only where the hardware has the instruction.
- **Comparing values, not versions, in the pair read:** a writer that stores the same value twice goes unnoticed (and A-B-A changes look like no change).
- **Returning the first collect:** it may mix an old first field with a new second field, a pair that never existed.
- **Two writers on one `StablePair` field:** the version bump is a read then a write, so two writers can reuse a version. Use one writer per field, or CAS.
- **Believing a passing stall test proves a guarantee:** it only shows it for the freeze points you chose.
- **Garbage collection pauses** stop all threads, whatever the algorithm; guarantees cover the algorithm, not the JVM.

## 10. When to use it

For a plain counter use `java.util.concurrent.atomic.AtomicLong` (`incrementAndGet`, which is the fetch-and-add version here) or `LongAdder` when many threads only add and rarely read (see example 8). Use `ReentrantLock` when the update spans several fields. For a consistent view of several fields without a lock, see the atomic snapshot (example 4).

## 11. Try it yourself

1. Add a pause point in `LockCounter.get` and freeze a reader. Do the writers stop too? Compare with `CasCounter.get`.
2. Make `StablePair` return after at most 100 collects with an empty result (`Optional`). Which guarantee did you just gain, and what does the caller lose?
3. Run the demo with `-Dhandbook.threads=2` and `-Dhandbook.threads=16`. How does the failed-CAS count change, and why?
