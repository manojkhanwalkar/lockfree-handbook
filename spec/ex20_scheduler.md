### 20. Work-stealing scheduler

- **Build:** `StealingPool`, a small fork/join pool with one deque per worker, plus `Task` and `TerminationDetector`.
- **How it works:** Workers run their own newest task first, and steal the oldest task from a random victim when idle. A parent task never waits for its children. Each parent holds an atomic count of unfinished children, and the child that brings it to zero runs the parent’s continuation.
- **Termination:** Keep an atomic count of outstanding tasks. Increment it *before* a task becomes visible and decrement it *after* the task finishes. The pool is done when it reaches zero.
- **Progress:** Scheduling is lock-free. Task bodies are arbitrary code, and idle workers back off and may park briefly.
- **Demo:** Parallel merge sort of 1 million integers and an N-Queens count for N = 10 (724 solutions). Print tasks run and stolen per worker.
- **Tests:** Results match a sequential run. Every task runs exactly once. The pool terminates across 1,000 tiny jobs. An exception in a task reaches the caller and does not hang the pool.
- **Pitfall:** Decrementing before the continuation is scheduled lets the count touch zero too early.
