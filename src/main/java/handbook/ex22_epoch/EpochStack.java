package handbook.ex22_epoch;

import handbook.common.Hook;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A Treiber stack of {@code long} values that recycles its own nodes, with epochs ({@link
 * EpochDomain}) keeping a node alive while any thread that could have read it is still pinned.
 *
 * <pre>
 *   top -> [node 3] -> [node 2] -> [node 1] -> null       popped nodes: retire (tag = epoch) ->
 *   thread 0 free list: [recycled node, value = POISON]   two epochs later: POISON -> free list
 * </pre>
 *
 * <p>The same call shape as example 21's stack, so the two workloads compare. Each thread has a
 * bounded private free list; a push takes a node from it, and only when it is empty allocates. A
 * recycled node first gets its value overwritten with {@link #POISON}, so a reader that uses a node
 * after it was recycled sees the marker. No pop or peek may ever return {@link #POISON}. See {@code
 * docs/ex22_epoch.md}.
 *
 * <p>Callers pass a thread id {@code 0..threads-1}, one live thread per id.
 */
public final class EpochStack {
  /** Written over a node's value when it is recycled. Pushing it is rejected. */
  public static final long POISON = Long.MIN_VALUE;

  /** Builds the reclamation domain; package-private so the tests can plug in a broken one. */
  @FunctionalInterface
  interface DomainFactory {
    /**
     * Builds the domain for one stack.
     *
     * @param threads how many thread ids will use it
     * @param batch retires between attempts to advance the epoch
     * @param limit the cap on each thread's retired list
     * @param recycler takes back nodes that are safe to reuse
     * @param hook the pause points
     * @return a new domain
     */
    EpochDomain<Node> create(
        int threads, int batch, int limit, EpochDomain.Recycler<Node> recycler, Hook hook);
  }

  /**
   * A stack node. The fields are plain: a node is written only before it is published by a
   * successful CAS on {@code top} (or by the recycler, after no pinned thread can reach it), and
   * read only by a pinned thread, so the CAS and the epoch rule supply the ordering.
   */
  static final class Node {
    /** The pushed value, or {@link EpochStack#POISON} once the node has been recycled. */
    long value;

    /** The node below this one; null at the bottom of the stack and after recycling. */
    Node next;
  }

  private static final int STRIDE = EpochDomain.STRIDE;
  private static final int DEFAULT_BATCH = 8;
  private static final int DEFAULT_LIMIT = 1 << 16;

  private final AtomicReference<Node> top = new AtomicReference<>();
  private final EpochDomain<Node> domain;
  private final Hook hook;
  private final int freeCapacity;

  /** Per-thread free lists in one array, one padded region each; only the owner touches it. */
  private final Node[] free;

  /** Per-thread free-list sizes, one cell per padded stride; only the owner touches it. */
  private final int[] freeSize;

  private final AtomicInteger allocated = new AtomicInteger();

  /**
   * Creates a stack for {@code threads} threads.
   *
   * @param threads the number of thread ids, at least 1
   */
  public EpochStack(int threads) {
    this(threads, Hook.NONE);
  }

  /**
   * Creates a stack with pause points ({@code epoch.whilePinned}, {@code stack.beforePushCas},
   * {@code stack.beforePopCas}, plus the domain's).
   *
   * @param threads the number of thread ids, at least 1
   * @param hook the pause points
   */
  public EpochStack(int threads, Hook hook) {
    this(threads, DEFAULT_BATCH, DEFAULT_LIMIT, hook, EpochDomain::new);
  }

  /**
   * Creates a stack with its own batch size and list cap.
   *
   * @param threads the number of thread ids, at least 1
   * @param batch retires between attempts to advance the epoch, at least 1
   * @param limit the cap on each thread's retired list, at least {@code batch}
   * @param hook the pause points
   */
  public EpochStack(int threads, int batch, int limit, Hook hook) {
    this(threads, batch, limit, hook, EpochDomain::new);
  }

  /**
   * Creates a stack whose domain comes from {@code factory}.
   *
   * @param threads the number of thread ids, at least 1
   * @param batch retires between attempts to advance the epoch, at least 1
   * @param limit the cap on each thread's retired list, at least {@code batch}
   * @param hook the pause points
   * @param factory builds the domain
   */
  EpochStack(int threads, int batch, int limit, Hook hook, DomainFactory factory) {
    this.hook = hook;
    this.domain = factory.create(threads, batch, limit, this::recycle, hook);
    // A collect frees at most a few batches at once; extra nodes go to the garbage collector.
    this.freeCapacity = 4 * batch;
    this.free = new Node[STRIDE + threads * (freeCapacity + STRIDE)];
    this.freeSize = new int[(threads + 2) * STRIDE];
  }

  private int freeBase(int me) {
    return STRIDE + me * (freeCapacity + STRIDE);
  }

  /** Called by a collect on thread {@code me}: poison the node and keep it for that thread. */
  private void recycle(int me, Node node) {
    node.value = POISON;
    node.next = null;
    int size = freeSize[(me + 1) * STRIDE];
    if (size < freeCapacity) {
      free[freeBase(me) + size] = node;
      freeSize[(me + 1) * STRIDE] = size + 1;
    }
    // else: the list is full, let the garbage collector have it
  }

  private Node takeFree(int me) {
    int size = freeSize[(me + 1) * STRIDE];
    if (size == 0) {
      return null;
    }
    int at = freeBase(me) + size - 1;
    Node node = free[at];
    free[at] = null;
    freeSize[(me + 1) * STRIDE] = size - 1;
    return node;
  }

  /**
   * Pushes a value, reusing a recycled node of this thread when there is one.
   *
   * <p>Progress: lock-free: a failed CAS means another push or pop succeeded. Linearization point:
   * the successful CAS on {@code top}. It does not pin: it never reads through a node it did not
   * allocate itself.
   *
   * @param me the calling thread's id
   * @param value the value; must not be {@link #POISON}
   * @throws IllegalArgumentException if {@code value} is {@link #POISON} or {@code me} is not a
   *     thread id of this stack
   */
  public void push(int me, long value) {
    domain.checkThread(me);
    if (value == POISON) {
      throw new IllegalArgumentException("POISON is reserved");
    }
    Node node = takeFree(me);
    if (node == null) {
      node = new Node();
      allocated.incrementAndGet();
    }
    node.value = value;
    while (true) {
      // Read the top and aim our node at it. We never read through the old top, so no pin is
      // needed; if it was recycled and is back on top, our node still points at the top.
      Node seen = top.get();
      node.next = seen;
      hook.at("stack.beforePushCas");
      // LINEARIZATION POINT when it succeeds: the node (and its value) is now on the stack.
      if (top.compareAndSet(seen, node)) {
        return;
      }
      // Another push or pop changed the top; our node.next is stale. Read again and retry.
    }
  }

  /**
   * Removes and returns the top value.
   *
   * <p>Progress: lock-free: a retry means the CAS lost to a thread that succeeded; {@code pin} and
   * {@code unpin} are wait-free. Linearization point: the successful CAS on {@code top}, or, when
   * empty, the read of the null top. While pinned the node cannot be recycled, so its fields are
   * what they were when it was the top.
   *
   * @param me the calling thread's id
   * @return the removed value, or null if the stack was empty
   * @throws IllegalArgumentException if {@code me} is not a thread id of this stack
   */
  public Long pop(int me) {
    domain.pin(me);
    try {
      while (true) {
        Node node = top.get();
        if (node == null) {
          return null; // LINEARIZATION POINT for an empty stack: this read of null
        }
        hook.at("epoch.whilePinned");
        // Safe to read: we pinned before reading top, so nobody recycles the node.
        Node below = node.next;
        long value = node.value;
        hook.at("stack.beforePopCas");
        // LINEARIZATION POINT when it succeeds: the node is unlinked.
        if (top.compareAndSet(node, below)) {
          domain.retire(me, node); // tagged with a fresh read of the epoch, after the unlink
          return value;
        }
        // Lost the race: another thread changed the top. We stay pinned and read it again.
      }
    } finally {
      domain.unpin(me);
    }
  }

  /**
   * Returns the top value without removing it. It reads through a node and has no CAS to catch a
   * stale node, so only the pin stands between it and a recycled node.
   *
   * <p>Progress: wait-free: one read, one read of the value, no loop. Linearization point: the read
   * of {@code top} (the value returned is the one the node held as the top, because it cannot be
   * recycled while we are pinned; the value of a live node never changes).
   *
   * @param me the calling thread's id
   * @return the top value, or null if the stack was empty
   * @throws IllegalArgumentException if {@code me} is not a thread id of this stack
   */
  public Long peek(int me) {
    domain.pin(me);
    try {
      Node node = top.get(); // LINEARIZATION POINT
      if (node == null) {
        return null;
      }
      hook.at("epoch.whilePinned");
      return node.value;
    } finally {
      domain.unpin(me);
    }
  }

  /**
   * Returns how many nodes were ever allocated. Reuse keeps this near the peak stack size when
   * every thread both pushes and pops. A recycled node goes to the thread that popped it, so a
   * thread that only pushes finds its free list empty and allocates every time. Wait-free: one
   * read.
   *
   * @return the number of allocations so far
   */
  public int nodesAllocated() {
    return allocated.get();
  }

  /**
   * Returns the reclamation domain, for its counters. Wait-free: one read of a final field.
   *
   * @return the domain
   */
  public EpochDomain<?> domain() {
    return domain;
  }

  /**
   * Tells whether a node waits on a retired list; see {@link EpochDomain#holds}.
   *
   * @param node a node from {@link #topNode()}
   * @return true if some retired list holds it
   */
  boolean waiting(Node node) {
    return domain.holds(node);
  }

  /**
   * Returns the current top node, for tests and the demo that want to watch one node.
   *
   * @return the top node, or null
   */
  Node topNode() {
    return top.get();
  }
}
