# Example 13: Michael–Scott queue

Package `handbook.ex13_msqueue`. Source: `MichaelScottQueue.java`, `Demo.java`.

> **Before you start.** Level: core. Read first: [example 11](ex11_treiber.md). Terms used: [CAS](glossary.md#cas), [helping](glossary.md#helping), [sentinel or dummy node](glossary.md#sentinel), [linearization point](glossary.md#linearization-point), [lock-free](glossary.md#lock-free).

## 1. What you will learn

You will build a first-in, first-out queue that many threads can use at once without locks. You will also see how threads *help* each other finish half-done work.

**Progress guarantee:** lock-free. **AMP chapter:** 10.

## 2. The problem

The queue is a linked list with two shared pointers: `head` at the front and `tail` at the back. Adding an item needs **two** changes: link the new node after the last one, then move `tail` to it. One CAS can change only one place. So there is always a moment when the job is half done:

| Step | Thread 1 adds c | Queue | `tail` points to |
|---|---|---|---|
| 1 | | a, b | b |
| 2 | links c after b | a, b, c | b (one behind) |
| 3 | *stalls here* | a, b, c | b (one behind) |

What should the other threads do now? If they wait for thread 1 to move `tail`, one stalled thread stops everyone, exactly as with a lock. If they ignore the problem, they work with a wrong `tail`.

## 3. The idea

Think of a checkout line where a marker shows the last place. To join:

1. Stand behind the last person.
2. Move the marker behind you.

If you freeze after step 1, the next person sees that the marker is not at the last place. They do not wait for you. They **move the marker themselves** and carry on. This is called *helping*, and it is the main idea of this example.

A second, smaller idea: the list always begins with a *dummy* node that holds no item. `head` points at the dummy, and the first item is in `head.next`. So an empty queue needs no special case.

## 4. Code structure

| Class | Role |
|---|---|
| `MichaelScottQueue<T>` | The queue: `enqueue`, `dequeue`, and `isTailLagging` (a diagnostic read). Its private `Node` holds `value` and an `AtomicReference` `next`. |
| `Demo` | Freezes an enqueuer and shows the repair, then a concurrent conservation run. |

Uses from `handbook.common`: `Hook` (pause points `enq.afterLink` and `deq.beforeCas`), and in the demo `StallTest`, `Workers`, `Conservation`, `Config`.

## 5. Code walkthrough

**enqueue.** Read `tail` and `tail.next`, then check that `tail` has not moved, so that the two reads belong together.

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

- **`next` is not null:** someone linked a node and has not moved `tail`. Help, then retry.
- **`next` is null:** try to link our node. After a successful link, make one attempt to move `tail`. If that attempt fails, a helper has already done it.

**dequeue.** Read `head`, `tail` and `head.next`, then check that `head` has not moved.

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

`head` must never pass `tail`. That is why a lagging `tail` is moved first.

The value is read *before* the CAS, as in the original algorithm, where a node could be reused as soon as it was dequeued. Here only the winner of the CAS ever clears the value. So this order is a safe habit, not a necessity.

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

**Where each call takes effect (linearization points).**

| Call | Linearization point |
|---|---|
| `enqueue` | the successful CAS of the last node's `next` |
| `dequeue` that returns an item | the successful CAS of `head` |
| `dequeue` that returns `null` | its read of `head.next` as null; the re-check of `head` shows that the dummy was still the head then |

**Why items leave in order.** Each `next` goes from null to a node exactly once. So the nodes are ordered by who won that CAS. `head` moves only along these links, so items leave in the order in which they were linked.

**Progress: lock-free.** A thread goes round its loop again only because another thread's CAS succeeded or because a helping step ran. So in any long enough stretch of steps some call finishes. Nobody waits for a frozen enqueuer: the next caller repairs `tail`. One thread can still lose races forever, so this is not wait-free. Example 14 removes that weakness.

**No ABA problem.** Garbage collection never reuses a node that a thread still refers to. So a CAS that sees the same reference sees the same node.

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

What to notice:

- The helper finishes while the victim is still frozen, and it is the helper that repairs `tail`.
- The frozen thread's item still comes out first: it was in the queue from its link CAS on.

The seed line and the thread count depend on your machine.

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
