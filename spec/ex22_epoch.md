### 22. Epoch-based reclamation

Java’s garbage collector makes manual reclamation unnecessary for ordinary heap nodes. Examples 21 and 22 pool nodes deliberately, so that the reader can see what C++ and off-heap Java code must handle.

- **Build:** `EpochDomain<N>` with `pin`, `unpin` and `retire`, and `EpochStack`, matching example 21’s workload.
- **How it works:** `pin` records the current global epoch as this thread’s active epoch. The epoch advances only when every active thread has recorded the current one. Tag a node with the global epoch, read *after* it is unlinked. Recycle it once the global epoch is at least two higher.
- **Progress:** `pin` is wait-free: one read and one volatile write. Reclamation is not robust, because one thread frozen while pinned stops all recycling.
- **Hook:** `epoch.whilePinned`.
- **Demo:** Run examples 21 and 22’s workloads with one reader frozen. Hazard pointers keep the retired count bounded; with epochs it grows until the reader resumes. To keep examples independent, print this example’s numbers and refer to example 21 in the text.
- **Tests:** The same poison and sum checks as example 21. Recycling stops while a reader is frozen and resumes after release.
- **Pitfall:** Tagging a node with the thread’s *pinned* epoch, instead of a fresh read, can recycle it too early.
