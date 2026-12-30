# lockfree-handbook

Learn lock-free and wait-free programming from 25 small Java examples. They start with a counter that needs one compare-and-set and end with a wait-free queue and a compare-and-set over several variables.

**What is lock-free programming?** With a lock, a thread that is paused at the wrong moment stops every thread that needs the lock. Lock-free code is built so that this cannot happen: whatever one thread does, the others can still get work done. The price is that threads may meet in the middle of each other's changes, and the code must be right in every such case. These examples show how.

Each example has:

- a **guide** in `docs/` that explains the problem and the idea before any code;
- **commented code** that you can read on its own;
- a **demo** you can run in a few seconds;
- **tests** that freeze threads at the worst moment, or search for wrong results.

## Before you start

You need Java 21 or later, and you should know what a thread is, how to use a lock, and roughly what `volatile` does. You do not need to have written lock-free code. The [glossary](docs/glossary.md) explains every special term in plain words.

Try the first example:

```
./mvnw -q compile
java -cp target/classes handbook.ex01_progress.Demo
```

Then read its [guide](docs/ex01_progress.md). The Maven wrapper is included, so nothing else needs installing.

## Where to begin

Read the first two groups of the [glossary](docs/glossary.md), then follow this order. It differs from the numbering, which follows the textbook.

| Stage | Read | You will understand |
|---|---|---|
| 1. First steps | [1](docs/ex01_progress.md), [11](docs/ex11_treiber.md), [8](docs/ex08_counters.md), [2](docs/ex02_spsc.md) | progress guarantees, the CAS loop, contention, memory ordering |
| 2. Core structures | [9](docs/ex09_aba.md), [13](docs/ex13_msqueue.md), [15](docs/ex15_listset.md), [12](docs/ex12_elimination.md) | the ABA problem, helping, safe deletion from a list, elimination |
| 3. The theory, in code | [3](docs/ex03_registers.md), [4](docs/ex04_snapshot.md), [5](docs/ex05_consensus.md), [6](docs/ex06_universal_lf.md), [10](docs/ex10_counting.md) | what reads and writes can do, why CAS is special, weaker kinds of correctness |
| 4. Advanced topics, in any order | see below | |
| 5. Putting it together | [25](docs/ex25_pipeline.md), after 2, 4, 8 and 16 | why lock-free parts do not make a lock-free whole |

The advanced topics are separate paths. Pick what interests you:

| Topic | Read | After |
|---|---|---|
| Fast sets and priority queues | [16](docs/ex16_hashset.md), [17](docs/ex17_skiplist.md), then [18](docs/ex18_pqueue.md) | 15 |
| No thread left behind (wait-free) | [7](docs/ex07_universal_wf.md), [14](docs/ex14_wfqueue.md) | 6 for 7, 13 for 14 |
| Scheduling work | [19](docs/ex19_deque.md), then [20](docs/ex20_scheduler.md) | 2 and 11 |
| Reusing memory by hand | [21](docs/ex21_hazard.md), then [22](docs/ex22_epoch.md) | 9 and 11 |
| Changing several variables at once | [24](docs/ex24_mcas.md), [23](docs/ex23_stm.md) | 13 and 9 for 24, 11 for 23 |

**In a hurry?** Read 1, 11, 9 and 13. They hold the ideas that most of the others build on.

## The examples

The examples follow the topics of *The Art of Multiprocessor Programming*, 2nd edition, by Herlihy, Shavit, Luchangco and Spear. The guides call it **AMP**, and the table gives the matching chapter. Examples 14 and 24 go beyond the book. You do not need the book to follow the guides. All code is original.

To run an example, put its package name into `java -cp target/classes handbook.<package>.Demo`.

