### 9. ABA and stamped references

- **Build:** `PooledStackBroken`, a stack that recycles nodes and uses a plain `AtomicReference`, and `PooledStackStamped`, which uses `AtomicStampedReference` and increments the stamp on every successful CAS.
- **How it works:** Reproduce the failure deterministically with a hook:
  1. The stack is A → B → C. Thread 1 starts a pop, reads top A and next B, and is frozen.
  2. Thread 2 pops A, pops B, then pushes a new value that reuses node A.
  3. Thread 1 resumes. Its CAS from A to B succeeds, although B is now in the free pool.
- **Hook:** `pop.afterReadNext`.
- **Demo:** Print the stack at each step, broken version first, then stamped.
- **Tests:** The broken version corrupts every time under the scripted schedule. The stamped version’s CAS fails and the pop retries correctly. Add a random stress run for the stamped version.
- **Pitfall:** Do not present this as a flaw in ordinary Java stacks. Example 11 allocates a fresh node per push and is safe.
