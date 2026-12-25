### 5. Consensus

- **Build:** A one-shot `Consensus<T>` interface with `T decide(int me, T proposal)`, and three versions: `QueueConsensus` (2 threads), `SwapConsensus` (2 threads) and `CasConsensus` (any number).
- **How it works:** Each thread first publishes its proposal in its own slot. Then one atomic step picks the winner: taking the first of two prefilled tokens, being first to `getAndSet`, or being first to CAS. Back the token queue with an array and a `getAndIncrement` index so that it stays wait-free.
- **Also build:** `InterleavingExplorer`, which runs every interleaving of a two-thread protocol written as explicit steps. Use it on a protocol with only reads and writes to find a schedule where the threads disagree.
- **Demo:** Run each version many times, then print the disagreeing schedule.
- **Tests:** All threads agree, and the decision is some thread’s proposal. The explorer finds the bug in the read/write protocol and none in the CAS protocol.
- **Pitfall:** The explorer shows that *this* read/write protocol fails. The general impossibility is a theorem; describe it, but do not claim the code proves it.
