# Lessons every example agent applies

Each one is a defect that an independent review found in a merged example. Read this once; do not re-derive it.

1. **Every wait has a timeout.** Tests and `Demo` wait with `assertTimeoutPreemptively` or `Workers` timeouts, so a progress regression fails with a named assertion instead of hanging. Helper threads are daemon threads and gates are released in `finally`.
2. **Assertion errors cross threads.** Catch `Throwable` on helper threads and rethrow; never only `RuntimeException`. A body still alive after `join` is a failure.
3. **Stall tests are proven honest.** Wrap the hook in `synchronized` in a scratch copy and show the test fails with a named assertion. A stall test whose other threads never touch the frozen thread's path proves nothing (example 13 first froze a dequeuer while others only enqueued).
4. **Claims match what the test can see.** A hook-count test cannot show "no loop" after the hook; a test that cannot fail on x86 says so. Never claim detection a test cannot give.
5. **`Demo` never calls `System.exit` from a path a test runs.** Use `run()`, `guarded()` and `finish(ok, IntConsumer)`; `DemoTest` asserts on `run()`. The demo finishes well under 10 s, also under `taskset -c 0`, and exits non-zero on a failed check without hanging.
6. **False sharing and padding.** Per-slot cells need a stride of padding at both ends; the object headers share cache lines with slot 0 (example 8 measured 5 to 10 times).
7. **Guide excerpts are the real code,** verbatim with `...` for trimmed lines (`scripts/check_guides.py` checks this in CI), and the sample output is pasted from a real run including the seed lines.
8. **Every public method states** its progress guarantee, linearization point and why the guarantee holds, with the qualifier where one applies ("wait-free where the hardware provides fetch-and-add").
9. **PR text is measured.** Use the coverage JaCoCo reports (never "100%" unmeasured), the real test count, and the mutants killed by a named assertion. A mutant that hangs or errors is not killed.
10. **Merge conflicts** in `DEVIATIONS.md` and `README.md` are resolved by keeping both sides' rows.
11. **Shared structures** that other examples reuse go in `handbook.common.structures`, with an adapter in the example when `common` cannot import its interface.
12. **Never put a mutation in the worktree;** mutate a scratch copy.
13. **A local gate that is not CI's gate.** A builder's "gates clean" missed a Checkstyle rule on test sources (no consecutive capitals in test method names), and CI failed twice. Before every push run CI's exact style command, `./mvnw -B -ntp verify -Dtest=RulesTest -Dcoverage.minimum=0 -Djacoco.skip=true`, as well as `scripts/test-example.sh NN`.
14. **A claim with no test behind it.** The most common review finding was a guide or Javadoc sentence no test could back ("no test can see it", "the CAS masks the bug", "oldest first", "a little CPU"). The builder keeps a claims table in the PR body (claim, the test or mutant that backs it, or "unbacked: reworded"), and the reviewer starts from it.
15. **Numbers copied from a hand-back.** Subagents misreported test counts and coverage. The example lead measures (changed lines from `gh pr view`, the `@Test` count by grep, CI state from `gh pr checks`) and never copies a figure from a report into a PR comment.
16. **A fix that adds logic and is never re-read.** A fix commit that adds production code (not only tests and wording) gets a delta review of that commit alone before merge. Its first version may be wrong.
17. **Code fences.** Close every fence on its own line; a closing fence glued to the last code line breaks every section after it on GitHub.
18. **Neighbouring `Random` seeds.** `new Random(seed)` and `new Random(seed + 1)` give almost the same first draw, so all threads of a test start with the same kind of operation. Use `Config.random(label)` or `Config.random(seed, thread)`.
19. **A recorder that hides the bug.** `History` reads one shared atomic clock around every call, and that alone orders the calls more strongly than the structure does. A linearizability run through it cannot show store buffering; use a small two-thread litmus test without the recorder.
20. **Stepping past a removed node is not standing on it.** A read-only search may walk over a marked node, but must not go down a level from it: its lower pointers are frozen. When an argument says "the walk is safe", ask which pointer the walk reads next and since when that pointer can be out of date.
