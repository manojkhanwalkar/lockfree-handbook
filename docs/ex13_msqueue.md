# Example 13: Michael–Scott queue

Package `handbook.ex13_msqueue`. Source: `MichaelScottQueue.java`, `Demo.java`.

## 1. What you will learn

You will build a FIFO queue that many threads can use at once without locks, and see how threads *help* each other finish half-done work. Progress guarantee: **lock-free**. AMP chapter: 10.

## 2. The problem

A queue guarded by one lock is simple, but a thread that is descheduled while holding the lock stops every other thread. A naive lock-free attempt fails too: adding a node needs two changes (link the node, move `tail`), and one CAS can only change one location. If a thread stops between the two changes, the queue is in a state other threads do not expect.

## 3. The idea

Think of a checkout line with a rope at the end. To join you clip your name card to the last card (step one), then move the rope marker behind you (step two). If you freeze after step one, the next person sees the marker is not at the last card. Instead of waiting, they move the marker themselves and carry on. Nobody ever waits for a frozen thread.

The list always begins with a *dummy* node, so an empty queue is never a special shape. `head` points at the dummy; the first item is `head.next`.

## 4. Code structure

| Class | Role |
|---|---|
| `MichaelScottQueue<T>` | The queue: `enqueue`, `dequeue`, and `isTailLagging` (a diagnostic read). Its private `Node` holds `value` and an `AtomicReference` `next`. |
| `Demo` | Freezes an enqueuer and shows the repair, then a concurrent conservation run. |

Uses from `handbook.common`: `Hook` (pause points `enq.afterLink` and `deq.beforeCas`), and in the demo `StallTest`, `Workers`, `Conservation`, `Config`.

## 5. Code walkthrough

**enqueue.** Read `tail` and `tail.next`, then re-check `tail` so the pair is consistent.

```java
if (next != null) {
  // HELPING: tail is lagging; ...
  tail.compareAndSet(last, next);
  continue;
}
...
// LINEARIZATION POINT: once this CAS succeeds the item is in the queue.
if (last.next.compareAndSet(null, node)) {
  // A stall test freezes the thread here: linked, but tail not yet moved.
  hook.at("enq.afterLink");
  ...
  tail.compareAndSet(last, node);
  return;
}
```

If `next` is not null, someone linked a node and has not moved `tail`: help, then retry. Otherwise try to link. After a successful link, one attempt to move `tail`; a failure just means a helper did it.

**dequeue.** Read `head`, `tail`, `head.next`, then re-check `head`.

```java
if (first == last) {
  if (next == null) {
    // Dummy is also last and has no successor: the queue is empty.
    return null;
  }
  // HELPING: ...
  tail.compareAndSet(last, next);
  continue;
}
...
T value = next.value;
...
hook.at("deq.beforeCas");
...
// LINEARIZATION POINT: when this CAS succeeds the item has left the queue.
if (head.compareAndSet(first, next)) {
  // Only the winner reaches here. ...
  next.value = null;
  return value;
}
```

`head` must never pass `tail`, which is why a lagging `tail` is advanced first. The value is read *before* the CAS, as in the original algorithm, where a node could be reused as soon as it was dequeued. Here only the winner of the CAS ever clears the value, so the order is a safe habit and not a necessity.

## 6. Picture it

```
quiescent:   head -> [dummy] -> [a] -> [b] -> null        tail -> [b]
frozen:      enqueuer linked [c]:  ... [b] -> [c] -> null  tail -> [b]   (lagging)
helped:      another thread CASes tail from [b] to [c]     tail -> [c]
after deq:   head -> [a] (new dummy, value cleared) -> [b] -> [c]
```

Two threads interleaving:

```
T1 enqueue(c)                      T2 enqueue(d)
read tail=[b], next=null
CAS [b].next null->[c]  ok  (LP)
  ... frozen ...                   read tail=[b], next=[c]   (lagging)
                                   CAS tail [b]->[c]         (helping)
                                   read tail=[c], next=null
                                   CAS [c].next null->[d] ok (LP)
resumes: CAS tail [b]->[c] fails (already done), returns
```

## 7. Why it is correct

*Linearization points:* enqueue takes effect at the successful CAS of `next`; dequeue at the successful CAS of `head`; an empty dequeue at its read of `head.next` as null (the re-check of `head` shows the dummy was still the head then). Because `next` goes from null exactly once, nodes are ordered by who won that CAS, and `head` only moves along that order, so items leave in the order they were linked: FIFO.

*Progress:* a CAS or a retry loop iteration fails only because another thread's CAS succeeded, or because a helping step ran. So in any stretch of steps some call finishes (lock-free). No thread is waited on: a frozen enqueuer is repaired by the next caller. One thread can still lose races forever, so this is not wait-free.

*ABA:* garbage collection keeps a node from being reused while referenced, so a CAS that sees the same node sees the same node.

## 8. Run it

```
java -cp target/classes handbook.ex13_msqueue.Demo
```

```
handbook.seed=7 (replay with -Dhandbook.seed=7)
Seed 7 (replay with -Dhandbook.seed)
== Scenario 1: an enqueuer freezes after linking ==
victim frozen after linking; tail lagging = true
helper enqueued; tail lagging = false
dequeued in order: frozen, helper
== Scenario 2: concurrent producers and consumers ==
8 threads, 160000 items: taken 160000, left 0, none lost or duplicated
All checks passed.
```

Notice that the helper finishes while the victim is still frozen, `tail` is repaired by the helper, and the frozen item still comes out first. (The seed line and thread count depend on your machine.)

## 9. Common mistakes

- **Not re-checking after reading.** Without the `tail` and `head` re-checks, the three reads can come from different moments and the decision (empty? lagging?) is wrong.
- **Not helping.** If dequeue returns "empty" while `tail` lags, it loses an item that is already linked; if enqueue spins waiting for the slow thread, it is no longer lock-free.
- **Retrying the `tail` CAS after linking.** The item is already in; looping could spin on a helped queue for nothing.
- **Reading the value after the head CAS in a queue that reuses nodes.** The node may already carry another item. This queue does not reuse nodes, so here the late read would do no harm.
- **Leaving the value in the new dummy.** The dummy then keeps a removed item alive, a memory leak. Clear it, and only from the thread that won the CAS.

## 10. When to use it

The JDK's `java.util.concurrent.ConcurrentLinkedQueue` is built on this algorithm. Prefer it in real code; use this example to learn why it works. For a bounded queue or backpressure, use an `ArrayBlockingQueue` or `LinkedBlockingQueue`.

## 11. Try it yourself

1. Remove the helping step in `dequeue` and run the tests. Which test fails, and why?
2. Freeze two enqueuers at `enq.afterLink` (`maxFrozen` 2). Can the other threads still finish? Draw the list.
3. Add a `size()` method. Why can it not be linearizable if it just walks the list?
