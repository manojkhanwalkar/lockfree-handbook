### 6. Lock-free universal construction

- **Build:** `LockFreeUniversal<S, R>`, which turns any deterministic sequential object into a concurrent one. Take a state factory and operations as `Function<S, R>`.
- **How it works:** Operations form a linked log. Each log node holds a one-shot CAS consensus for its successor. To apply an operation, find the latest node, propose your node as its successor, and repeat until yours is chosen. Then replay the log on your own private copy of the state.
- **Requirement:** Each thread keeps its private state and log position between calls, so it replays only new nodes. Set a node’s `next` before its sequence number.
- **Demo:** Turn an `ArrayDeque` and a `TreeMap` into concurrent objects with no extra code.
- **Tests:** `LinChecker` on the wrapped queue; no items lost under load; the stall test passes with a thread frozen after `decide`.
- **Hook:** `universal.afterDecide`.
- **Pitfall:** An idle thread holds its old log position, so the log behind it cannot be collected. Document this.
