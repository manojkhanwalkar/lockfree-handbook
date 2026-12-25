### 8. Contended counters

- **Build:** Four `Counter` versions: `PlainCas`, `BackoffCas`, `FetchAdd` and `StripedCounter`.
- **How it works:** `StripedCounter` gives each registered thread its own cell and uses `getAndAdd` there. `sum()` adds the cells. Space cells 16 `long`s apart in an `AtomicLongArray` so that two threads do not share a cache line.
- **Progress:** `PlainCas` and `BackoffCas` are lock-free. `FetchAdd` and `StripedCounter` are wait-free.
- **Demo:** Print throughput and CAS failures per success at 1, 2, 4 and max threads.
- **Tests:** Exact totals once threads finish. Do not assert that one version is faster.
- **Pitfall:** `sum()` is not an atomic snapshot while increments are running. Contrast it with example 4.
