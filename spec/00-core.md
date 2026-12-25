# Lock-free and wait-free Java: tutorial handbook and build spec


Build 25 independently runnable Java examples that teach lock-free and wait-free programming, from a single compare-and-set to a wait-free queue and multi-word CAS. This document is the complete requirements spec: a coding agent should be able to build the project from it alone.

## Scope and rules for the coding agent

The examples follow the topics of *The Art of Multiprocessor Programming*, 2nd edition, by Herlihy, Shavit, Luchangco and Spear (cited below as AMP). Two examples, 14 and 24, go beyond the book and are marked as such.

1. **Write original code.** Implement each algorithm from the description here. Do not copy the book’s listings, or code from other repositories.
2. **Every example runs alone.** Each has its own `main` and its own tests. No example imports another example’s package.
3. **Shared code goes in ****`common`****.** A data structure used by two examples lives in `common.structures`; its Javadoc names the example that teaches it.
4. **No locks in algorithm code.** `synchronized`, `java.util.concurrent.locks`, blocking queues and `ConcurrentHashMap` are allowed only in the test harness and in baselines labelled as blocking.
5. **Claim progress per method.** Every public method’s Javadoc states its guarantee, its linearization point, and why the guarantee holds.
6. **Where this spec and your own knowledge disagree, stop and report it.** Do not silently change an algorithm.

Out of scope: blocking algorithms as teaching topics (spin locks, monitors, barriers), hardware transactional memory, and publishable performance numbers.

## Concepts every example relies on

A method’s progress guarantee says who is certain to finish when other threads stall at the worst moment.

| Guarantee | Meaning | Typical technique |
|---|---|---|
| Wait-free | Every call finishes in a bounded number of its own steps | Fetch-and-add, announce-and-help, single-writer slots |
| Lock-free | Some call always finishes, though one thread may retry forever | CAS retry loop with helping |
| Obstruction-free | A call finishes if it eventually runs alone | Abort the competitor and retry |
| Blocking | One stalled thread can stop everyone | Locks |

**Correctness is a separate question.** Most examples are *linearizable*: each call appears to take effect at one instant between its start and its return. Two are weaker, *quiescently consistent*: order is only guaranteed across moments when nothing is running. Those are the counting network (10) and the priority queue (18).

**Java qualifies the guarantees.** State these three points in the project README:

- Guarantees cover the algorithm, not the JVM. Garbage collection pauses and allocation sit outside them.
- `getAndAdd` is a single instruction on x86, but some other targets implement it as a retry loop. Call it wait-free “where the hardware provides fetch-and-add”.
- Garbage collection prevents most ABA problems, because a node cannot be reused while a thread still references it. ABA returns as soon as nodes are pooled, which examples 9, 21 and 22 do on purpose.

**Memory ordering.** Default to `volatile` semantics: `AtomicReference`, `AtomicLong`, `AtomicReferenceArray`, `VarHandle.setVolatile`. Use acquire/release only in example 2, which teaches it.

## Project setup

One Maven module, Java 21 or later, no runtime dependencies. JUnit 5 is the only test dependency; use its current stable release.

```java
lockfree-handbook/
  pom.xml
  README.md                     index of examples, how to run, JVM caveats
  docs/                         one guide per example, ex01_progress.md ... ex25_pipeline.md
  src/main/java/handbook/
    common/                     harness and utilities
    common/structures/          structures used by two or more examples
    ex01_progress/  ...  ex25_pipeline/
  src/test/java/handbook/       same packages
```

### Each example contains

- **Implementation classes**, named in the example’s spec.
- **`Demo.java`** with `main(String[] args)`. It narrates what it shows, finishes in under 10 seconds on 4 cores, and exits non-zero if a check fails.
- **Tests**: sequential behaviour, concurrent invariants, and the stall test where the spec asks for one.
- **`package-info.java`** with a two-sentence summary and the path of the example’s guide.
- **A Markdown guide** in `docs/`, described under Guide for each example.

### Commands that must work

```java
mvn -q verify                                              # build and all tests
java -cp target/classes handbook.ex13_msqueue.Demo         # one example, no Maven
java -cp target/classes handbook.RunAll                    # every demo in order, pass/fail summary
```

### Coding conventions

