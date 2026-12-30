package handbook.ex07_universal_wf;

import handbook.common.Hook;
import handbook.common.structures.OneShotCas;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A wait-free universal construction: it turns any deterministic sequential object into a
 * concurrent one. Operations are appended to a shared log; every thread replays the log on its own
 * private copy of the object.
 *
 * <pre>
 *   announce[0..n-1]   each thread's pending node (helpers read these)
 *   head[0..n-1]       each thread's latest known log node
 *
 *   log:  [sentinel seq=1] -> [op seq=2] -> [op seq=3] -> ...
 *           each node holds a OneShotCas that decides its successor
 * </pre>
 *
 * <p>The only difference from the lock-free construction is the choice of what to propose. A
 * lock-free log proposes your own node, so one thread can lose every race. Here, when the next log
 * position is {@code s}, everybody proposes the pending node of thread {@code s mod n} if that
 * thread has announced one that is not yet in the log. Positions rotate through all {@code n}
 * threads, so an announced operation is chosen within {@code n} positions and a call needs at most
 * {@code n + 1} loop iterations, however the others are scheduled.
 *
 * <p>Threads are numbered {@code 0..n-1} by the caller, one thread per number at a time. The guide
 * is {@code docs/ex07_universal_wf.md}.
 *
 * @param <S> the sequential object's state type; its operations must be deterministic
 * @param <R> the result type of the operations
 */
public final class WaitFreeUniversal<S, R> {
  /** Array cells between two threads' slots, so no two threads write the same cache line. */
  static final int STRIDE = 16;

  /** A log entry: one operation plus the consensus cell that picks the next entry. */
  private static final class Node<S, R> {
    /** The operation; {@code null} only for the sentinel. Written once before publication. */
    final Function<S, R> op;

    /** Decides this node's successor; all threads that reach this node propose here. */
    final OneShotCas<Node<S, R>> consensus;

    /**
     * Position in the log, or 0 while the node is not yet in it. Written (by any thread) only after
     * the predecessor's {@code next}; volatile so a reader that sees it sees that link.
     */
    volatile long seq;

    /** The decided successor, copied from {@code consensus} so replay needs no CAS cell. */
    volatile Node<S, R> next;

    Node(Function<S, R> op, long seq, Hook hook) {
      this.op = op;
      this.seq = seq;
      this.consensus = new OneShotCas<>(hook);
    }
  }

  private final int count;
  private final Hook hook;

  /** {@code announce[i]} is thread i's latest node; written by thread i, read by everyone. */
  private final AtomicReferenceArray<Node<S, R>> announce;

  /** {@code head[i]} is thread i's latest known node; written by thread i, read by everyone. */
  private final AtomicReferenceArray<Node<S, R>> head;

  /** Thread i's private object copy at slot {@code (i+1)*STRIDE}; only thread i touches it. */
  private final Object[] state;

  /** The last log node thread i has replayed; only thread i touches it. */
  private final Object[] replayed;

  /** Why thread i's copy can no longer be trusted, or null; only thread i touches it. */
  private final VirtualMachineError[] broken;

  /** Loop iterations of thread i's latest call; only thread i writes it. */
  private final int[] iterations;

  /**
   * Creates the object for {@code n} threads with no pause points.
   *
   * @param n the number of threads, at least 1
   * @param factory creates one fresh, equal initial state per thread
   */
  public WaitFreeUniversal(int n, Supplier<S> factory) {
    this(n, factory, Hook.NONE);
  }

  /**
   * Creates the object for {@code n} threads. Pause points: {@code universal.afterAnnounce} (the
   * operation is announced, nothing else done) and {@code universal.afterDecide} (after each
   * consensus call), plus the {@code oneshot.*} points of the per-node cells.
   *
   * @param n the number of threads, at least 1
   * @param factory creates one fresh, equal initial state per thread
   * @param hook the pause points
   * @throws IllegalArgumentException if {@code n < 1}
   */
  public WaitFreeUniversal(int n, Supplier<S> factory, Hook hook) {
    this(n, factory, hook, 1);
  }

