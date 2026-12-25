### 1. Progress guarantees side by side

- **Build:** `LockCounter` (blocking baseline), `CasCounter` (lock-free), `FetchAddCounter` (wait-free), and `StablePair` (obstruction-free read).
- **How it works:** `CasCounter` reads, computes and retries CAS. `StablePair` holds two volatile versioned fields; a reader collects both twice and returns only if nothing changed.
- **Hook:** `lock.held`, `cas.beforeCas`, `pair.betweenCollects`.
- **Demo:** Freeze one thread inside each structure and report whether the others finish. The lock version must visibly stop; end it by timeout, then release the frozen thread.
- **Tests:** Final counts are exact. A `StablePair` reader makes no progress while a writer changes the pair between every two collects, and finishes once the writer stops.
