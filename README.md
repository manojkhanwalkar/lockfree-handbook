# lockfree-handbook

25 independently runnable Java examples that teach lock-free and wait-free programming, from a single compare-and-set to a wait-free queue and multi-word CAS. The topics follow *The Art of Multiprocessor Programming*, 2nd edition (Herlihy, Shavit, Luchangco, Spear), cited as AMP. Examples 14 and 24 go beyond the book. All code is original, written from the descriptions in [`spec/`](spec/), with no runtime dependencies and Java 21 or later.

Each example has its own `main`, its own tests and a guide in `docs/`, and imports only the JDK, `handbook.common` and its own package (a test enforces this).

## Status

All 25 examples are merged, each with its demo, tests and guide, together with the shared `handbook.common` harness, the Maven build with Google Java Style gates and CI that runs only the examples a change affects. `handbook.RunAll` runs every demo and reports `25 passes, 0 failures` (output below). The build order is in [`spec/build-order.md`](spec/build-order.md); every departure from the spec is in [`DEVIATIONS.md`](DEVIATIONS.md).

## The examples

| # | Example | Progress | AMP chapter | Run | Guide |
|---|---|---|---|---|---|
| 1 | Progress guarantees side by side | All four compared | 3 | `java -cp target/classes handbook.ex01_progress.Demo` | [guide](docs/ex01_progress.md) |
| 2 | Single-producer single-consumer ring | Wait-free | 3 | `java -cp target/classes handbook.ex02_spsc.Demo` | [guide](docs/ex02_spsc.md) |
| 3 | Building stronger registers | Wait-free | 4 | `java -cp target/classes handbook.ex03_registers.Demo` | [guide](docs/ex03_registers.md) |
| 4 | Atomic snapshot | Wait-free | 4 | `java -cp target/classes handbook.ex04_snapshot.Demo` | [guide](docs/ex04_snapshot.md) |
| 5 | Consensus | Wait-free | 5 | `java -cp target/classes handbook.ex05_consensus.Demo` | [guide](docs/ex05_consensus.md) |
| 6 | Lock-free universal construction | Lock-free | 6 | `java -cp target/classes handbook.ex06_universal_lf.Demo` | [guide](docs/ex06_universal_lf.md) |
| 7 | Wait-free universal construction | Wait-free | 6 | `java -cp target/classes handbook.ex07_universal_wf.Demo` | [guide](docs/ex07_universal_wf.md) |
| 8 | Contended counters | Mixed | 5, 7 | `java -cp target/classes handbook.ex08_counters.Demo` | [guide](docs/ex08_counters.md) |
| 9 | ABA and stamped references | Lock-free | 10 | `java -cp target/classes handbook.ex09_aba.Demo` | [guide](docs/ex09_aba.md) |
| 10 | Bitonic counting network | Wait-free (quiescently consistent) | 12 | `java -cp target/classes handbook.ex10_counting.Demo` | [guide](docs/ex10_counting.md) |
| 11 | Treiber stack | Lock-free | 11 | `java -cp target/classes handbook.ex11_treiber.Demo` | [guide](docs/ex11_treiber.md) |
| 12 | Elimination backoff stack | Lock-free | 11 | `java -cp target/classes handbook.ex12_elimination.Demo` | [guide](docs/ex12_elimination.md) |
| 13 | Michael–Scott queue | Lock-free | 10 | `java -cp target/classes handbook.ex13_msqueue.Demo` | [guide](docs/ex13_msqueue.md) |
| 14 | Kogan–Petrank queue | Wait-free | beyond AMP | `java -cp target/classes handbook.ex14_wfqueue.Demo` | [guide](docs/ex14_wfqueue.md) |
| 15 | Ordered list set | Lock-free; wait-free `contains` | 9 | `java -cp target/classes handbook.ex15_listset.Demo` | [guide](docs/ex15_listset.md) |
| 16 | Split-ordered hash set | Lock-free | 13 | `java -cp target/classes handbook.ex16_hashset.Demo` | [guide](docs/ex16_hashset.md) |
| 17 | Skip list set | Lock-free; wait-free `contains` | 14 | `java -cp target/classes handbook.ex17_skiplist.Demo` | [guide](docs/ex17_skiplist.md) |
| 18 | Skip list priority queue | Lock-free (quiescently consistent) | 15 | `java -cp target/classes handbook.ex18_pqueue.Demo` | [guide](docs/ex18_pqueue.md) |
| 19 | Work-stealing deque | Mixed, per method | 16 | `java -cp target/classes handbook.ex19_deque.Demo` | [guide](docs/ex19_deque.md) |
| 20 | Work-stealing scheduler | Lock-free scheduling | 16, 18 | `java -cp target/classes handbook.ex20_scheduler.Demo` | [guide](docs/ex20_scheduler.md) |
| 21 | Hazard pointers | Lock-free; wait-free scan | 19 | `java -cp target/classes handbook.ex21_hazard.Demo` | [guide](docs/ex21_hazard.md) |
| 22 | Epoch-based reclamation | Wait-free `pin`; reclamation can stall | 19 | `java -cp target/classes handbook.ex22_epoch.Demo` | [guide](docs/ex22_epoch.md) |
| 23 | Software transactional memory | Obstruction-free | 20 | `java -cp target/classes handbook.ex23_stm.Demo` | [guide](docs/ex23_stm.md) |
| 24 | Multi-word CAS | Lock-free | beyond AMP | `java -cp target/classes handbook.ex24_mcas.Demo` | [guide](docs/ex24_mcas.md) |
| 25 | Capstone: event pipeline | Mixed, per stage | several | `java -cp target/classes handbook.ex25_pipeline.Demo` | [guide](docs/ex25_pipeline.md) |

