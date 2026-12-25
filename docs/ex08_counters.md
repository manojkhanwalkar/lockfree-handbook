# Example 8: Contended counters

## 1. What you will learn

You will count with many threads in four ways and see why the "obvious" lock-free loop is the slowest under contention. A plain compare-and-set (CAS) loop, the same loop with backoff, one fetch-and-add instruction, and a counter with one cell per thread all get the right answer; they differ in how often threads collide. **Progress guarantee:** `PlainCas` and `BackoffCas` are lock-free; `FetchAdd` and `Striped` are wait-free (where the hardware provides fetch-and-add). **AMP chapters:** 5 and 7.

## 2. The problem

`count++` on a shared field is three steps (read, add, write), so two threads can read the same value and one increment is lost. A lock fixes that, but a thread paused while holding it stops everyone. A CAS loop fixes both, yet under heavy contention many threads read the same value, one wins the CAS, and the others waste their work and try again, while the one cache line holding the counter bounces between cores.

## 3. The idea

Imagine one scoreboard in a busy room. With a CAS loop, everyone reads the score, walks to the board, and writes score + 1 only if the board still shows what they read; otherwise they walk back and read again. With backoff, losers wait a random moment before the next walk, so fewer people crowd the board. With fetch-and-add, the board has a button that adds one for you, so nobody is ever turned away. With striping, every person has a private tally sheet and the total is found by adding the sheets: nobody shares anything while counting.

The price of striping is in reading: adding the sheets takes time, and people may add to sheets you have already read.

## 4. Code structure

| Class | What it does |
|---|---|
| `Counter` | The interface: `increment(me)`, `sum()`, `failedCas()`, `name()`. |
| `PlainCas` | One `AtomicLong`; CAS loop, retry at once. Lock-free. |
| `BackoffCas` | The same loop, but waits a random growing time after a failed CAS. Lock-free. |
| `FetchAdd` | One `getAndIncrement`. Wait-free. |
| `Striped` | Adapter over `StripedCounter`; the worker id is the slot id. Wait-free. |
| `handbook.common.structures.StripedCounter` | The shared structure: an `AtomicLongArray` with cells 16 `long`s apart; `add(slot, delta)`, `sum()`. |
| `Demo` | Throughput and failed CAS per success at 1, 2, 4 and max threads, then the torn `sum()`. |

From `handbook.common` it uses `Hook` and `Backoff`. The tests also use `LinChecker`, `StallTest`, `Workers` and `Config`.

## 5. Code walkthrough

**PlainCas.increment** (verbatim):

```java
  public void increment(int me) {
    while (true) {
      // Step 1: private copy of the current value. Others may change it from now on.
      long seen = value.get();

      // Test hook: a stall test may freeze us between reading and publishing.
      hook.at("increment.beforeCas");

      // Step 2: publish seen + 1, but only if the value is still what we read.
      // LINEARIZATION POINT: when this CAS succeeds the increment has happened.
      if (value.compareAndSet(seen, seen + 1)) {
        return;
      }

      // The CAS failed: another thread got in first and our copy is stale. Count the failure and
      // go round again with a fresh read, immediately. Nothing was published, so nothing is lost.
      failures.increment();
    }
  }
```

A failed CAS is never an error: it says another increment won, so we read again. We count the failure only so the demo can show contention.

**BackoffCas** has the same loop; its failure path differs (verbatim):

```java
      failures.increment();
      if (backoff == null) {
        backoff = new Backoff();
      }
      backoff.backoff();
    }
```

The `Backoff` object is created only after the first loss, so the uncontended path allocates nothing.

**FetchAdd.increment** is one line, `value.getAndIncrement()`: the hardware makes the add succeed, so there is no loop at all.

**StripedCounter.add** (verbatim):

```java
  public void add(int slot, long delta) {
    Objects.checkIndex(slot, slots);
    // Test hook: a stall test may freeze us here; no other thread waits for us.
    hook.at("add.beforeAdd");
    // LINEARIZATION POINT: one atomic add on a cell nobody else writes to (when slots are unique).
    // It cannot fail and cannot be undone by others, so there is no retry.
    cells.getAndAdd(cellIndex(slot), delta);
  }
```

Slot `i` lives at index `i * 16`. Sixteen `long`s are 128 bytes, so two threads' cells never share a 64-byte cache line (otherwise neighbouring cells would still fight over one line: false sharing).

**StripedCounter.sum** (verbatim):

```java
  public long sum() {
    long total = 0;
    for (int slot = 0; slot < slots; slot++) {
      // Each read is atomic by itself, but the cells are read one after another. An add to a cell
      // we already passed, or to one we have not reached, changes only part of the picture.
      total += cells.get(cellIndex(slot));
      // Test hook: lets a test change the counter between two cell reads, deterministically.
      hook.at("sum.afterCell");
    }
    return total;
  }
```

## 6. Picture it

```
 FetchAdd / PlainCas                 StripedCounter (cells 16 longs apart)
   all threads write ONE cell          slot 0        slot 1        slot 2
   value: [ 41 ]                      [ 17 ......][ 12 ......][ 12 ......]   sum = 41
```

