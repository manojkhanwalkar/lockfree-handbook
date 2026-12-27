# lockfree-handbook

25 independently runnable Java examples that teach lock-free and wait-free programming, from a single compare-and-set to a wait-free queue and multi-word CAS. The topics follow *The Art of Multiprocessor Programming*, 2nd edition (Herlihy, Shavit, Luchangco, Spear), cited as AMP. Examples 14 and 24 go beyond the book. All code is original, written from the descriptions in [`spec/`](spec/), with no runtime dependencies and Java 21 or later.

Each example has its own `main`, its own tests and a guide in `docs/`, and imports only the JDK, `handbook.common` and its own package (a test enforces this).

## Status

The foundation is in place: the Maven build with Google Java Style gates, the shared `handbook.common` harness (slots, hooks, workers, the stall test, backoff, conservation checks and a linearizability checker) and CI that runs only the examples a change affects. The examples themselves are built in the order of [`spec/build-order.md`](spec/build-order.md); the table below shows which are done.

## The examples

| # | Example | Progress | AMP chapter | Run | Guide |
|---|---|---|---|---|---|
| 1 | Progress guarantees side by side | All four compared | 3 | `java -cp target/classes handbook.ex01_progress.Demo` | [guide](docs/ex01_progress.md), done |
| 2 | Single-producer single-consumer ring | Wait-free | 3 | `java -cp target/classes handbook.ex02_spsc.Demo` | [guide](docs/ex02_spsc.md), done |
| 3 | Building stronger registers | Wait-free | 4 | `java -cp target/classes handbook.ex03_registers.Demo` | [guide](docs/ex03_registers.md), done |
| 4 | Atomic snapshot | Wait-free | 4 | `java -cp target/classes handbook.ex04_snapshot.Demo` | [guide](docs/ex04_snapshot.md), done |
| 5 | Consensus | Wait-free | 5 | `java -cp target/classes handbook.ex05_consensus.Demo` | [guide](docs/ex05_consensus.md), done |
| 6 | Lock-free universal construction | Lock-free | 6 | `java -cp target/classes handbook.ex06_universal_lf.Demo` | [guide](docs/ex06_universal_lf.md), done |
| 7 | Wait-free universal construction | Wait-free | 6 | `java -cp target/classes handbook.ex07_universal_wf.Demo` | [guide](docs/ex07_universal_wf.md), done |
| 8 | Contended counters | Mixed | 5, 7 | `java -cp target/classes handbook.ex08_counters.Demo` | [guide](docs/ex08_counters.md), done |
| 9 | ABA and stamped references | Lock-free | 10 | `java -cp target/classes handbook.ex09_aba.Demo` | [guide](docs/ex09_aba.md), done |
| 10 | Bitonic counting network | Wait-free | 12 | `java -cp target/classes handbook.ex10_counting.Demo` | [guide](docs/ex10_counting.md), done |
| 11 | Treiber stack | Lock-free | 11 | `java -cp target/classes handbook.ex11_treiber.Demo` | [guide](docs/ex11_treiber.md), done |
| 12 | Elimination backoff stack | Lock-free | 11 | `java -cp target/classes handbook.ex12_elimination.Demo` | [guide](docs/ex12_elimination.md), done |
| 13 | Michael–Scott queue | Lock-free | 10 | `java -cp target/classes handbook.ex13_msqueue.Demo` | [guide](docs/ex13_msqueue.md), done |
| 14 | Kogan–Petrank queue | Wait-free | beyond AMP | `java -cp target/classes handbook.ex14_wfqueue.Demo` | [guide](docs/ex14_wfqueue.md), done |
| 15 | Ordered list set | Lock-free; wait-free `contains` | 9 | `java -cp target/classes handbook.ex15_listset.Demo` | [guide](docs/ex15_listset.md), done |
| 16 | Split-ordered hash set | Lock-free | 13 | `java -cp target/classes handbook.ex16_hashset.Demo` | [guide](docs/ex16_hashset.md), done |
| 17 | Skip list set | Lock-free; wait-free `contains` | 14 | `java -cp target/classes handbook.ex17_skiplist.Demo` | [guide](docs/ex17_skiplist.md), done |
| 18 | Skip list priority queue | Lock-free (quiescently consistent) | 15 | `java -cp target/classes handbook.ex18_pqueue.Demo` | [guide](docs/ex18_pqueue.md), done |
| 19 | Work-stealing deque | Mixed, per method | 16 | `java -cp target/classes handbook.ex19_deque.Demo` | [guide](docs/ex19_deque.md), done |
| 20 | Work-stealing scheduler | Lock-free scheduling | 16, 18 | `java -cp target/classes handbook.ex20_scheduler.Demo` | [guide](docs/ex20_scheduler.md), done |
| 21 | Hazard pointers | Lock-free; wait-free scan | 19 | `java -cp target/classes handbook.ex21_hazard.Demo` | [guide](docs/ex21_hazard.md), done |
| 22 | Epoch-based reclamation | Wait-free `pin`; reclamation can stall | 19 | `java -cp target/classes handbook.ex22_epoch.Demo` | [guide](docs/ex22_epoch.md), done |
| 23 | Software transactional memory | Obstruction-free | 20 | `java -cp target/classes handbook.ex23_stm.Demo` | [guide](docs/ex23_stm.md), done |
| 24 | Multi-word CAS | Lock-free | beyond AMP | `java -cp target/classes handbook.ex24_mcas.Demo` | [guide](docs/ex24_mcas.md), done |
| 25 | Capstone: event pipeline | Mixed, per stage | several | `java -cp target/classes handbook.ex25_pipeline.Demo` | planned |

## Build and run

```
./mvnw -q verify                                            # build and every test (the 95% project gate)
java -cp target/classes handbook.ex13_msqueue.Demo          # one example, no Maven
java -cp target/classes handbook.RunAll                     # every demo in order, pass/fail summary (added with the capstone)
scripts/test-example.sh 13                                  # only example 13's tests and its coverage
scripts/test-example.sh changed                             # whatever your diff against origin/main affects
```

Thread count defaults to `max(4, availableProcessors())` (`-Dhandbook.threads=N`). Every run prints its random seed; replay it with `-Dhandbook.seed=N`. See [docs/testing.md](docs/testing.md) for how tests are selected.

## What Java changes about the guarantees

1. Guarantees cover the algorithm, not the JVM. Garbage collection pauses and allocation sit outside them.
2. `getAndAdd` is a single instruction on x86, but some other targets implement it as a retry loop. Call it wait-free "where the hardware provides fetch-and-add".
3. Garbage collection prevents most ABA problems, because a node cannot be reused while a thread still references it. ABA returns as soon as nodes are pooled, which examples 9, 21 and 22 do on purpose.

## Repository map

| Path | What |
|---|---|
| `spec/` | the requirements, one file per example |
| `docs/` | one guide per example, plus [`common.md`](docs/common.md) (harness API) and [`testing.md`](docs/testing.md) |
| `src/main/java/handbook/common` | harness and shared structures |
| `scripts/` | test selection, per-package coverage gate, local runner |
| `AGENTS.md` | how coding agents work in this repo |
| `DEVIATIONS.md` | every departure from the spec, with a reason |

Licence: MIT.
