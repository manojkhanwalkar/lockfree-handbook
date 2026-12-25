### 4. Atomic snapshot

- **Build:** `AtomicSnapshot<T>` with `update(int me, T value)` and `List<T> scan()`. Also `SimpleSnapshot`, whose scan only retries.
- **How it works:** Each slot holds an immutable record of stamp, value and embedded snapshot. `scan` collects all slots repeatedly. Two identical consecutive collects are a valid snapshot. If one thread is seen to change twice, return the snapshot embedded in its latest record. `update` calls `scan` first, then writes a new record containing the result.
- **Progress:** `scan` finishes within `n + 1` collects. `SimpleSnapshot.scan` is only obstruction-free.
- **Demo:** Writers update constantly while a scanner compares both versions, printing the most collects each needed.
- **Tests:** Assert the collect bound. Check with `LinChecker` using a snapshot model. Check that all returned snapshots can be ordered, meaning no two disagree about which of two updates came first.
- **Pitfall:** Seeing a thread change *once* is not enough, because its embedded scan may have started before yours.
