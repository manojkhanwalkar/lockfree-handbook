package handbook.ex06_universal_lf;

import handbook.common.Hook;
import java.util.ArrayDeque;
import java.util.Objects;

/**
 * A concurrent FIFO queue made from a plain {@link ArrayDeque} and nothing else: the only code here
 * is two one-line operations handed to {@link LockFreeUniversal}.
 *
 * @param <T> the element type
 */
public final class UniversalQueue<T> {
  private final LockFreeUniversal<ArrayDeque<T>> object;

  /** Creates an empty queue. */
  public UniversalQueue() {
    this(Hook.NONE);
  }

  /**
   * Creates an empty queue with pause points.
   *
   * @param hook the pause points of the underlying {@link LockFreeUniversal}
   */
  public UniversalQueue(Hook hook) {
    object = new LockFreeUniversal<>(ArrayDeque::new, hook);
  }

  /**
   * Adds {@code value} at the tail. Progress and linearization point: those of {@link
   * LockFreeUniversal#apply} (lock-free; the successful decide on the log).
   *
   * @param value the element, not {@code null}
   * @throws NullPointerException if {@code value} is {@code null}
   */
  public void enqueue(T value) {
    Objects.requireNonNull(value, "value");
    object.apply(d -> {
      d.addLast(value);
      return null;
    });
  }

  /**
   * Removes and returns the head. Progress and linearization point: those of {@link
   * LockFreeUniversal#apply}.
   *
   * @return the oldest element, or {@code null} if the queue is empty
   */
  public T dequeue() {
    return object.apply(ArrayDeque::pollFirst);
  }
}
