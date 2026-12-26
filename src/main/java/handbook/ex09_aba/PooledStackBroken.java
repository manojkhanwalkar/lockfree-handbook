package handbook.ex09_aba;

import handbook.common.Backoff;
import handbook.common.Hook;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A Treiber stack that recycles nodes and compares a plain reference: <strong>broken on
 * purpose</strong>. A pop reads the top node {@code A} and the node {@code B} below it, then CASes
 * {@code top} from {@code A} to {@code B}. If, between the read and the CAS, other threads pop
 * {@code A} and {@code B} and push a new value that reuses node {@code A}, the top is {@code A}
 * again, the CAS succeeds, and it installs {@code B}, which is already in the free pool.
 *
 * <p>This is not a flaw in ordinary Java stacks: example 11 allocates a fresh node per push, so a
 * node that a thread still holds is never reused. The flaw appears only because this class reuses
 * nodes, which is what a C or off-heap stack must do. Pause point: {@code pop.afterReadNext}.
 *
 * <p>Guide: {@code docs/ex09_aba.md}. AMP chapter 10.
 *
 * @param <T> the element type; {@code null} elements are rejected
 */
public final class PooledStackBroken<T> implements PooledStack<T> {

  /** A reusable cell. Both fields are volatile because a stale reader may read a recycled node. */
  private static final class Node<T> {
    volatile T value;
    volatile Node<T> next;
  }

  private final AtomicReference<Node<T>> top = new AtomicReference<>();

  /** Free nodes in FIFO order, so the node popped first is the first one reused. */
  private final Queue<Node<T>> pool = new ConcurrentLinkedQueue<>();

  private final AtomicInteger allocated = new AtomicInteger();
  private final Hook hook;

  /** Creates an empty stack with no pause points. */
  public PooledStackBroken() {
    this(Hook.NONE);
  }

  /**
   * Creates an empty stack that calls {@code hook} at {@code push.beforeCas} and {@code
   * pop.afterReadNext}.
   *
   * @param hook the pause points, usually a stall-test gate
   */
  public PooledStackBroken(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Pushes a value on a recycled or new node.
   *
   * <p>Progress: lock-free, as for example 11 (a failed CAS means another operation succeeded).
   * Linearization point: the successful CAS that swings {@code top} to the node. Unlike example 11
   * the stack is still wrong, because a pop can undo the push's neighbours (see {@link #pop()}).
   *
   * @param value the value to push
   * @throws NullPointerException if {@code value} is null
   */
  @Override
  public void push(T value) {
    Objects.requireNonNull(value, "value");
    Node<T> node = pool.poll(); // reuse a free node: this is what makes ABA possible
    if (node == null) {
      node = new Node<>();
      allocated.incrementAndGet();
    }
    node.value = value;
    Backoff backoff = null;
    while (true) {
      Node<T> seen = top.get();
      node.next = seen;
      hook.at("push.beforeCas");
      // LINEARIZATION POINT: when this CAS succeeds the value is on the stack.
      if (top.compareAndSet(seen, node)) {
        return;
      }
      if (backoff == null) {
        backoff = new Backoff();
      }
      backoff.backoff();
    }
  }

  /**
   * Removes and returns the top value, but may corrupt the stack under reuse.
   *
   * <p>Progress: lock-free in the sense that every step is one CAS retry loop, yet <em>not
   * correct</em>: the CAS compares only the node reference, and a recycled node has the same
   * reference with a different meaning. Linearization point: the successful CAS, when the schedule
   * is benign; after an ABA the history has no legal order (a value is popped twice).
   *
   * @return the removed value, or {@code null} if the stack was empty
   */
  @Override
  public T pop() {
    Backoff backoff = null;
    while (true) {
      Node<T> seen = top.get();
      if (seen == null) {
        return null; // LINEARIZATION POINT (empty case): the read saw null
      }
      // Step 1: read the node below. This is the read that can go stale.
      Node<T> below = seen.next;
      hook.at("pop.afterReadNext");
      // Step 2: unlink. The CAS only asks "is top still the same node object?". If seen was popped
      // and reused meanwhile the answer is yes, but below may already be popped and pooled.
      // LINEARIZATION POINT: when this CAS succeeds the value has left the stack.
      if (top.compareAndSet(seen, below)) {
        T value = seen.value;
        // The pooled node keeps its value (retention until reused): the demo needs a stale pop to
        // read the reused node's value, so it is not cleared here.
        pool.add(seen); // only the successful popper recycles a node
        return value;
      }
      if (backoff == null) {
        backoff = new Backoff();
      }
      backoff.backoff();
    }
  }

  @Override
  public List<T> snapshot() {
    List<T> values = new ArrayList<>();
    Node<T> node = top.get();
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
}
