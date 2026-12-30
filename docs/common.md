# `handbook.common`: the harness

The classes that the tests and demos share: they start threads, freeze them at chosen points, and check the results. The harness itself may use locks and may wait, because it is not what the examples teach. This page lists the signatures, so you do not need to read the sources.

**Which class do I need?**

| I want to | Use |
|---|---|
| start several threads together, with a timeout | `Workers` |
| freeze a thread in the middle of an algorithm | `Hook` in the algorithm, `StallTest.Gate` in the test |
| show that the others still finish | `StallTest.othersFinish` |
| check that nothing was lost or doubled | `Conservation` |
| check that results fit some one-at-a-time order | `LinChecker` with `History` |
| give threads small ids | `Slots` |
| get repeatable random numbers | `Config.random` |
| wait a little after a lost race | `Backoff` |
| print an indicative throughput | `Stopwatch` |

The [glossary](glossary.md) explains terms such as *stall test* and *linearizable*.

## The API

| Class | API |
|---|---|
| `Config` | `int threads()` (default `max(4, cpus)`, `-Dhandbook.threads`), `long seed()` (printed once, `-Dhandbook.seed`), `Random random(String label)` (reproducible stream per label), `Random random(long seed, int thread)` (reproducible stream per thread; use it instead of `new Random(seed + id)`, whose first draws are nearly the same for every thread) |
| `Slots` | `new Slots(capacity)`, `int register()` (lowest free id, `IllegalStateException` when full), `void close(int id)`, `int capacity()` |
| `Hook` | `Hook.NONE`; `void at(String point)`. Algorithms take a `Hook` in their constructor and call it at the points their spec names |
| `Workers` | `Duration run(int n, Duration timeout, Workers.Body body)` where `Body.run(int id) throws Exception`. Starts all threads together, rethrows the first failure as `AssertionError` (also when the others then hang), dumps stacks to stderr on timeout and throws `Workers.TimeoutError` |
| `StallTest` | `StallTest.Gate(String point, int maxFrozen)` is a `Hook` that freezes threads at `point` (`awaitFrozen(Duration)`, `arrivals()`, `release()`). `boolean othersFinish(Gate, int victims, Body victimBody, int others, Body otherBody, Duration timeout)` returns true if the others finished; frozen threads are always released, and one that does not finish after its release fails the test. `others` get ids `victims..victims+others-1` |
| `Backoff` | `new Backoff()` or `new Backoff(minSpins, maxSpins)`; `backoff()` (spin with jitter, park at the cap), `reset()`, `limit()`. One instance per thread |
| `Conservation<T>` | `in(T)` before inserting, `out(T)` after removing, `check(Collection<T> leftover)` throws if anything is lost or duplicated. Items must be distinct |
| `History` | `<R> R record(int thread, Object op, Supplier<R> body)` records a timed call; `List<Call> calls()` |
| `LinChecker` | `Model<S>` with `S init()` and `Optional<S> step(S state, Object op, Object result)`; `boolean isLinearizable(List<Call>, Model<S>)`; `stress(histories, threads, callsPerThread, label, Supplier<Function<Object,Object>> structure, Function<Random,Object> nextOp, Model<S>)` runs random short histories (at most 4 threads x 5 calls; use at least 2,000). Model states must be immutable with value `equals` |
| `Stopwatch` | `new Stopwatch()`, `report(label, ops)`; output says "indicative only, not a benchmark" |

## Usage sketch: linearizability test

```java
record Push(int v) {}
record Pop() {}
LinChecker.stress(2_000, 4, 5, "treiber",
    () -> { var s = new TreiberStack<Integer>(); return op -> op instanceof Push p ? s.push(p.v()) : s.pop(); },
    r -> r.nextBoolean() ? new Push(r.nextInt(100)) : new Pop(),
    STACK_MODEL);
```

## Usage sketch: stall test

```java
var gate = new StallTest.Gate("enq.afterLink", 1);
var q = new MichaelScottQueue<Integer>(gate);
boolean ok = StallTest.othersFinish(gate, 1, id -> q.enqueue(1), 3,
    id -> { for (int i = 0; i < 1_000; i++) q.enqueue(i); }, Duration.ofSeconds(10));
assertTrue(ok);
```

## Shared structures (`common.structures`)

Structures that more than one example uses live in `common.structures`:

| Structure | Taught by | Also used by |
|---|---|---|
| `SpscRing` | [2](ex02_spsc.md) | 25 |
| `AtomicSnapshot` | [4](ex04_snapshot.md) | 25 |
| `StripedCounter` | [8](ex08_counters.md) | 25 |
| `LockFreeSkipList` | [17](ex17_skiplist.md) | 18 |
| `WorkStealingDeque` | [19](ex19_deque.md) | 20 |
| `SplitOrderedSet` | [16](ex16_hashset.md) | 25 |
| `OneShotCas` | this page | 6, 7 |

The tests of a structure live with the example that teaches it. The tests of `OneShotCas` are in `common.structures`.

### `OneShotCas<T>`: the one-shot decision cell (examples 6 and 7)

A cell that starts empty and keeps the first value anyone proposes.

- `decide(proposal)` returns the decision: your own proposal if you won, the winner's otherwise.
- `get()` returns the decision, or `null` if there is none yet.

Examples 6 and 7 put one in every node of their log. All threads that reach the node propose the node that should come next, and all agree on one. Example 5's `CasConsensus` has the same idea but needs thread ids and a slot per proposal. Here the proposal itself goes into the cell.

**Why it is wait-free.** `decide` is one compare-and-set plus at most one read, with no loop. The number of steps does not depend on other threads. So a thread frozen before its CAS cannot hold anyone up. The pause points are `oneshot.beforeDecide` and `oneshot.afterDecide`.

**Why everyone agrees.** The cell goes from `null` to a value once. So exactly one CAS succeeds, and after a failed CAS the read is sure to find the decision.

```java
public T decide(T proposal) {
  Objects.requireNonNull(proposal, "proposal");
  hook.at("oneshot.beforeDecide");
  boolean won = decision.compareAndSet(null, proposal); // LINEARIZATION POINT when it succeeds
  hook.at("oneshot.afterDecide");
  return won ? proposal : decision.get();
}
```
