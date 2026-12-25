### 14. Kogan–Petrank wait-free queue

This goes beyond AMP. It turns example 13 into a wait-free queue by making threads complete each other’s calls in order of age. The source is the 2011 PPoPP paper linked at the end.

- **Build:** `WaitFreeQueue<T>` with `enqueue(int me, T)` and `dequeue(int me)`.
- **Data:** `Node` has a value, the enqueuer’s id, `next`, and an atomic `deqId` starting at -1. `Op` is an immutable record of `phase, pending, isEnqueue, node`. A shared `state` array holds one `Op` per thread.
- **How it works:**
  1. Choose a phase one higher than any in `state`, publish your `Op`, then help every pending operation whose phase is not larger than yours.
  2. To enqueue: link the node, mark the owner’s `Op` finished, then advance `tail`.
  3. To dequeue: point the owner’s `Op` at the current dummy, CAS the owner’s id into the dummy’s `deqId`, mark the `Op` finished, then advance `head`.

```java
void helpEnqueue(int id, long phase) {
    while (stillPending(id, phase)) {
        Node last = tail.get(), next = last.next.get();
        if (last != tail.get()) continue;
        if (next != null) { finishEnqueue(); continue; }
        Op op = state.get(id);
        if (op.pending() && op.phase() <= phase && op.isEnqueue()
                && last.next.compareAndSet(null, op.node())) { finishEnqueue(); return; }
    }
}

void finishEnqueue() {
    Node last = tail.get(), next = last.next.get();
    if (next == null) return;
    int id = next.enqId;
    Op cur = state.get(id);
    if (last == tail.get() && state.get(id).node() == next) {
        state.compareAndSet(id, cur, new Op(cur.phase(), false, true, next));
        tail.compareAndSet(last, next);
    }
}

void helpDequeue(int id, long phase) {
    while (stillPending(id, phase)) {
        Node first = head.get(), last = tail.get(), next = first.next.get();
        if (first != head.get()) continue;
        Op cur = state.get(id);
        if (first == last) {
            if (next != null) { finishEnqueue(); continue; }
            if (last == tail.get() && stillPending(id, phase))       // empty
                state.compareAndSet(id, cur, new Op(cur.phase(), false, false, null));
            continue;
        }
        if (!stillPending(id, phase)) break;
        if (first == head.get() && cur.node() != first
                && !state.compareAndSet(id, cur, new Op(cur.phase(), true, false, first))) continue;
        first.deqId.compareAndSet(-1, id);
        finishDequeue();
    }
}

void finishDequeue() {
    Node first = head.get(), next = first.next.get();
    int id = first.deqId.get();
    if (id == -1) return;
    Op cur = state.get(id);
    if (first == head.get() && next != null) {
        state.compareAndSet(id, cur, new Op(cur.phase(), false, false, cur.node()));
        head.compareAndSet(first, next);
    }
}
```

- **After helping:** Enqueue calls `finishEnqueue()` and dequeue calls `finishDequeue()` once more before returning. This stops `head` or `tail` from lagging behind a completed operation. Dequeue then returns `node.next.value`, or `null` when its `Op` has no node.
- **Hook:** `wfq.afterPublish`, `wfq.afterLink`.
- **Demo:** Freeze a thread straight after it publishes an enqueue. Show another thread completing the enqueue for it.
- **Tests:** `LinChecker`, FIFO per producer, `Conservation`, and stall tests with all but one thread frozen.
- **Pitfall:** `state` keeps a reference to each thread’s last node, which retains memory. Note it rather than fix it.