  /**
   * Test seam: starts the log at position {@code firstSeq}, to reach large positions quickly.
   *
   * @param n the number of threads, at least 1
   * @param factory creates one fresh, equal initial state per thread
   * @param hook the pause points
   * @param firstSeq the log position of the sentinel node; the public constructors use 1
   */
  WaitFreeUniversal(int n, Supplier<S> factory, Hook hook, long firstSeq) {
    if (n < 1) {
      throw new IllegalArgumentException("n must be at least 1");
    }
    Objects.requireNonNull(factory, "factory");
    this.count = n;
    this.hook = Objects.requireNonNull(hook, "hook");
    int cells = (n + 1) * STRIDE;
    announce = new AtomicReferenceArray<>(cells);
    head = new AtomicReferenceArray<>(cells);
    state = new Object[cells];
    replayed = new Object[cells];
    broken = new VirtualMachineError[cells];
    iterations = new int[cells];
    // One sentinel (seq 1 unless the test seam says otherwise) is every thread's announcement, head
    // and replay position.
    Node<S, R> sentinel = new Node<>(null, firstSeq, hook);
    for (int i = 0; i < count; i++) {
      announce.set(slot(i), sentinel);
      head.set(slot(i), sentinel);
      state[slot(i)] = factory.get();
      replayed[slot(i)] = sentinel;
    }
  }

  /**
   * Length of the per-thread arrays; tests check the padding at the far end.
   *
   * @return the number of array cells, padding included
   */
  int capacity() {
    return announce.length();
  }

  /**
   * Array index of thread {@code i}: slot 0 is one stride in, away from the array header.
   *
   * @param i the thread id
   * @return the index of that thread's cell
   */
  static int slot(int i) {
    return (i + 1) * STRIDE;
  }

  /**
   * Applies {@code op} to the shared object and returns its result.
   *
   * <p><b>Progress:</b> wait-free for the log step: the loop runs at most {@code n + 1} times (see
   * {@link #lastIterations}), each iteration is one wait-free consensus call, and no iteration
   * waits for another thread. The replay that follows is one pass over the log nodes appended since
   * this thread's last call; it is bounded by the operations others completed, not by this call's
   * own steps (the guide discusses this).
   *
   * <p><b>Linearization point:</b> the consensus call that puts this operation's node in the log
   * (the successful CAS in the {@link OneShotCas} of the node before it, possibly executed by a
   * helper).
   *
   * <p><b>Why it holds:</b> after announcing, the next log position is claimed by thread {@code s
   * mod n}'s pending node, so within {@code n} positions this node is proposed by everyone and
   * chosen. Every node has one successor, so the log is a single sequence.
   *
   * <p><b>If {@code op} throws,</b> the throwable reaches its caller only; other threads drop it
   * when they replay the operation. A {@link VirtualMachineError} (stack or memory exhausted) is
   * different: it normally says something about the thread that replays, not about the operation.
   * It always reaches the calling thread, whose copy may be incomplete from then on, so its later
   * calls are refused. An operation that itself needs too much stack or memory does this to every
   * thread that replays it.
   *
   * @param me this thread's number, {@code 0 <= me < n}
   * @param op a deterministic operation on a private copy of the state
   * @return the result {@code op} gave on the state as it was at its place in the log
   * @throws IllegalArgumentException if {@code me} is out of range
   * @throws IllegalStateException if an earlier call by thread {@code me} ended in a {@link
   *     VirtualMachineError} while it replayed operations
   */
  public R apply(int me, Function<S, R> op) {
    if (me < 0 || me >= count) {
      throw new IllegalArgumentException("thread number out of range: " + me);
    }
    Objects.requireNonNull(op, "op");
    int mySlot = slot(me);
    if (broken[mySlot] != null) {
      throw new IllegalStateException("this thread's copy is incomplete", broken[mySlot]);
    }
    Node<S, R> mine = new Node<>(op, 0, hook);
    // Step 1: announce, before reading the log position in step 2. The n + 1 bound relies on this
    // order: any decision made after the announcement is then seen by the read or counted as an
    // iteration. From now on any thread that reaches a position owned by me may append mine.
    announce.set(mySlot, mine);
    hook.at("universal.afterAnnounce");
    // Step 2: start from the highest node any thread has reached, so the loop does not re-walk
    // positions that are already decided. Others may append meanwhile; that only adds iterations
    // that are counted in the bound.
    head.set(mySlot, latest());
    int loops = 0;
    // Step 3: at most n + 1 iterations. seq == 0 means mine is not in the log yet (it is set by
    // whichever thread notices the decision first, possibly a helper).
    while (mine.seq == 0) {
      loops++;
      Node<S, R> before = head.get(mySlot);
      // HELPING: the position being filled is before.seq + 1; its owner is that number mod n.
      // If the owner has a pending node, propose it instead of mine.
      Node<S, R> owner = announce.get(slot((int) ((before.seq + 1) % count)));
      Node<S, R> prefer = owner.seq == 0 ? owner : mine;
      // LINEARIZATION POINT: the node chosen here (whoever proposed it) becomes the successor.
      Node<S, R> after = before.consensus.decide(prefer);
      hook.at("universal.afterDecide");
      // Publish the decision for replay: link first, then the position, so a reader that sees
      // the seq also sees the link. Every thread writes the same values; the repeats are harmless.
      before.next = after;
      after.seq = before.seq + 1;
      head.set(mySlot, after);
    }
    iterations[mySlot] = loops;
    // Step 4: mine is in the log; replay from the last position this thread saw up to mine.
    head.set(mySlot, mine);
    return replay(me, mine);
  }

