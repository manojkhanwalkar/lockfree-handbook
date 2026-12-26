package handbook.ex12_elimination;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * A lock-free stack with elimination backoff (Hendler, Shavit and Yerushalmi). The stack proper is
 * a Treiber stack: one {@link AtomicReference} to the top node. When a push or pop loses the CAS
 * race for the top, it does not hammer the top again: it visits an {@link EliminationArray}. A push
 * and a pop that meet there swap the item directly and never touch the top, so under heavy load the
 * opposite operations cancel each other and the top sees less traffic. Two pushes, or two pops,
 * that meet gain nothing and both go back to the top.
 *
 * <p>The central stack is this class's own copy of the Treiber design (an example may import only
 * its own package), and ABA is harmless for the same reason as there: nodes are immutable and never
 * reused, so garbage collection keeps a node alive while any thread holds it.
 *
 * <p>Guide: {@code docs/ex12_elimination.md}. AMP chapter 11.
 *
 * @param <T> the element type; {@code null} elements are rejected
 */
public final class EliminationStack<T> {
  /** One stack cell, immutable after construction. */
  private static final class Node<T> {
    final T value;
    final Node<T> next;

    Node(T value, Node<T> next) {
      this.value = value;
      this.next = next;
    }
  }

  /**
   * What a thread leaves in the array: a push carries its item, a pop carries none. A pop's "no
   * item" is the record's {@code push} flag being false, never a {@code null} offer, so a push-push
   * or pop-pop meeting cannot be mistaken for a swap.
   *
   * @param push true for a push offer, false for a pop offer
   * @param item the pushed item; {@code null} for a pop offer
   * @param <T> the element type
   */
  record Offer<T>(boolean push, T item) {}

  private static final long DEFAULT_WAIT_NANOS = 20_000;

  private final AtomicReference<Node<T>> top = new AtomicReference<>();
  private final EliminationArray<Offer<T>> array;
  private final long waitNanos;
  private final Hook hook;
  private final LongAdder eliminated = new LongAdder();
  private final LongAdder viaTop = new LongAdder();

  /** Creates an empty stack with a small array and no pause points. */
  public EliminationStack() {
    this(
        Math.max(1, Runtime.getRuntime().availableProcessors() / 2), DEFAULT_WAIT_NANOS, Hook.NONE);
  }

  /**
   * Creates an empty stack with pause points.
   *
   * @param hook called at {@code push.beforeCas}, {@code pop.beforeCas} and the exchanger's points
   */
  public EliminationStack(Hook hook) {
    this(Math.max(1, Runtime.getRuntime().availableProcessors() / 2), DEFAULT_WAIT_NANOS, hook);
  }

  /**
   * Creates an empty stack.
   *
   * @param width the number of exchange slots
   * @param waitNanos how long a thread waits for a partner at a slot, in nanoseconds
   * @param hook the pause points
   * @throws IllegalArgumentException if {@code width} is below 1 or {@code waitNanos} is negative
   */
  public EliminationStack(int width, long waitNanos, Hook hook) {
    if (waitNanos < 0) {
      throw new IllegalArgumentException("waitNanos must not be negative: " + waitNanos);
    }
    this.hook = Objects.requireNonNull(hook, "hook");
    this.array = new EliminationArray<>(width, hook);
    this.waitNanos = waitNanos;
  }

  /**
   * Pushes a value.
   *
   * <p>Progress: lock-free. A failed CAS on the top means another push or pop succeeded; a visit to
   * the array ends within the wait time whatever other threads do, and a thread frozen in the array
   * only blocks its own slot, which others skip. One thread may lose forever. Linearization point:
   * the successful CAS on the top; for an eliminated push, the exchanger's CAS to {@code BUSY},
   * ordered immediately before the pop it met.
   *
   * @param value the value to push
   * @throws NullPointerException if {@code value} is null
   */
  public void push(T value) {
    Objects.requireNonNull(value, "value");
    while (true) {
      Node<T> seen = top.get();
      Node<T> node = new Node<>(value, seen);
      hook.at("push.beforeCas");
      // LINEARIZATION POINT when it succeeds: the value is on the stack.
      if (top.compareAndSet(seen, node)) {
        viaTop.increment();
        return;
      }
      // Lost the race: instead of retrying the hot top at once, offer the value in the array.
      Offer<T> theirs = array.visit(new Offer<>(true, value), waitNanos);
      if (theirs != null && !theirs.push()) {
        eliminated.increment(); // met a pop: it took our value, so we are done
        return;
      }
      // No partner, or we met another push: nothing was exchanged, so retry the top.
    }
  }

  /**
   * Removes and returns the top value.
   *
   * <p>Progress: lock-free, for the same reason as {@link #push}. Linearization point: the
   * successful CAS on the top; for an empty stack, the read of {@code null}; for an eliminated pop,
   * the exchanger's CAS to {@code BUSY}, ordered immediately after the push it met.
   *
   * @return the removed value, or {@code null} if the stack was empty
   */
  public T pop() {
    while (true) {
      Node<T> seen = top.get();
      if (seen == null) {
        return null; // LINEARIZATION POINT (empty): the read saw no node
      }
      Node<T> below = seen.next;
      hook.at("pop.beforeCas");
      // LINEARIZATION POINT when it succeeds: the value has left the stack.
      if (top.compareAndSet(seen, below)) {
        viaTop.increment();
        return seen.value;
      }
      // Lost the race: offer a "pop" in the array and hope a push arrives.
      Offer<T> theirs = array.visit(new Offer<>(false, null), waitNanos);
      if (theirs != null && theirs.push()) {
        eliminated.increment(); // met a push: take its item directly
        return theirs.item();
      }
      // No partner, or we met another pop: retry the top.
    }
  }

  /**
   * Returns how many operations finished by an exchange (two per eliminated push-pop pair).
   *
   * <p>Progress: wait-free. Not linearizable: a {@link LongAdder} sum, an approximate count while
   * operations run and exact only at rest.
   *
   * @return the count
   */
  public long eliminatedOps() {
    return eliminated.sum();
  }

  /**
   * Returns how many operations finished by a CAS on the top.
   *
   * <p>Progress: wait-free. Not linearizable: a {@link LongAdder} sum, an approximate count while
   * operations run and exact only at rest.
   *
   * @return the count
   */
  public long topOps() {
    return viaTop.sum();
  }
}