| # | Example and guide | Level | Progress guarantee | AMP chapter | Package |
|---|---|---|---|---|---|
| 1 | [Progress guarantees side by side](docs/ex01_progress.md) | Intro | All four compared | 3 | `ex01_progress` |
| 2 | [Single-producer single-consumer ring](docs/ex02_spsc.md) | Intro | Wait-free | 3 | `ex02_spsc` |
| 3 | [Building stronger registers](docs/ex03_registers.md) | Core | Wait-free | 4 | `ex03_registers` |
| 4 | [Atomic snapshot](docs/ex04_snapshot.md) | Core | Wait-free | 4 | `ex04_snapshot` |
| 5 | [Consensus](docs/ex05_consensus.md) | Core | Wait-free | 5 | `ex05_consensus` |
| 6 | [Lock-free universal construction](docs/ex06_universal_lf.md) | Core | Lock-free | 6 | `ex06_universal_lf` |
| 7 | [Wait-free universal construction](docs/ex07_universal_wf.md) | Advanced | Wait-free | 6 | `ex07_universal_wf` |
| 8 | [Contended counters](docs/ex08_counters.md) | Intro | Mixed | 5, 7 | `ex08_counters` |
| 9 | [ABA and stamped references](docs/ex09_aba.md) | Core | Lock-free | 10 | `ex09_aba` |
| 10 | [Bitonic counting network](docs/ex10_counting.md) | Core | Wait-free (quiescently consistent) | 12 | `ex10_counting` |
| 11 | [Treiber stack](docs/ex11_treiber.md) | Intro | Lock-free | 11 | `ex11_treiber` |
| 12 | [Elimination backoff stack](docs/ex12_elimination.md) | Core | Lock-free | 11 | `ex12_elimination` |
| 13 | [Michael–Scott queue](docs/ex13_msqueue.md) | Core | Lock-free | 10 | `ex13_msqueue` |
| 14 | [Kogan–Petrank queue](docs/ex14_wfqueue.md) | Advanced | Wait-free | beyond AMP | `ex14_wfqueue` |
| 15 | [Ordered list set](docs/ex15_listset.md) | Core | Lock-free; wait-free `contains` | 9 | `ex15_listset` |
| 16 | [Split-ordered hash set](docs/ex16_hashset.md) | Advanced | Lock-free | 13 | `ex16_hashset` |
| 17 | [Skip list set](docs/ex17_skiplist.md) | Advanced | Lock-free; wait-free `contains` | 14 | `ex17_skiplist` |
| 18 | [Skip list priority queue](docs/ex18_pqueue.md) | Core | Lock-free (quiescently consistent) | 15 | `ex18_pqueue` |
| 19 | [Work-stealing deque](docs/ex19_deque.md) | Advanced | Mixed, per method | 16 | `ex19_deque` |
| 20 | [Work-stealing scheduler](docs/ex20_scheduler.md) | Advanced | Lock-free scheduling | 16, 18 | `ex20_scheduler` |
| 21 | [Hazard pointers](docs/ex21_hazard.md) | Advanced | Lock-free; wait-free scan | 19 | `ex21_hazard` |
| 22 | [Epoch-based reclamation](docs/ex22_epoch.md) | Advanced | Wait-free `pin`; reclamation can stall | 19 | `ex22_epoch` |
| 23 | [Software transactional memory](docs/ex23_stm.md) | Advanced | Obstruction-free | 20 | `ex23_stm` |
| 24 | [Multi-word CAS](docs/ex24_mcas.md) | Advanced | Lock-free | beyond AMP | `ex24_mcas` |
| 25 | [Capstone: event pipeline](docs/ex25_pipeline.md) | Capstone | Mixed, per stage | several | `ex25_pipeline` |

[Progress guarantee](docs/glossary.md#progress-guarantee) says who is certain to finish when other threads stall. Examples 10 and 18 are only [quiescently consistent](docs/glossary.md#quiescently-consistent), a weaker kind of correctness that their guides explain.

## Build and run

```
./mvnw -q compile                                           # compile only, enough for the demos
java -cp target/classes handbook.ex13_msqueue.Demo          # one example, no Maven
java -cp target/classes handbook.RunAll                     # every demo in order, pass/fail summary
scripts/test-example.sh 13                                  # only example 13's tests and its coverage
scripts/test-example.sh changed                             # whatever your commits since origin/main affect
./mvnw -q verify                                            # build and every test, with the 95% coverage gate
```

Two settings work on a single demo and on `RunAll`:

- `-Dhandbook.threads=N` sets the number of threads. The default is the number of processors, but at least 4.
- `-Dhandbook.seed=N` sets the random seed. Every run prints its seed, so you can repeat a run with the same random choices. The timing of the threads still varies.

For example: `java -Dhandbook.seed=42 -cp target/classes handbook.ex13_msqueue.Demo`.

### What `RunAll` prints

`RunAll` starts each demo in its own JVM and gives it 30 seconds. It prints one line per example and a final count. If a demo fails, the last 15 lines of its output follow. `RunAll` exits non-zero if any demo failed, timed out or could not start.

Real output from an 8-core machine, in about 9 s. On a single core (`taskset -c 0`) all 25 pass too, in about 16 to 19 s.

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

## What Java changes about the guarantees

1. **The guarantees cover the algorithm, not the JVM.** Garbage collection pauses and allocation sit outside them.
2. **`getAndAdd` is not wait-free everywhere.** It is a single instruction on x86, but some other targets implement it as a retry loop. So the guides call it wait-free "where the hardware provides fetch-and-add".
3. **Garbage collection prevents most [ABA](docs/glossary.md#aba) problems.** A node cannot be reused while a thread still references it. ABA returns as soon as nodes are pooled, which examples 9, 21 and 22 do on purpose.

## Finding your way around

| Path | What |
|---|---|
| [`docs/`](docs/) | one guide per example, and the [glossary](docs/glossary.md) |
| `src/main/java/handbook/exNN_name` | the code of one example; it imports only the JDK, `handbook.common` and its own package |
| `src/main/java/handbook/common` | the shared test harness and structures, described in [`docs/common.md`](docs/common.md) |
| `src/test/java/handbook` | the tests, in the same packages |

For contributors:

| Path | What |
|---|---|
| [`docs/testing.md`](docs/testing.md) | which tests run when, and how CI and branch protection work |
| [`spec/`](spec/) | the requirements, one file per example |
| [`DEVIATIONS.md`](DEVIATIONS.md) | every departure from the spec, with a reason |
| `scripts/` | test selection, coverage gate, guide checks, local runner |
| `AGENTS.md` | how coding agents work in this repo; [`docs/agent-lessons.md`](docs/agent-lessons.md) lists defects that reviews found |

Licence: MIT.
