package handbook.ex09_aba;

import handbook.common.Backoff;
import handbook.common.Hook;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicStampedReference;

/**
 * The same recycling stack, repaired with an {@link AtomicStampedReference}: the top is a pair of a
 * node and a stamp, and every successful push or pop adds one to the stamp. A CAS must match both,
 * so a node that comes back after other operations carries a different stamp and the stale CAS
 * fails.
 *
 * <p>Limit: the stamp is a 32-bit int and wraps after 2^32 successful operations; ABA is then
 * possible again, but only if a thread stays frozen across exactly a multiple of 2^32 operations.
 * {@code AtomicStampedReference} allocates a small pair object per successful CAS, so this version
 * may be slower than example 11; not measured.
 *
 * <p>Guide: {@code docs/ex09_aba.md}. AMP chapter 10.
 *
 * @param <T> the element type; {@code null} elements are rejected
 */
public final class PooledStackStamped<T> implements PooledStack<T> {

  /** A reusable cell. Both fields are volatile because a stale reader may read a recycled node. */
  private static final class Node<T> {
    volatile T value;
    volatile Node<T> next;
  }

  private final AtomicStampedReference<Node<T>> top = new AtomicStampedReference<>(null, 0);
  private final Queue<Node<T>> pool = new ConcurrentLinkedQueue<>();
  private final AtomicInteger allocated = new AtomicInteger();
  private final Hook hook;

  /** Creates an empty stack with no pause points. */
  public PooledStackStamped() {
    this(Hook.NONE);
  }

  /**
   * Creates an empty stack that calls {@code hook} at {@code push.beforeCas} and {@code
   * pop.afterReadNext}.
   *
   * @param hook the pause points, usually a stall-test gate
   */
  public PooledStackStamped(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Pushes a value on a recycled or new node.
   *
   * <p>Progress: lock-free: a CAS fails only because another push or pop succeeded. Linearization
   * point: the successful CAS that swings the top to the node and adds one to the stamp.
   *
   * @param value the value to push
   * @throws NullPointerException if {@code value} is null
   */
  @Override
  public void push(T value) {
    Objects.requireNonNull(value, "value");
    Node<T> node = pool.poll();
    if (node == null) {
      node = new Node<>();
      allocated.incrementAndGet();
    }
    node.value = value;
    int[] stamp = new int[1];
    Backoff backoff = null;
    while (true) {
      Node<T> seen = top.get(stamp); // node and stamp read together
      node.next = seen;
      hook.at("push.beforeCas");
      // LINEARIZATION POINT: the CAS needs the same node AND the same stamp.
      if (top.compareAndSet(seen, node, stamp[0], stamp[0] + 1)) {
        return;
      }
      if (backoff == null) {
        backoff = new Backoff();
      }
      backoff.backoff();
    }
  }

  /**
   * Removes and returns the top value.
   *
   * <p>Progress: lock-free, for the same reason as {@link #push}. Linearization point: the
   * successful CAS, which also adds one to the stamp; for an empty stack, the read of {@code null}.
   * It is correct under node reuse because any push or pop since the read changed the stamp, so the
   * CAS fails and the pop retries from a fresh read.
   *
   * @return the removed value, or {@code null} if the stack was empty
   */
  @Override
  public T pop() {
    int[] stamp = new int[1];
    Backoff backoff = null;
    while (true) {
      Node<T> seen = top.get(stamp);
      if (seen == null) {
        return null; // LINEARIZATION POINT (empty case): the read saw null
      }
      Node<T> below = seen.next;
      hook.at("pop.afterReadNext");
      // LINEARIZATION POINT: the same CAS as the broken stack, plus the stamp check. If seen was
      // popped and reused since our read, the stamp is different and this fails.
      if (top.compareAndSet(seen, below, stamp[0], stamp[0] + 1)) {
        T value = seen.value;
        seen.value = null; // only the CAS winner owns seen; stale readers read value after a win
        pool.add(seen);
        return value;
      }
      if (backoff == null) {
        backoff = new Backoff();
      }
      backoff.backoff();
    }
  }

  /**
   * Returns the current stamp: the number of successful pushes and pops so far, modulo 2^32.
   *
   * <p>Progress: wait-free (one read). Linearization point: that read.
   *
   * @return the stamp
   */
  public int stamp() {
    return top.getStamp();
  }

  @Override
  public List<T> snapshot() {
    List<T> values = new ArrayList<>();
    Node<T> node = top.getReference();
    while (node != null && values.size() <= MAX_SNAPSHOT) {
      values.add(node.value);
      node = node.next;
    }
    return values;
  }

  @Override
  public int nodesAllocated() {
    return allocated.get();
  }

  @Override
  public String describe() {
    return PooledStack.super.describe() + "   [stamp " + stamp() + "]";
  }
}
