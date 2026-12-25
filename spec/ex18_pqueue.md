### 18. Skip list priority queue

- **Build:** `SkipListPriorityQueue<T>` over the shared skip list, with `add(T, int priority)` and `removeMin()`.
- **How it works:** Entries are ordered by priority, then by a sequence number so that duplicates are allowed. Each entry has an `AtomicBoolean` claim flag. `removeMin` walks the bottom level and claims the first unclaimed entry by CAS, then removes it from the list.
- **Correctness:** Quiescently consistent, not linearizable. A walker that has passed a position can miss a smaller entry inserted behind it.
- **Hook:** `pq.afterClaim`, `pq.duringWalk`.
- **Demo:** Reproduce that non-linearizable result with `pq.duringWalk`, and explain when it matters.
- **Tests:** `Conservation`. After all adds finish, a single thread drains in sorted order. With parallel removal only, the set removed is exactly the smallest `k`.