- Java 21 language level. Records for immutable descriptors. No preview features, `Unsafe` or `--add-opens`.
- Queues, stacks and sets reject `null` with `NullPointerException`; empty results return `null` or `false` as specified.
- CAS on references compares identity. Never CAS on boxed `Integer` or `Long` values that were created separately; hold the exact reference you read.
- Every spin loop calls `Thread.onSpinWait()` and has a bound or a documented exit condition.
- Thread counts default to `max(4, availableProcessors())`, overridable with `-Dhandbook.threads`. Random seeds are printed and overridable with `-Dhandbook.seed`.

### Comments in the code

Comment generously. Assume the reader knows Java but has never written lock-free code, and should be able to follow a class from its comments alone.

- **Class header:** what the structure does, the idea in two or three plain sentences, a small ASCII diagram for linked or array structures, and a link to its guide.
- **Fields:** who may write the field, who may read it, and why it is atomic, volatile or plain.
- **Methods:** Javadoc with purpose, parameters, return value, progress guarantee and linearization point.
- **Inside methods:** a comment before every logical step. Every CAS, volatile access, retry, helping step and re-check says what it does, what another thread may have done meanwhile, and what happens on failure.
- **Markers:** tag the key line with `// LINEARIZATION POINT` and helping code with `// HELPING`.
- **Demos, tests and ****`common`****:** explain each scenario, and why the expected result proves the point.

Explain why, not only what. Do not restate syntax, as in `// increment i`. Define a technical term the first time a file uses it. This is the expected density:

```java
/** Adds one and returns the new value. Lock-free: a failed CAS means another thread succeeded. */
public long increment() {
    while (true) {
        // Step 1: take a private copy of the current value.
        // Other threads may change the shared value from this moment on.
        long seen = value.get();

        // Step 2: work out the new value. Nothing is visible to others yet.
        long updated = seen + 1;

        // Step 3: publish, but only if the value is still what we saw in step 1.
        // LINEARIZATION POINT: when this CAS succeeds, the increment has happened.
        if (value.compareAndSet(seen, updated)) {
            return updated;
        }

        // The CAS failed, so another thread got in first and our copy is stale.
        // Go round again with a fresh read. No increment has been lost.
    }
}
```

### Guide for each example

Write one Markdown guide per example in `docs/`, named after its package, such as `docs/ex13_msqueue.md`. Where this spec says “tutorial page”, it means this guide. Write for a Java developer new to the topic: short sentences, plain words, and every term defined on first use.

Use these sections, in this order:

1. **What you will learn:** two or three sentences, plus the progress guarantee and AMP chapter.
2. **The problem:** what goes wrong with a simple or lock-based version.
3. **The idea:** the concept in everyday terms, with an analogy where one truly fits, before any code.
4. **Code structure:** a table of the example’s classes and what each does, how they relate, and which `common` classes they use.
5. **Code walkthrough:** each main method step by step, with short excerpts from the real code.
6. **Picture it:** a Mermaid or ASCII diagram of the structure before, during and after an operation, and a timeline of two threads interleaving.
7. **Why it is correct:** the linearization points and the progress argument, in plain language.
8. **Run it:** the command, sample output from a real run, and what to notice in it.
9. **Common mistakes:** the pitfalls from this spec, each with what would go wrong.
10. **When to use it:** the closest JDK class, if there is one, and when to prefer it.
11. **Try it yourself:** two or three small exercises.

Excerpts and output must match the final code, so write each guide after its example passes its tests. Use original wording and diagrams; do not copy the book’s.

## Common code

Build `common` first: every example’s demo and tests depend on it. The harness itself may block; it is not under study.

| Class | Responsibility |
|---|---|
| `Slots` | Gives each participating thread a small id `0..n-1`, by explicit `register()` and `close()`. Needed wherever an algorithm keeps per-thread arrays |
| `Hook` | Named pause points inside algorithms, used by stall tests |
| `Workers` | Starts N threads together, applies a timeout, rethrows the first failure, dumps stacks on timeout |
| `StallTest` | Freezes chosen threads at a `Hook` point and checks that the others still finish |
| `Backoff` | Bounded exponential backoff with random jitter, using `onSpinWait` then `parkNanos` |
| `Conservation` | Checks that items out + items left = items in, with no duplicates or losses |
| `History` and `LinChecker` | Records timed call/return events and searches for a legal sequential order |
| `Stopwatch` | Prints throughput, labelled “indicative only, not a benchmark” |

### Hook

Each algorithm takes a `Hook` in its constructor and calls it at the points its spec names. Production constructors pass `Hook.NONE`.

```java
@FunctionalInterface
public interface Hook {
    Hook NONE = point -> { };
    void at(String point);
}
```

