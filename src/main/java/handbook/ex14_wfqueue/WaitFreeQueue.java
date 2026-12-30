package handbook.ex14_wfqueue;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * A wait-free unbounded FIFO queue for a fixed number of threads (Kogan and Petrank, PPoPP 2011).
 * This goes beyond the textbook. Guide: {@code docs/ex14_wfqueue.md}.
 *
 * <p>The list part is the Michael-Scott queue of example 13: a linked list that starts with a dummy
 * node, with {@code head} at the dummy and {@code tail} at (or just behind) the last node. Example
 * 13 is only lock-free, because one unlucky thread can lose every CAS race forever. Here each
 * thread first <em>announces</em> its call in a shared {@code state} array, together with a phase
 * number (a ticket: later calls get bigger numbers). Then it helps every announced call whose phase
 * is not larger than its own, in id order (as the paper does; not oldest first), itself included. A
 * call returns only when every call pending with a phase not larger than its own is finished. So a
 * call that is announced is finished by someone within a number of steps that depends only on the
 * thread count (the paper's argument; the tests measure {@code 4n + 8}, which is not a proof, see
 * {@link #enqueue}).
 *
 * <pre>
 *   state[0] = Op(phase 7, pending, enqueue, node d)       announced, not yet linked
 *   state[1] = Op(phase 5, done,    dequeue, node b)       finished, remembers the old dummy
 *
 *   head           tail
 *    |              |
 *    v              v
 *  [dummy] -> [a] -> [b] -> null       (d is linked by whichever thread helps state[0] first)
 * </pre>
 *
 * <p>Each thread passes its own id {@code me} in {@code 0..threads-1}; two live threads must never
 * share an id, because the {@code state} slot of an id has one announcing writer at a time.
 *
 * <p>Pitfall (kept, not fixed): {@code state} keeps a reference to the last node of each thread's
 * last call, and nodes keep their values, so an idle thread's old node and the nodes linked after
 * it stay reachable until that thread calls again. The paper has the same property.
 *
 * @param <T> the element type
 */
public final class WaitFreeQueue<T> {

  /** Cells between two slots of the per-thread arrays, so no two threads share a cache line. */
  private static final int STRIDE = 16;

  /** Largest thread count: keeps {@code (threads + 2) * STRIDE} within an int array size. */
  public static final int MAX_THREADS = 1 << 20;

  /**
   * A list node. {@code next} moves from null to a successor once (by CAS). {@code deqId} moves
   * from -1 to the id of the dequeuer that owns this node as the dummy it removes, once (by CAS).
   * {@code value} and {@code enqId} are written before the node is published and never change; the
   * value is deliberately not cleared (see the class comment).
   */
  private static final class Node<T> {
    final T value;
    // The id of the enqueuing thread, so that any helper can find that thread's Op; -1 for dummy.
    final int enqId;
    final AtomicReference<Node<T>> next = new AtomicReference<>();
    final AtomicInteger deqId = new AtomicInteger(-1);

    Node(T value, int enqId) {
      this.value = value;
      this.enqId = enqId;
    }
  }

  /**
   * One thread's announced call. Immutable: a change is a CAS from one Op object to another, which
   * compares identity, so a helper can only act on exactly the Op it read. For an enqueue, {@code
   * node} is the node to link. For a dequeue, it is the dummy node being removed (null while
   * undecided, and null again at the end if the queue was empty).
   */
  private record Op<T>(long phase, boolean pending, boolean isEnqueue, Node<T> node) {}

  // Read by every call; written only by CAS (helpers) and by the owner to announce.
  private final AtomicReference<Node<T>> head;
  // Same, never behind head. Advanced by whichever thread finishes a linked enqueue or dequeue.
  private final AtomicReference<Node<T>> tail;
  // One Op per thread, at index (id + 1) * STRIDE so the array header and neighbours stay apart.
  private final AtomicReferenceArray<Op<T>> state;
  // Loop iterations of the owner's latest call; slot id is written only by the thread using id.
  private final int[] steps;
  private final int threads;
  private final Hook hook;

  /**
   * Creates an empty queue for the given number of threads with no pause points.
   *
   * @param threads how many thread ids may call, at least 1 and at most {@link #MAX_THREADS}
   * @throws IllegalArgumentException if {@code threads} is out of range
   */
  public WaitFreeQueue(int threads) {
    this(threads, Hook.NONE);
  }

  /**
   * Creates an empty queue.
   *
   * @param threads how many thread ids may call, at least 1 and at most {@link #MAX_THREADS}
   * @param hook called at {@code wfq.afterPublish} (right after a call is announced), {@code
   *     wfq.afterLink} (right after a link CAS succeeds) and {@code wfq.step} (once per helping
   *     loop iteration); use {@link Hook#NONE} in production
   * @throws NullPointerException if {@code hook} is null
   * @throws IllegalArgumentException if {@code threads} is out of range
   */
  public WaitFreeQueue(int threads, Hook hook) {
    if (threads < 1 || threads > MAX_THREADS) {
      throw new IllegalArgumentException("threads must be in 1.." + MAX_THREADS);
    }
    Objects.requireNonNull(hook, "hook");
    this.threads = threads;
    this.hook = hook;
    Node<T> dummy = new Node<>(null, -1);
    this.head = new AtomicReference<>(dummy);
    this.tail = new AtomicReference<>(dummy);
    this.state = new AtomicReferenceArray<>((threads + 2) * STRIDE);
    this.steps = new int[(threads + 2) * STRIDE];
    for (int id = 0; id < threads; id++) {
      // Phase -1 and not pending: nobody helps it, and maxPhase() starts from -1.
      state.set(slot(id), new Op<>(-1, false, true, null));
    }
  }

  private static int slot(int id) {
    return (id + 1) * STRIDE;
  }

  /**
   * Appends an item at the tail.
   *
   * <p>Progress: wait-free for a fixed set of thread ids: the call announces itself and then every
   * loop iteration is either a step toward some announced call or a retry caused by another
   * thread's step; the iteration count has a bound that depends only on {@code threads} (the tests
   * assert 4 * threads + 8, measured, not proved here; the paper argues the bound depends only on
   * {@code threads}). It holds only if the hardware's compare-and-set does not itself retry for
   * ever (on x86 it is one instruction), and allocation and garbage collection are outside the
   * count. Linearization point: the successful CAS of the last node's {@code next} to this call's
   * node, which may be executed by a helper, not by this thread.
   *
   * @param me this thread's id, {@code 0..threads-1}
   * @param item the item to add, not null
   * @throws NullPointerException if {@code item} is null
   * @throws IndexOutOfBoundsException if {@code me} is not a valid id
   */
  public void enqueue(int me, T item) {
    Objects.checkIndex(me, threads);
    Objects.requireNonNull(item, "item");
    steps[slot(me)] = 0;
    // Step 1: take a ticket one higher than any announced so far, so every call already announced
    // is older than this one and will be helped by this call before it returns.
    long phase = maxPhase() + 1;
    // Step 2: announce. The node is private until a helper links it. From the volatile write
    // below any thread that scans state can complete this call.
    state.set(slot(me), new Op<>(phase, true, true, new Node<>(item, me)));
    hook.at("wfq.afterPublish");
    // Step 3: help everything announced up to our ticket, our own call included.
    help(me, phase);
    // Step 4: our own call is done; make sure tail is not left behind it (see finishEnqueue).
    finishEnqueue();
  }

  /**
   * Removes and returns the oldest item.
   *
   * <p>Progress: wait-free for a fixed set of thread ids, with the same step bound and the same
   * qualifier as {@link #enqueue}. Linearization points: for an item, the successful CAS of the
   * removed dummy's {@code deqId} from -1 to this call's id (a helper may execute it); for an empty
   * queue, the read of {@code head.next} that returned null in the helping iteration whose CAS then
   * finished this call (that iteration began with {@code stillPending}, which read this call as
   * announced, so the read of {@code head.next} came after the announcement).
   *
   * @param me this thread's id, {@code 0..threads-1}
   * @return the oldest item, or {@code null} if the queue was empty
   * @throws IndexOutOfBoundsException if {@code me} is not a valid id
   */
  public T dequeue(int me) {
    Objects.checkIndex(me, threads);
    steps[slot(me)] = 0;
    // Step 1 and 2: take a ticket and announce a dequeue with no node chosen yet.
    long phase = maxPhase() + 1;
    state.set(slot(me), new Op<>(phase, true, false, null));
    hook.at("wfq.afterPublish");
    // Step 3: help everything announced up to our ticket, our own call included.
    help(me, phase);
    // Step 4: make sure head has moved past the node this call removed.
    finishDequeue();
    // Our Op is finished and only this thread replaces it, so this read is stable. The node in it
    // is the removed dummy; the item is in the node after it.
    Node<T> removed = state.get(slot(me)).node();
    return removed == null ? null : removed.next.get().value;
  }

  /**
   * Returns how many helping-loop iterations this thread's latest call used, own and others' calls
   * together; the number the step-bound tests assert on. Call it from the thread that owns {@code
   * me}, or after that thread has been joined.
   *
   * <p>Progress: wait-free (one array read). Linearization point: not an operation on the queue.
   *
   * @param me a thread id
   * @return the iteration count
   * @throws IndexOutOfBoundsException if {@code me} is not a valid id
   */
  public int lastSteps(int me) {
    Objects.checkIndex(me, threads);
    return steps[slot(me)];
  }

  /**
   * Reports whether the call announced by {@code me} is still pending.
   *
   * <p>Progress: wait-free (one read). Linearization point: not an operation on the queue.
   *
   * @param me a thread id
   * @return true if that thread's latest call is announced and not yet finished
   * @throws IndexOutOfBoundsException if {@code me} is not a valid id
   */
  public boolean isPending(int me) {
    Objects.checkIndex(me, threads);
    return state.get(slot(me)).pending();
  }

  /**
   * Reports whether {@code tail} lags, that is, a node is linked behind it.
   *
   * <p>Progress: wait-free (two reads). Linearization point: not an operation on the queue.
   *
   * @return true if the last node is linked but not yet the tail
   */
  public boolean isTailLagging() {
    return tail.get().next.get() != null;
  }

  /** Largest phase in the array; wait-free, {@code threads} reads. Stale reads only lower it. */
  private long maxPhase() {
    long max = -1;
    for (int id = 0; id < threads; id++) {
      max = Math.max(max, state.get(slot(id)).phase());
    }
    return max;
  }

  /** True while {@code id}'s call is announced, unfinished, and not newer than {@code phase}. */
  private boolean stillPending(int id, long phase) {
    Op<T> op = state.get(slot(id));
    return op.pending() && op.phase() <= phase;
  }

  /**
   * HELPING: scans the array once, in id order, and helps each call that is pending with a phase
   * not larger than {@code phase}. Id order, not oldest first: a newer call with a lower id may
   * link its own operation before an older pending one. A call with a larger phase need not be
   * waited for; it will help us when it scans.
   */
  private void help(int me, long phase) {
    for (int id = 0; id < threads; id++) {
      Op<T> op = state.get(slot(id));
      if (op.pending() && op.phase() <= phase) {
        if (op.isEnqueue()) {
          helpEnqueue(me, id, phase);
        } else {
          helpDequeue(me, id, phase);
        }
      }
    }
  }

  private void step(int me) {
    steps[slot(me)]++;
    hook.at("wfq.step");
  }

  /** HELPING: drives {@code id}'s enqueue to the point where it is linked and marked finished. */
  private void helpEnqueue(int me, int id, long phase) {
    while (stillPending(id, phase)) {
      step(me);
      Node<T> last = tail.get();
      Node<T> next = last.next.get();
      // Re-check: if tail moved, last and next may not belong together.
      if (last != tail.get()) {
        continue;
      }
      if (next != null) {
        // Some enqueue is linked but half finished (its Op or tail not updated). Finish it first;
        // only then can the node of {@code id} be linked.
        finishEnqueue();
        continue;
      }
      Op<T> op = state.get(slot(id));
      // Link id's node, but only if its call is still the pending enqueue we are helping.
      // LINEARIZATION POINT of that enqueue: the CAS below, whoever runs it.
      if (op.pending()
          && op.phase() <= phase
          && op.isEnqueue()
          && last.next.compareAndSet(null, op.node())) {
        hook.at("wfq.afterLink");
        finishEnqueue();
        return;
      }
      // The CAS failed or the Op changed: another thread linked first or finished this call.
    }
  }

  /**
   * HELPING: completes the enqueue whose node is linked behind {@code tail}, if there is one: marks
   * the owner's Op finished, then advances {@code tail}. Order matters: the Op is marked before
   * tail moves, because a helper that still saw the Op pending after tail had moved onto the node
   * could link that same node a second time behind itself.
   */
  private void finishEnqueue() {
    Node<T> last = tail.get();
    Node<T> next = last.next.get();
    if (next == null) {
      return;
    }
    int id = next.enqId;
    Op<T> cur = state.get(slot(id));
    // Only act if tail still is last and the owner's Op still refers to this very node; otherwise
    // another helper already did both steps.
    if (last == tail.get() && cur.node() == next) {
      state.compareAndSet(slot(id), cur, new Op<>(cur.phase(), false, true, next));
      tail.compareAndSet(last, next);
    }
  }

  /** HELPING: drives {@code id}'s dequeue to the point where it is decided and marked finished. */
  private void helpDequeue(int me, int id, long phase) {
    while (stillPending(id, phase)) {
      step(me);
      Node<T> first = head.get();
      Node<T> last = tail.get();
      Node<T> next = first.next.get();
      if (first != head.get()) {
        continue;
      }
      Op<T> cur = state.get(slot(id));
      if (first == last) {
        if (next != null) {
          // tail lags behind a linked node; head must not pass tail, so finish that enqueue.
          finishEnqueue();
          continue;
        }
        // Empty. LINEARIZATION POINT of an empty dequeue: the read of next above, if the CAS wins.
        if (last == tail.get() && stillPending(id, phase)) {
          state.compareAndSet(slot(id), cur, new Op<>(cur.phase(), false, false, null));
        }
        continue;
      }
      if (!stillPending(id, phase)) {
        break;
      }
      // Step A: point id's Op at the current dummy, so every helper agrees which node it removes.
      if (first == head.get()
          && cur.node() != first
          && !state.compareAndSet(slot(id), cur, new Op<>(cur.phase(), true, false, first))) {
        continue;
      }
      // Step B: claim the dummy for id. LINEARIZATION POINT of a dequeue that returns an item: the
      // first successful CAS, whoever runs it. A later claimant sees a non -1 value and fails.
      first.deqId.compareAndSet(-1, id);
      finishDequeue();
    }
  }

  /**
   * HELPING: completes the dequeue that has claimed {@code head}'s node, if any: marks the owner's
   * Op finished, then advances {@code head}.
   */
  private void finishDequeue() {
    Node<T> first = head.get();
    Node<T> next = first.next.get();
    int id = first.deqId.get();
    if (id == -1) {
      return;
    }
    Op<T> cur = state.get(slot(id));
    if (first == head.get() && next != null) {
      state.compareAndSet(slot(id), cur, new Op<>(cur.phase(), false, false, cur.node()));
      head.compareAndSet(first, next);
    }
  }
}