## Build and run

Java 21 or later; the Maven wrapper is included, so nothing else needs installing.

```
./mvnw -q verify                                            # build and every test (the 95% project gate)
java -cp target/classes handbook.ex13_msqueue.Demo          # one example, no Maven
java -cp target/classes handbook.RunAll                     # every demo in order, pass/fail summary
scripts/test-example.sh 13                                  # only example 13's tests and its coverage
scripts/test-example.sh changed                             # whatever your diff against origin/main affects
```

`RunAll` starts each demo in its own JVM (a demo's `main` ends with `System.exit`), gives it 30 seconds, prints one line per example and a final `N passes, M failures`, and exits non-zero if any demo failed, timed out or could not start. A failing demo's last 15 lines of output are printed under its line. Real output from an 8-core machine (the same run under `taskset -c 0` also reports 25 passes, in about 16 to 19 s instead of about 9 s):

```
PASS     ex01_progress          0.8 s
PASS     ex02_spsc              0.8 s
PASS     ex03_registers         0.4 s
PASS     ex04_snapshot          0.2 s
PASS     ex05_consensus         0.3 s
PASS     ex06_universal_lf      0.2 s
PASS     ex07_universal_wf      0.2 s
PASS     ex08_counters          0.7 s
PASS     ex09_aba               0.3 s
PASS     ex10_counting          0.1 s
PASS     ex11_treiber           0.2 s
PASS     ex12_elimination       0.2 s
PASS     ex13_msqueue           0.2 s
PASS     ex14_wfqueue           0.4 s
PASS     ex15_listset           0.2 s
PASS     ex16_hashset           0.2 s
PASS     ex17_skiplist          0.3 s
PASS     ex18_pqueue            0.2 s
PASS     ex19_deque             0.3 s
PASS     ex20_scheduler         0.3 s
PASS     ex21_hazard            0.4 s
PASS     ex22_epoch             0.3 s
PASS     ex23_stm               0.1 s
PASS     ex24_mcas              0.3 s
PASS     ex25_pipeline          1.3 s
25 passes, 0 failures
```

## Runtime knobs

- `-Dhandbook.threads=N`: thread count, default `max(4, availableProcessors())`.
- `-Dhandbook.seed=N`: random seed. Every run prints its seed; replay it with this flag.

Both work on a single demo (`java -Dhandbook.seed=42 -cp target/classes handbook.ex13_msqueue.Demo`) and on `RunAll`, which passes every `handbook.*` property on to the demos. See [docs/testing.md](docs/testing.md) for how tests are selected.

## How CI and the gates work

Each pull request runs the style and structure checks (Spotless, Checkstyle, Error Prone, `RulesTest`) and only the tests of the examples it changes, each held to 95% line coverage for its own package; `Build & test` is one aggregate check over those jobs. `main` is protected: eight checks must pass (`Build & test`, `Style and structure (Java 21)`, `Style and structure (Java 26)`, `Analyze (java-kotlin)`, `Analyze (actions)`, `Dependency review`, `Dependency scan`, `Secret scan`), the branch must be up to date with `main`, history is linear, and the rules apply to admins too; force-pushes and deletion are blocked. Runs on `main`, nightly and manual runs execute the whole suite with the 95% project gate. Changes to shared source such as `RunAll` run everything.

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
| `src/main/java/handbook/RunAll.java` | runs every demo and prints the summary |
| `AGENTS.md` | how coding agents work in this repo; the defects reviews found are in [`docs/agent-lessons.md`](docs/agent-lessons.md) |
| `DEVIATIONS.md` | every departure from the spec, with a reason |

Licence: MIT.