Two threads on `PlainCas`:

```
Thread 1                        Thread 2                       value
read 5                                                         5
                                read 5                         5
CAS(5, 6) succeeds  <-- LP                                     6
                                CAS(5, 6) fails (value is 6)   6
                                failures++, read 6
                                CAS(6, 7) succeeds  <-- LP     7
```

And the pitfall, `sum()` racing with a move of one unit between two cells (the total is always 1):

```
sum() reads cell 0 = 0
                         add(0, +1);  add(1, -1)      cells are now [1, 0]
sum() reads cell 1 = 0
sum() returns 0          (the counter never held 0)
```

## 7. Why it is correct

**Linearization points.** `PlainCas` and `BackoffCas` increment at the successful CAS; `FetchAdd` at its `getAndIncrement`; `Striped` at the `getAndAdd` on the caller's cell. `sum()` of the single-cell versions is one read, so it linearizes there.

**`Striped.sum()`.** If no increment overlaps it, the result is exact. If increments of +1 overlap it, each cell only grows, so the result is at least the total when the call began and at most the total when it ended. The total goes up one unit at a time, so it equalled the result at some instant in between: with +1 increments it is still linearizable, and the tests check this with `LinChecker`. With mixed deltas (for example `add(1, -1)`) it is not: `Demo` scenario 2 and `StripedCounterTest` show a total of 0 that never existed. Compare example 4, whose snapshot is atomic.

**Progress.** A CAS in `PlainCas` or `BackoffCas` fails only because another increment succeeded, so some thread always finishes (lock-free), but one thread may lose forever. `FetchAdd` and `Striped` take at most one step per call whatever others do (wait-free); a test counts hook calls to show exactly one step per increment, and stall tests freeze one thread, then three of four, and show the rest still finish.

## 8. Run it

```
java -cp target/classes handbook.ex08_counters.Demo
```

Sample output (numbers vary):

```
handbook.seed=-4006763555423256774 (replay with -Dhandbook.seed=-4006763555423256774)
== Scenario 1: throughput and CAS failures, seed -4006763555423256774
   1 threads  PlainCas   48,518,641 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.000
   1 threads  BackoffCas 30,220,866 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.000
   1 threads  FetchAdd   73,709,893 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.000
   1 threads  Striped    47,983,551 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.000
   2 threads  PlainCas   12,654,072 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.134
   2 threads  BackoffCas 81,736,792 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.000
   2 threads  FetchAdd   50,684,854 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.000
   2 threads  Striped    70,963,570 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.000
   4 threads  PlainCas   5,737,360 ops/s (indicative only, not a benchmark)  failed CAS per success: 1.085
   4 threads  BackoffCas 88,803,608 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.001
   4 threads  FetchAdd   51,210,865 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.000
   4 threads  Striped    74,797,274 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.000
   8 threads  PlainCas   5,879,372 ops/s (indicative only, not a benchmark)  failed CAS per success: 1.692
   8 threads  BackoffCas 39,164,662 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.075
   8 threads  FetchAdd   45,957,234 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.000
   8 threads  Striped    109,245,084 ops/s (indicative only, not a benchmark)  failed CAS per success: 0.000
== Scenario 2: sum() is not an atomic snapshot ==
  sum with nothing running: 1
  sum while the unit moves between cells: 0 (it was always 1)
  sum after the move finished: 1
OK
```

What to notice: with one thread nobody fails. As threads are added, `PlainCas` fails more CASes per success than it succeeds (1.085 at 4 threads) while `BackoffCas` almost never fails, and `FetchAdd` and `Striped` never retry. Throughput figures are indicative only: do not conclude from them that one version always wins. The final lines show the torn `sum()`.

## 9. Common mistakes

- **`count++` on a plain or volatile field:** reads and writes are separate, so increments are lost.
- **CAS against a fresh read:** `compareAndSet(value.get(), seen + 1)` always agrees with the current value and silently loses updates; use the value you read.
- **Retrying without backoff under heavy load:** works, but the threads waste most of their attempts.
- **Striping without spacing the cells:** neighbouring cells share a cache line and you get false sharing.
- **Sharing a slot between running threads:** `getAndAdd` stays correct, but the cell is contended again.
- **Treating `Striped.sum()` as a snapshot:** while adds (especially negative ones) run, it can return a total that never existed. Use it at quiet moments, or build a real snapshot (example 4).

## 10. When to use it

The nearest JDK class is `java.util.concurrent.atomic.LongAdder`, which stripes cells dynamically and is the right choice in real code; use `AtomicLong` when you need one exact value on every read (a sequence number, for example). Its `sum()` has the same weak snapshot behaviour as here.

## 11. Try it yourself

1. Change `StripedCounter.STRIDE` to 1 and compare the Demo's 8-thread throughput (indicative only). Then restore it.
2. Add `decrement` to `Counter`. Which versions stay exact, and what can `Striped.sum()` return now?
3. Give `PlainCas` a `Backoff` that parks immediately and watch failed CAS per success change.
