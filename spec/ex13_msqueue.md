### 13. Michael–Scott queue

- **Build:** `MichaelScottQueue<T>` with `enqueue` and `dequeue`; an empty `dequeue` returns `null`.
- **How it works:** A linked list with a dummy node at the head. Enqueue takes two steps: CAS the last node’s `next`, then CAS `tail` forward. Any thread that finds `tail` lagging advances it before continuing.
- **Order of checks in dequeue:** Read `head`, `tail` and `head.next`; re-check `head`. If `head == tail` and `next` is `null`, return empty. If `head == tail` and `next` is not `null`, advance `tail` and retry. Otherwise read the value from `next`, then CAS `head`.
- **Linearizes at:** the `next` CAS for enqueue, the `head` CAS for dequeue, and the read of `head.next` as `null` for empty.
- **Hook:** `enq.afterLink`, `deq.beforeCas`.
- **Demo:** Freeze an enqueuer at `enq.afterLink` and show another thread repairing `tail`. This helping step is the main lesson.
- **Tests:** `LinChecker` with a queue model, per-producer FIFO order, `Conservation`, and stall tests at both hooks.
- **Pitfall:** The new dummy keeps a reference to the removed value. Clear it after the `head` CAS, and only from the thread that won.
