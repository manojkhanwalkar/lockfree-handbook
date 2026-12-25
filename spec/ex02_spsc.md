### 2. Single-producer single-consumer ring

- **Build:** `SpscRing<T>` with `boolean offer(T)` and `T poll()`, capacity a power of two. Provide a `volatile` version and an acquire/release version.
- **How it works:** The producer alone writes `tail` and the consumer alone writes `head`. The producer stores the item, then publishes `tail`. The consumer reads the item, clears the slot, then publishes `head`. Use `long` indices so they do not wrap in practice.
- **Linearizes at:** the write of `tail` or `head`; a full or empty result linearizes at the read of the other side’s index.
- **Demo:** Move 5 million items through both versions. Explain in the tutorial page which happens-before edge makes each item visible.
- **Tests:** Items arrive in order with none lost. `offer` returns `false` when full and `poll` returns `null` when empty. Neither method contains a loop.
- **Pitfall:** Two producers silently corrupt it. Add an assertion mode that records and checks the owning threads.
