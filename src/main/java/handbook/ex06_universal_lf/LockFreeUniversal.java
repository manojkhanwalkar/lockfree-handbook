package handbook.ex06_universal_lf;

import handbook.common.Hook;
import handbook.common.structures.OneShotCas;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Turns any deterministic sequential object into a linearizable concurrent one, without locks.
 *
 * <p>The idea: every operation becomes a node in a shared, append-only log. The log order is the
 * order of the operations. Each node holds a one-shot consensus cell ({@link OneShotCas}) that
 * decides which node comes next, so all threads agree on one log. Nobody touches shared object
 * state: each thread keeps a private copy of the object and replays the log on it, remembering how
 * far it got. A call therefore replays only the nodes added since the thread's previous call.
 *
 * <pre>
 *   root --next--> [op1] --next--> [op2] --next--> [op3] --next--> null
 *    seq 0          seq 1           seq 2           seq 3
 *
 *   thread A: private copy S_A, position = [op3]   (has replayed op1..op3)
 *   thread B: private copy S_B, position = [op1]   (has replayed op1; replays op2, op3 next call)
 * </pre>
 *
 * <p>Requirements on the operations: they must be deterministic (same state in, same effect out)
 * and may touch only the state they are given, because every thread runs every operation once on
 * its own copy. Guide: {@code docs/ex06_universal_lf.md}.
 *
 * <p>Limits: the log is never trimmed (the instance holds {@code root}, so memory grows with every
 * operation ever applied, and an idle thread's old position pins the part of the log behind it even
 * if the root were dropped); every thread holds a full copy of the object; reads are logged and
 * replayed like writes; each call costs time proportional to the operations other threads added
 * since the caller's last call.
 *
 * @param <S> the type of the sequential object
 */
public final class LockFreeUniversal<S> {
  /** One logged operation. Nodes are shared by all threads and never modified after publication. */
  private static final class Node<S> {
    /** The operation, or {@code null} for the root. Final, so safely published by the CAS. */
    final Function<S, ?> op;

    /** Decides the next node: the first node proposed here wins, for every thread. */
    final OneShotCas<Node<S>> next = new OneShotCas<>();

    /**
     * Position in the log (root is 0). Written only after {@code next} of the predecessor is
     * decided, and always with the same value by every thread that writes it, so it is volatile but
     * needs no CAS.
     */
    volatile long seq;

    Node(Function<S, ?> op) {
      this.op = op;
    }
  }

  /** One thread's private replica; touched only by its owner thread, so no atomics needed. */
  private static final class Local<S> {
    /** The last node this thread replayed. Everything up to it is already in {@code state}. */
    Node<S> position;

    final S state;

    /** Why the copy can no longer be trusted, or null while it is good. */
    VirtualMachineError broken;

    Local(Node<S> position, S state) {
      this.position = position;
      this.state = state;
    }
  }

  /** The start of the log. The instance keeps it so a new thread can replay from the beginning. */
  private final Node<S> root = new Node<>(null);

  /**
   * Per-thread replica. Per-instance on purpose (each universal object has its own replicas), which
   * is why it is not static.
   */
  @SuppressWarnings("ThreadLocalUsage")
  private final ThreadLocal<Local<S>> local;

  private final Hook hook;

  /**
   * Creates a concurrent object with no pause points.
   *
   * @param factory creates a fresh sequential object; called once per thread that uses this object,
   *     so every call must return an object in the same initial state
   * @throws NullPointerException if {@code factory} is {@code null}
   */
  public LockFreeUniversal(Supplier<S> factory) {
    this(factory, Hook.NONE);
  }

  /**
   * Creates a concurrent object that calls {@code hook} at {@code universal.beforeDecide} (about to
   * propose) and {@code universal.afterDecide}: right after a thread proposed its node at the end
   * of the log, before it replays anything.
   *
   * @param factory creates a fresh sequential object, once per thread that uses this object
   * @param hook the pause points, normally {@link Hook#NONE}
   * @throws NullPointerException if an argument is {@code null}
   */
  public LockFreeUniversal(Supplier<S> factory, Hook hook) {
    Objects.requireNonNull(factory, "factory");
    this.hook = Objects.requireNonNull(hook, "hook");
    this.local = ThreadLocal.withInitial(() -> new Local<>(root, factory.get()));
  }

