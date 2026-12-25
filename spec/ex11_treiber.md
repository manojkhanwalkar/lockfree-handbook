### 11. Treiber stack

- **Build:** `TreiberStack<T>` with `push`, `pop` and `peek`; an empty `pop` returns `null`.
- **How it works:** A single `AtomicReference` points to the top node. Push links a new node to the current top and CASes. Pop CASes top to its successor. Back off after a failed CAS.
- **Linearizes at:** the successful CAS, or the read of `null` for an empty pop.
- **Hook:** `push.beforeCas`, `pop.beforeCas`.
- **Demo:** Walk through one forced CAS failure and retry, then run a mixed load.
- **Tests:** `LinChecker` with a stack model, `Conservation`, and stall tests at both hooks.
