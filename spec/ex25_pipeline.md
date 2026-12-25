### 25. Capstone: event pipeline

- **Build:** `EventPipeline`, combining five shared parts into a small analytics pipeline that ingests, deduplicates and counts events.
- **How it works:**
  1. Each producer has one `SpscRing` per worker, and routes an event by the hash of its id.
  2. Each worker polls its rings and drops duplicates with a shared `SplitOrderedSet`.
  3. Workers count accepted events by type in `StripedCounter`s.
  4. Workers publish their progress to an `AtomicSnapshot` every 1,000 events.
  5. A reporter thread scans the snapshot and prints consistent progress lines.
- **Shutdown:** Each producer sets a volatile `done` flag after its last `offer`. A worker exits only when it reads `done` as true and *then* finds the ring empty.
- **Progress:** List the guarantee of each stage. The whole pipeline is not lock-free: a full ring makes its producer wait, and a frozen worker stalls its own rings.
- **Demo:** 4 producers, 2 workers and 1 million events with 10% duplicates; print totals and the reporter’s lines.
- **Tests:** Accepted events equal the distinct ids. Counts by type match a sequential run. Snapshot totals never go down. Shutdown loses nothing over 200 short runs.
- **Pitfall:** Checking for an empty ring before reading `done` can lose the last events.
