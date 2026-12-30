package handbook.ex13_msqueue;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A lock-free unbounded FIFO queue (Michael and Scott, 1996). Guide: {@code docs/ex13_msqueue.md}.
 *
 * <p>The queue is a singly linked list that always starts with a <em>dummy</em> node. {@code head}
 * points at the dummy; the first real item sits in {@code head.next}. {@code tail} points at the
 * last node, or at the node before it while an enqueue is half done. Enqueue takes two steps (link
 * the new node, then move {@code tail}); any thread that finds {@code tail} lagging finishes that
 * second step for the slow thread. That is the helping idea this example teaches.
 *
 * <pre>
 *   head           tail
 *    |              |
 *    v              v
 *  [dummy] -> [a] -> [b] -> null        (quiescent: tail is the last node)
 *
 *   head           tail     (an enqueuer froze after linking [c])
 *    |              |
 *    v              v
 *  [dummy] -> [a] -> [b] -> [c] -> null (tail lags by one; others repair it)
 * </pre>
 *
 * <p>Garbage collection removes the ABA problem here: a node cannot be reused while any thread
 * still holds a reference to it, so a CAS that sees the same node object sees the same node.
 *
 * @param <T> the element type
 */
public final class MichaelScottQueue<T> {

  /**
   * A list node. {@code next} is written by CAS only (null to successor, once). {@code value} is
   * written once before the node is published, and cleared once by the dequeuer that made this node
   * the new dummy.
   */
  private static final class Node<T> {
    // Volatile: a losing dequeuer may read it while the winner clears it. Losers discard what they
    // read, because their head CAS fails.
    volatile T value;
    final AtomicReference<Node<T>> next = new AtomicReference<>();

    Node(T value) {
      this.value = value;
    }
  }

  // Read by every enqueuer and dequeuer; atomic because dequeue CASes it. Written only by a
  // successful CAS in dequeue. Always points at the dummy node.
  private final AtomicReference<Node<T>> head;
  // Read by every enqueuer and dequeuer; atomic because enqueue and the helping steps CAS it.
  // Written only by CAS, in enqueue and in the helping steps. Never behind head.
  private final AtomicReference<Node<T>> tail;
  // Pause points for stall tests. Final and non-volatile on purpose (see spec).
  private final Hook hook;

  /** Creates an empty queue with no pause points. */
  public MichaelScottQueue() {
    this(Hook.NONE);
  }

  /**
   * Creates an empty queue.
   *
   * @param hook called at {@code enq.afterLink} and {@code deq.beforeCas}; use {@link Hook#NONE} in
   *     production
   */
  public MichaelScottQueue(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
    Node<T> dummy = new Node<>(null);
    this.head = new AtomicReference<>(dummy);
    this.tail = new AtomicReference<>(dummy);
  }

  /**
   * Appends an item at the tail.
   *
   * <p>Progress: lock-free. A retry means another thread's CAS succeeded, so some call finished; a
   * thread frozen after linking cannot block others because they advance {@code tail} for it.
   * Linearization point: the successful CAS of the last node's {@code next} (step 3).
   *
   * @param item the item to add, not null
   * @throws NullPointerException if {@code item} is null
   */
  public void enqueue(T item) {
    if (item == null) {
      throw new NullPointerException("item");
    }
    // The new node is private until the link CAS succeeds, so no one can see it half built.
    Node<T> node = new Node<>(item);
    while (true) {
      // Step 1: snapshot the tail and its successor. Either may be stale a moment later.
      Node<T> last = tail.get();
      Node<T> next = last.next.get();

      // Step 2: re-check that tail did not move while we read next. If it did, our pair
      // (last, next) may not belong together, so start again with fresh reads.
      if (last != tail.get()) {
        continue;
      }

      if (next != null) {
        // HELPING: tail is lagging; some enqueuer linked a node but has not moved tail yet.
        // Advance it for them. If the CAS fails, someone else already did; either way retry.
        tail.compareAndSet(last, next);
        continue;
      }

      // Step 3: link our node after the last one, only if nobody linked one first.
      // LINEARIZATION POINT: once this CAS succeeds the item is in the queue.
      if (last.next.compareAndSet(null, node)) {
        // A stall test freezes the thread here: linked, but tail not yet moved.
        hook.at("enq.afterLink");
        // Step 4: swing tail to the new node. A failure is fine: a helper already did it,
        // and the item is in the queue regardless, so we do not retry.
        tail.compareAndSet(last, node);
        return;
      }
      // The link CAS failed: another enqueuer won the race for last.next. Retry with fresh reads.
    }
  }

  /**
   * Removes and returns the oldest item.
   *
   * <p>Progress: lock-free. A failed CAS or a helping step means another thread made progress.
   * Linearization points: the successful CAS of {@code head} when an item is returned; the read of
   * {@code head.next} as null when the queue is empty.
   *
   * @return the oldest item, or {@code null} if the queue was empty
   */
  public T dequeue() {
    while (true) {
      // Step 1: snapshot head, tail and the first real node. Any may be stale a moment later.
      Node<T> first = head.get();
      Node<T> last = tail.get();
      // LINEARIZATION POINT (empty case): reading null here, with head unchanged (step 2),
      // means the queue was empty at that instant.
      Node<T> next = first.next.get();

      // Step 2: re-check head. If it moved, the three reads may not be consistent; retry.
      if (first != head.get()) {
        continue;
      }

      if (first == last) {
        if (next == null) {
          // Dummy is also last and has no successor: the queue is empty.
          return null;
        }
        // HELPING: an enqueuer linked a node but has not moved tail. Dequeue must not pass
        // tail, so advance it first, then retry.
        tail.compareAndSet(last, next);
        continue;
      }

      // Step 3: read the value before the CAS, as the original algorithm does: where nodes are
      // reused, next may carry another item right after the CAS. Here only the thread that wins
      // the CAS clears next.value, so the order is a safe habit and not a necessity.
      T value = next.value;

      // A stall test freezes the thread here, between reading and swinging head.
      hook.at("deq.beforeCas");

      // Step 4: make next the new dummy, only if head is still what we read.
      // LINEARIZATION POINT: when this CAS succeeds the item has left the queue.
      if (head.compareAndSet(first, next)) {
        // Only the winner reaches here. Clear the value so the new dummy does not keep the
        // removed item alive (memory leak). Losers never clear, so a value is never lost.
        next.value = null;
        return value;
      }
      // The CAS failed: another dequeuer took this item first. Retry with fresh reads.
    }
  }

  /**
   * Reports whether {@code tail} currently lags, that is, a node has been linked but {@code tail}
   * has not yet been moved to it. Used by the demo and tests to show the helping step.
   *
   * <p>Progress: wait-free (two reads). Linearization points: {@code false} at the read of {@code
   * tail.next}; {@code true} at the read of {@code tail}, or at the link CAS if that came later.
   *
   * @return true if the last node is linked but not yet the tail
   */
  public boolean isTailLagging() {
    return tail.get().next.get() != null;
  }
}
