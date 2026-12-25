# Deviations from the spec

Every departure from `spec/` and the reason. Empty entries mean the spec was followed as written.

| Date | Spec point | What was done instead | Why |
|---|---|---|---|
| 2026-12-25 | Spec is one document | Split into `spec/00-core.md`, `spec/exNN_*.md` and `spec/build-order.md` | A coding agent reads only its own example's slice (about 1 to 3k tokens, not 13k); content unchanged |
| 2026-12-25 | "Commands that must work": `mvn -q verify` runs all tests | `./mvnw verify` still does; CI and `scripts/test-example.sh` additionally run only the examples a change affects | The examples are independent, so most PRs need one example's tests |
| 2026-12-25 | `StallTest` is a static helper | `StallTest.Gate` (a `Hook`) plus `StallTest.othersFinish(...)` | One call freezes the victims, checks the others and always releases |
| 2026-12-25 | Ex 1 hooks: `lock.held`, `cas.beforeCas`, `pair.betweenCollects` | Added `fai.beforeAdd` (FetchAddCounter) and `pair.midCollect` (StablePair) | The wait-free counter needs a pause point to be frozen at; `midCollect` lets a test make a torn collect deterministically |
| 2026-12-25 | Ex 1 `StablePair`: "two volatile versioned fields" | Single writer per field, versions compared (immutable `Cell` per write); `CasCounter` also has a `failedCasCount()` statistic | Single writer keeps the read the only retry loop; the statistic shows retries in the demo and checks the step bound |