Keep the field `final`. Do not make it `volatile` or static: extra volatile reads could hide an ordering bug in the algorithm.

### StallTest

The stall test makes the progress guarantee visible. Freeze one thread at a named point, for example after it links a node but before it swings `tail`. Then require the other threads to finish a fixed number of calls within the timeout. Also run a variant with all but one thread frozen.

A stall test can refute a progress claim but never prove one. It also cannot tell wait-free from lock-free, so wait-free examples add a step-bound check: count loop iterations per call and assert the stated bound.

### LinChecker

Implement a Wing–Gong style search with memoisation on (remaining calls, model state). Limit each history to 4 threads and 5 calls per thread, and run at least 2,000 short histories per structure. Prove the checker works by feeding it two hand-written illegal histories that it must reject.

### Shared structures

| Structure in `common.structures` | Taught by | Reused by |
|---|---|---|
| `SpscRing` | 2 | 25 |
| `AtomicSnapshot` | 4 | 25 |
| `StripedCounter` | 8 | 25 |
| `LockFreeSkipList` | 17 | 18 |
| `WorkStealingDeque` | 19 | 20 |
| `SplitOrderedSet` | 16 | 25 |

## Example catalog

Fourteen examples before the capstone have at least one wait-free operation, and the order runs broadly from easiest to hardest within each part. “AMP” gives the chapter that covers the topic.

| # | Example | Package | Progress | AMP | Level |
|---|---|---|---|---|---|
| 1 | Progress guarantees side by side | `ex01_progress` | All four compared | 3 | Intro |
| 2 | Single-producer single-consumer ring | `ex02_spsc` | Wait-free | 3 | Intro |
| 3 | Building stronger registers | `ex03_registers` | Wait-free | 4 | Core |
| 4 | Atomic snapshot | `ex04_snapshot` | Wait-free | 4 | Core |
| 5 | Consensus | `ex05_consensus` | Wait-free | 5 | Core |
| 6 | Lock-free universal construction | `ex06_universal_lf` | Lock-free | 6 | Core |
| 7 | Wait-free universal construction | `ex07_universal_wf` | Wait-free | 6 | Advanced |
| 8 | Contended counters | `ex08_counters` | Mixed | 5, 7 | Intro |
| 9 | ABA and stamped references | `ex09_aba` | Lock-free | 10 | Core |
| 10 | Bitonic counting network | `ex10_counting` | Wait-free | 12 | Core |
| 11 | Treiber stack | `ex11_treiber` | Lock-free | 11 | Intro |
| 12 | Elimination backoff stack | `ex12_elimination` | Lock-free | 11 | Core |
| 13 | Michael–Scott queue | `ex13_msqueue` | Lock-free | 10 | Core |
| 14 | Kogan–Petrank queue | `ex14_wfqueue` | Wait-free | Beyond | Advanced |
| 15 | Ordered list set | `ex15_listset` | Lock-free; wait-free `contains` | 9 | Core |
| 16 | Split-ordered hash set | `ex16_hashset` | Lock-free | 13 | Advanced |
| 17 | Skip list set | `ex17_skiplist` | Lock-free; wait-free `contains` | 14 | Advanced |
| 18 | Skip list priority queue | `ex18_pqueue` | Lock-free | 15 | Core |
| 19 | Work-stealing deque | `ex19_deque` | Mixed, per method | 16 | Advanced |
| 20 | Work-stealing scheduler | `ex20_scheduler` | Lock-free scheduling | 16, 18 | Advanced |
| 21 | Hazard pointers | `ex21_hazard` | Lock-free; wait-free scan | 19 | Advanced |
| 22 | Epoch-based reclamation | `ex22_epoch` | Wait-free `pin`; reclamation can stall | 19 | Advanced |
| 23 | Software transactional memory | `ex23_stm` | Obstruction-free | 20 | Advanced |
| 24 | Multi-word CAS | `ex24_mcas` | Lock-free | Beyond | Advanced |
| 25 | Capstone: event pipeline | `ex25_pipeline` | Mixed, per stage | Several | Capstone |

## Example specifications

Each spec lists what to build, how it works, what the demo shows, and what the tests must check. “Hook” names the pause points for stall tests. In code sketches, `n` is the number of registered threads and `me` is the caller’s slot id.

The core algorithms of examples 7, 10, 14, 16, 17, 19, 21, 22 and 24 were prototyped for this spec. They passed 4-thread stress runs on JDK 21, on a 2-core x86-64 machine. That is evidence, not proof, so the tests below still apply.