  /** The node with the highest {@code seq} among all threads' heads. */
  private Node<S, R> latest() {
    Node<S, R> best = head.get(slot(0));
    for (int i = 1; i < count; i++) {
      Node<S, R> candidate = head.get(slot(i));
      if (candidate.seq > best.seq) {
        best = candidate;
      }
    }
    return best;
  }

  /**
   * Applies every log node after this thread's last position to its private state, up to and
   * including {@code mine}, and returns mine's result. Every node on the way has its link set,
   * because {@code mine.seq != 0} and links are written before positions.
   */
  @SuppressWarnings("unchecked")
  private R replay(int me, Node<S, R> mine) {
    int mySlot = slot(me);
    S mine0 = (S) state[mySlot];
    Node<S, R> at = (Node<S, R>) replayed[mySlot];
    R result = null;
    while (at != mine) {
      at = at.next;
      // Save the position first: an operation that throws is still in the log, so it must not be
      // replayed again, by this thread or any other.
      replayed[mySlot] = at;
      try {
        R r = at.op.apply(mine0);
        if (at == mine) {
          result = r;
        }
      } catch (VirtualMachineError e) {
        // THIS thread ran out of stack or memory, perhaps halfway through the operation. Its copy
        // may now differ from the others, so it must not be used again.
        broken[mySlot] = e;
        throw e;
      } catch (Throwable e) {
        // Another thread's operation threw: its caller gets the throwable, not this one, also when
        // it is an Error. Operations are deterministic, so the state change made before throwing is
        // the same on every copy.
        if (at == mine) {
          throw e;
        }
      }
    }
    return result;
  }

  /**
   * Returns how many loop iterations thread {@code me}'s latest call needed. It is at most {@code n
   * + 1}; the tests assert it.
   *
   * <p><b>Progress:</b> wait-free; one plain read, so call it only from thread {@code me}.
   *
   * <p><b>Linearization point:</b> none; it is a statistic about this thread's own last call, not
   * an operation on the shared object.
   *
   * <p><b>Why the bound holds:</b> see {@link #apply}: after the announcement every position's
   * owner proposes the pending node of thread {@code s mod n}, so it is chosen within {@code n}
   * positions. A call whose node a helper already appended before this thread entered the loop
   * reports 0.
   *
   * @param me the thread number
   * @return the iteration count of that thread's most recent {@link #apply}, 0 before the first
   */
  public int lastIterations(int me) {
    return iterations[slot(me)];
  }
}
