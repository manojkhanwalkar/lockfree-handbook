### 15. Ordered list set

- **Build:** `LockFreeListSet<T extends Comparable<? super T>>` with `add`, `remove` and `contains`. Compare elements themselves, not hash codes, so collisions cannot lose items.
- **How it works:** Each node’s `next` is an `AtomicMarkableReference`; the mark means “this node is deleted”. Remove marks first, then unlinks. `find` unlinks every marked node it passes and restarts if an unlink CAS fails.
- **Linearizes at:** the link CAS for add and the marking CAS for remove. An unsuccessful call linearizes at a point during its traversal.
- **Progress:** `add` and `remove` are lock-free. `contains` never writes and never restarts, so it is wait-free when the set of possible keys is finite. With unlimited keys, new nodes could keep appearing ahead of it.
- **Hook:** `remove.afterMark`, `add.beforeCas`.
- **Demo:** Freeze a remover after marking. Show `contains` returning `false` and another thread unlinking the node.
- **Tests:** `LinChecker` with a set model; per-key balance (successful adds minus successful removes is 0 or 1 and matches `contains`); stall tests at both hooks.
- **Pitfall:** Checking the mark and changing the pointer must be one CAS. Show in the tutorial page how a separate flag loses a concurrent insert.
