# `handbook.common`: the harness

Test and demo infrastructure. It may block; it is not under study. Signatures only, so you do not need to read the sources.

| Class | API |
|---|---|
| `Config` | `int threads()` (default `max(4, cpus)`, `-Dhandbook.threads`), `long seed()` (printed once, `-Dhandbook.seed`), `Random random(String label)` (reproducible stream per label) |
| `Slots` | `new Slots(capacity)`, `int register()` (lowest free id, `IllegalStateException` when full), `void close(int id)`, `int capacity()` |
| `Hook` | `Hook.NONE`; `void at(String point)`. Algorithms take a `Hook` in their constructor and call it at the points their spec names |
| `Workers` | `Duration run(int n, Duration timeout, Workers.Body body)` where `Body.run(int id) throws Exception`. Starts all threads together, rethrows the first failure as `AssertionError`, dumps stacks to stderr on timeout |
| `StallTest` | `StallTest.Gate(String point, int maxFrozen)` is a `Hook` that freezes threads at `point` (`awaitFrozen(Duration)`, `arrivals()`, `release()`). `boolean othersFinish(Gate, int victims, Body victimBody, int others, Body otherBody, Duration timeout)` returns true if the others finished; frozen threads are always released. `others` get ids `victims..victims+others-1` |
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

`SpscRing` (taught by 2, used by 25), `AtomicSnapshot` (4, 25), `StripedCounter` (8, 25), `LockFreeSkipList` (17, 18), `WorkStealingDeque` (19, 20), `SplitOrderedSet` (16, 25). Each lives in `common.structures` from the start, its Javadoc names the teaching example, and its tests live in that example's test package.