  /**
   * Applies {@code op} to the shared object and returns its result.
   *
   * <p><b>Progress:</b> lock-free, not wait-free. Each loop round either finds a node somebody else
   * decided or proposes this call's node; a round that does not place this node means another
   * thread's node was placed. So some call always finishes, but one unlucky thread can keep losing
   * the race for the end of the log. The qualifier: replay time depends on how many operations were
   * added since this thread's last call.
   *
   * <p><b>Linearization point:</b> the successful {@link OneShotCas#decide} that makes this call's
   * node the successor of the log's last node. From then on every thread replays it at that exact
   * position, even if this thread freezes before it computes its own result.
   *
   * <p><b>Why it holds:</b> {@code next} of each node is decided once, so the log is one chain that
   * every thread sees in the same order, and a deterministic operation replayed on a copy of the
   * same history gives the same result everywhere. A round's decide is wait-free (one CAS, no
   * loop), and a thread only loops again after the log grew by one decided node.
   *
   * <p>If {@code op} throws, it throws on every replica in the same way (it is deterministic), so
   * the throwable reaches the caller and other threads swallow it while replaying that node,
   * whatever its type (an {@link Error} or a sneaky checked exception included): it belongs to the
   * owner, not to the thread that replays. The caller's own throwable propagates unchanged.
   *
   * <p>A {@link VirtualMachineError} (stack or memory exhausted) is different: it normally says
   * something about the thread that replays, not about the operation. It always reaches the calling
   * thread, whose copy may be incomplete from then on, so its later calls are refused. An operation
   * that itself needs too much stack or memory does this to every thread that replays it.
   *
   * @param op the operation on the sequential object, deterministic, not {@code null}
   * @param <R> the result type
   * @return what {@code op} returned when replayed at its log position, possibly {@code null}
   * @throws NullPointerException if {@code op} is {@code null}
   * @throws IllegalStateException if an earlier call by this thread ended in a {@link
   *     VirtualMachineError} while it replayed operations
   */
  public <R> R apply(Function<S, R> op) {
    Objects.requireNonNull(op, "op");
    // Our candidate node. It is not visible to anyone until a decide picks it.
    Node<S> mine = new Node<>(op);
    // Our private replica and how far it has replayed. No other thread touches this.
    Local<S> replica = local.get();
    if (replica.broken != null) {
      throw new IllegalStateException("this thread's copy is incomplete", replica.broken);
    }
    Node<S> last = replica.position;
    while (true) {
      // Step 1: look for the successor of the last node we replayed. Other threads may have
      // appended any number of nodes since our previous call.
      Node<S> next = last.next.get();
      if (next == null) {
        // Step 2: we are at the end of the log. Propose our node. LINEARIZATION POINT when the
        // returned node is ours. If another thread proposed first, we get its node back instead
        // and simply replay it; our node is still unplaced.
        hook.at("universal.beforeDecide");
        next = last.next.decide(mine);
        // A stall test freezes a thread here: its node may already be in the log, unreplayed.
        hook.at("universal.afterDecide");
      }
      // Step 3: number the node, after its predecessor's next was decided (that is, after it is
      // linked). Every thread computes the same number, so racing writes agree. HELPING: a
      // thread that finds a node whose owner is frozen numbers it, so the log stays consistent.
      next.seq = last.seq + 1;
      // Step 4: replay on our private copy. Advance the position first so an exception from our
      // own operation cannot make us replay the node twice.
      replica.position = next;
      last = next;
      try {
        if (next == mine) {
          // Our node: its result is what the caller gets.
          return op.apply(replica.state);
        }
        var unused = next.op.apply(replica.state); // result belongs to the owner
      } catch (VirtualMachineError e) {
        // THIS thread ran out of stack or memory, perhaps halfway through the operation. Our copy
        // may now differ from the others, so it must not be used again.
        replica.broken = e;
        throw e;
      } catch (Throwable e) {
        if (next == mine) {
          throw e;
        }
        // The same throwable happened on the owner's replica and went to the owner (also an
        // Error or a sneaky checked exception). It must not escape into this unrelated call.
        // Replicas stay identical because the operation is deterministic: nothing to do.
      }
      // Step 5: our node is not placed yet; look for the next successor.
    }
  }

  /**
   * Counts the nodes in the log from the root.
   *
   * <p><b>Progress:</b> lock-free (a walk that ends when no more nodes arrive; each step reads one
   * volatile), diagnostic only; <b>linearization point:</b> none, the count is a snapshot that may
   * be stale when returned.
   *
   * @return the number of operations logged so far
   */
  long logLength() {
    long count = 0;
    for (Node<S> n = root.next.get(); n != null; n = n.next.get()) {
      count++;
    }
    return count;
  }

  /**
   * Checks that the log's sequence numbers run 1, 2, 3 and so on. Diagnostic: it is only valid when
   * no call is running.
   *
   * @return {@code true} if every node is numbered one more than its predecessor
   */
  boolean sequenceNumbersConsecutive() {
    long expected = 1;
    for (Node<S> n = root.next.get(); n != null; n = n.next.get()) {
      if (n.seq != expected++) {
        return false;
      }
    }
    return true;
  }
}
