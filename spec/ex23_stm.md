### 23. Software transactional memory

- **Build:** `Transaction`, `TxObject<T>`, `ContentionManager` and `Atomically.run(Supplier<T>)`, which retries aborted transactions.
- **How it works:** A transaction’s status is one atomic reference: `ACTIVE`, `COMMITTED` or `ABORTED`. Each object points to an immutable locator holding its owner, old version and new version, and is created with a copy function for its value. Reopening an object you already own returns your own new version. To open an object:
  1. Read the locator. The current version is `new` if its owner committed, and `old` if its owner aborted.
  2. If the owner is still active, consult the contention manager, which either waits briefly or aborts the owner by CAS.
  3. CAS in a new locator naming yourself as owner, with a fresh copy as the new version.
  4. Re-check that your own status is still `ACTIVE`; if not, throw the internal abort exception.
- **Commit:** One CAS from `ACTIVE` to `COMMITTED` makes all changes visible at once.
- **Simplification:** Open objects exclusively for reads as well as writes. This costs read parallelism but removes read-set validation. State this trade-off.
- **Progress:** Obstruction-free. Two transactions can keep aborting each other; the contention manager makes that unlikely, not impossible.
- **Hook:** `stm.afterOpen`, `stm.beforeCommit`.
- **Demo:** Random transfers between 10 accounts while auditors sum all balances. The total never changes. Then freeze a thread mid-transaction and show others aborting it and moving on.
- **Tests:** Every audit sees the exact total. No transaction body observes two objects from inconsistent moments. User exceptions abort the transaction and propagate.
- **Pitfall:** Without step 4, a doomed transaction can compute with inconsistent values before it notices.
