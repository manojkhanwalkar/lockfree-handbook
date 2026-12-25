package handbook.ex11_treiber;

import handbook.common.Backoff;
import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A lock-free stack (Treiber, 1986). All state is one {@link AtomicReference} that points at the
 * top node; every node points at the node below it. Push and pop prepare their change privately and
 * publish it with one compare-and-set (CAS) on that reference; if the CAS fails, another thread
 * changed the top first, so the operation backs off and tries again from a fresh read.
 *
 * <pre>
 *   top --> [C] --> [B] --> [A] --> null
 *   push(D): new node D.next = C, then CAS(top, C, D)
 *   pop():   read C, read C.next = B, then CAS(top, C, B)
 * </pre>
 *
 * <p>Garbage collection makes the classic ABA problem harmless here: a popped node cannot be reused
 * while a thread still holds a reference to it, so a CAS that sees the same node sees the same
 * stack below it. (Example 9 shows what happens when nodes are pooled.)
 *
 * <p>Guide: {@code docs/ex11_treiber.md}. AMP chapter 11.
 *
 * @param <T> the element type; {@code null} elements are rejected
 */
public final class TreiberStack<T> {

  /**
   * One stack cell. Immutable after construction, so a thread that reads a node reference may read
   * its fields without further synchronisation: {@code final} fields are safely published.
   */
  private static final class Node<T> {
    final T value;
    final Node<T> next;

    Node(T value, Node<T> next) {
      this.value = value;
      this.next = next;
    }
  }

  /**
   * The top of the stack, or {@code null} when empty. Written only by successful CASes in {@link
   * #push} and {@link #pop}; read by every operation. It is atomic because many threads write it.
   */
  private final AtomicReference<Node<T>> top = new AtomicReference<>();

  /**
   * Pause points for stall tests ({@code push.beforeCas}, {@code pop.beforeCas}). Final and
   * non-volatile on purpose, so the hook adds no memory ordering that could hide a bug.
   */
  private final Hook hook;

  /** Creates an empty stack with no pause points. */
  public TreiberStack() {
    this(Hook.NONE);
  }

  /**
   * Creates an empty stack that calls {@code hook} at {@code push.beforeCas} and {@code
   * pop.beforeCas}.
   *
   * @param hook the pause points, usually a stall-test gate
   */
  public TreiberStack(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Pushes a value on top of the stack.
   *
   * <p>Progress: lock-free. A CAS fails only because another push or pop succeeded, so some thread
   * always finishes; one unlucky thread may retry forever. A thread frozen anywhere cannot block
   * the others. Linearization point: the successful CAS that swings {@code top} to the new node.
   *
   * @param value the value to push
   * @throws NullPointerException if {@code value} is null
   */
  public void push(T value) {
    if (value == null) {
      throw new NullPointerException("value");
    }
    Backoff backoff = null; // created only if we lose a race, so the fast path allocates nothing
    while (true) {
      // Step 1: take a private copy of the current top. Other threads may change it from now on.
      Node<T> seen = top.get();

      // Step 2: build the new node on top of what we saw. Nobody can see it yet.
      Node<T> node = new Node<>(value, seen);

      // Test hook: a stall test may freeze us here, between reading and publishing.
      hook.at("push.beforeCas");

      // Step 3: publish, but only if top is still the node we saw in step 1.
      // LINEARIZATION POINT: when this CAS succeeds the value is on the stack.
      if (top.compareAndSet(seen, node)) {
        return;
      }

      // The CAS failed: another thread pushed or popped meanwhile, so our node sits on a stale
      // base. Nothing was published, so discard it, back off to ease contention, and retry.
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
   * successful CAS that swings {@code top} to the next node; for an empty stack, the read of {@code
   * null} from {@code top}.
   *
   * @return the removed value, or {@code null} if the stack was empty
   */
  public T pop() {
    Backoff backoff = null;
    while (true) {
      // Step 1: take a private copy of the current top.
      Node<T> seen = top.get();

      // Step 2: an empty stack answers immediately.
      // LINEARIZATION POINT (empty case): the read above saw null, so the stack was empty then.
      if (seen == null) {
        return null;
      }

      // Step 3: find the node below. It is immutable, so this read cannot be stale or torn.
      Node<T> below = seen.next;

      // Test hook: a stall test may freeze us between reading and publishing.
      hook.at("pop.beforeCas");

      // Step 4: unlink the node, but only if top is still the one we read. A popped node never
      // returns to the stack (push always allocates a fresh node, and GC cannot reuse one we still
      // hold), so if top still equals seen, nothing below it changed and below is still correct.
      // LINEARIZATION POINT: when this CAS succeeds the value has left the stack.
      if (top.compareAndSet(seen, below)) {
        return seen.value;
      }

      // The CAS failed: top moved. Back off and retry from a fresh read; nothing was changed.
      if (backoff == null) {
        backoff = new Backoff();
      }
      backoff.backoff();
    }
  }

  /**
   * Returns the top value without removing it.
   *
   * <p>Progress: wait-free. It is one volatile read with no loop. Linearization point: that read of
   * {@code top}. The answer may already be stale when the caller uses it, as with any lock-free
   * read.
   *
   * @return the top value, or {@code null} if the stack is empty
   */
  public T peek() {
    // LINEARIZATION POINT: this read. Nodes are immutable, so the value read is the one that was
    // on top at that instant.
    Node<T> seen = top.get();
    return seen == null ? null : seen.value;
  }
}
