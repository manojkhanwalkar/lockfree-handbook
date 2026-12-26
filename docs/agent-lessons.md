# Lessons every example agent applies

Each one is a defect that an independent review found in a merged example. Read this once; do not re-derive it.

1. **Every wait has a timeout.** Tests and `Demo` wait with `assertTimeoutPreemptively` or `Workers` timeouts, so a progress regression fails with a named assertion instead of hanging. Helper threads are daemon threads and gates are released in `finally`.
2. **Assertion errors cross threads.** Catch `Throwable` on helper threads and rethrow; never only `RuntimeException`. A body still alive after `join` is a failure.
3. **Stall tests are proven honest.** Wrap the hook in `synchronized` in a scratch copy and show the test fails with a named assertion. A stall test whose other threads never touch the frozen thread's path proves nothing (example 13 first froze a dequeuer while others only enqueued).
4. **Claims match what the test can see.** A hook-count test cannot show "no loop" after the hook; a test that cannot fail on x86 says so. Never claim detection a test cannot give.
5. **`Demo` never calls `System.exit` from a path a test runs.** Use `run()`, `guarded()` and `finish(ok, IntConsumer)`; `DemoTest` asserts on `run()`. The demo finishes well under 10 s, also under `taskset -c 0`, and exits non-zero on a failed check without hanging.
6. **False sharing and padding.** Per-slot cells need a stride of padding at both ends; the object headers share cache lines with slot 0 (example 8 measured 5 to 10 times).
7. **Guide excerpts are the real code,** verbatim with `...` for trimmed lines, and the sample output is pasted from a real run including the seed lines.
8. **Every public method states** its progress guarantee, linearization point and why the guarantee holds, with the qualifier where one applies ("wait-free where the hardware provides fetch-and-add").
9. **PR text is measured.** Use the coverage JaCoCo reports (never "100%" unmeasured), the real test count, and the mutants killed by a named assertion. A mutant that hangs or errors is not killed.
10. **Merge conflicts** in `DEVIATIONS.md` and `README.md` are resolved by keeping both sides' rows.
11. **Shared structures** that other examples reuse go in `handbook.common.structures`, with an adapter in the example when `common` cannot import its interface.
12. **Never put a mutation in the worktree;** mutate a scratch copy.
