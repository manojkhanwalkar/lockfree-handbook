# Deviations from the spec

Every departure from `spec/` and the reason. Empty entries mean the spec was followed as written.

| Date | Spec point | What was done instead | Why |
|---|---|---|---|
| 2026-12-25 | Spec is one document | Split into `spec/00-core.md`, `spec/exNN_*.md` and `spec/build-order.md` | A coding agent reads only its own example's slice (about 1 to 3k tokens, not 13k); content unchanged |
| 2026-12-25 | "Commands that must work": `mvn -q verify` runs all tests | `./mvnw verify` still does; CI and `scripts/test-example.sh` additionally run only the examples a change affects | The examples are independent, so most PRs need one example's tests |
| 2026-12-25 | `StallTest` is a static helper | `StallTest.Gate` (a `Hook`) plus `StallTest.othersFinish(...)` | One call freezes the victims, checks the others and always releases |
| 2026-12-25 | Ex 8 "Four `Counter` versions: ..., `StripedCounter`" | The striped version is `handbook.common.structures.StripedCounter` (the spec's shared-structure table); example 8's `Striped` adapts it to the `Counter` interface. `Counter.increment(int me)` takes the slot id; `failedCas()` and `name()` added for the demo | Spec lists `StripedCounter` as shared with example 25; common cannot import an example's `Counter` |
| 2026-12-25 | Ex 8 "Do not assert that one version is faster" | Followed. Added a linearizability check for all four with +1 increments, since an increment-only striped `sum()` is still linearizable (guide section 7) | Shows the pitfall is about mixed deltas, tested separately |
| 2026-12-25 | Example 2: `SpscRing<T>` with a volatile version and an acquire/release version | One class `handbook.common.structures.SpscRing` with an `Ordering` enum chosen at construction (plus a `checkOwners` constructor flag), rather than two classes | The spec places `SpscRing` in `common.structures` (reused by example 25); one class keeps both flavours side by side for teaching, at the cost of one predictable branch per call |
| 2026-12-25 | Example 2 coverage and tests | The ring's tests live in `src/test/java/handbook/ex02_spsc/`; the 95% gate for `handbook.ex02_spsc` covers only `Demo` (95.1%); `SpscRing` itself is at 58/60 lines (96.7%) in the same run; the two uncovered lines are the static initializer's `ExceptionInInitializerError` path | `coverage_check.py` excludes `common.structures` from the common unit by design |
| 2026-12-25 | Example 2 tests: linearizability check | No `LinChecker.stress` run; instead 2,000 hand-recorded histories per ordering (thread 0 only offers, thread 1 only polls, recorded with `History`, checked with `LinChecker.isLinearizable`) | The ring is only correct for one producer and one consumer, but `LinChecker.stress` drives every thread with random operations; order, conservation, payload visibility and owner-assertion tests also cover it |

