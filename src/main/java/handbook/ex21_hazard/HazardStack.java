package handbook.ex21_hazard;

import handbook.common.Hook;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A Treiber stack of {@code long} values that recycles its own nodes, with hazard pointers ({@link
 * HazardDomain}) keeping a node alive while any thread may still read it.
 *
 * <pre>
 *   top -> [node 3] -> [node 2] -> [node 1] -> null       popped nodes: retire -> scan ->
 *   thread 0 free list: [recycled node, value = POISON]   overwrite with POISON -> free list
 * </pre>
 *
 * <p>Each thread has a bounded private free list; a push takes a node from it, and only when it is
 * empty allocates. A recycled node first gets its value overwritten with {@link #POISON}, so a
 * reader that uses a node after it was recycled sees the marker instead of a plausible value. No
 * pop or peek may ever return {@link #POISON}. See {@code docs/ex21_hazard.md}.
 *
 * <p>Callers pass a thread id {@code 0..threads-1}, one live thread per id.
 */
public final class HazardStack {
  /** Written over a node's value when it is recycled. Pushing it is rejected. */
  public static final long POISON = Long.MIN_VALUE;

  /** Builds the reclamation domain; package-private so the tests can plug in a broken one. */
  @FunctionalInterface
  interface DomainFactory {
    /**
     * Builds the domain for one stack.
     *
     * @param threads how many thread ids will use it
     * @param slotsPerThread hazard slots per thread
     * @param recycler takes back nodes that are safe to reuse
     * @param hook the pause points
     * @return a new domain
     */
    HazardDomain<Node> create(
        int threads, int slotsPerThread, HazardDomain.Recycler<Node> recycler, Hook hook);
  }

  /**
   * A stack node. The fields are plain: a node is written only before it is published by a
   * successful CAS on {@code top} (or by the recycler, after no hazard slot holds it), and read
   * only by a thread that protected it, so the CAS and the hazard slot supply the ordering.
   */
  static final class Node {
    /** The pushed value, or {@link HazardStack#POISON} once the node has been recycled. */
    long value;

    /** The node below this one; null at the bottom of the stack and after recycling. */
    Node next;
  }

  private static final int STRIDE = HazardDomain.STRIDE;

  private final AtomicReference<Node> top = new AtomicReference<>();
  private final HazardDomain<Node> domain;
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
  public HazardStack(int threads) {
    this(threads, Hook.NONE);
  }

  /**
   * Creates a stack with pause points ({@code stack.beforePushCas}, {@code stack.beforePopCas},
   * {@code stack.beforeRead}, plus the domain's).
   *
   * @param threads the number of thread ids, at least 1
   * @param hook the pause points
   */
  public HazardStack(int threads, Hook hook) {
    this(threads, hook, HazardDomain::new);
  }

  /**
   * Creates a stack whose domain comes from {@code factory}; one hazard slot per thread.
   *
   * @param threads the number of thread ids, at least 1
   * @param hook the pause points
   * @param factory builds the domain
   */
  HazardStack(int threads, Hook hook, DomainFactory factory) {
    this.hook = hook;
    this.domain = factory.create(threads, 1, this::recycle, hook);
    // A free list never needs more than a few retired lists' worth; extra nodes go to the GC.
    this.freeCapacity = 2 * domain.scanThreshold();
    this.free = new Node[STRIDE + threads * (freeCapacity + STRIDE)];
    this.freeSize = new int[(threads + 2) * STRIDE];
  }

  private int freeBase(int me) {
    return STRIDE + me * (freeCapacity + STRIDE);
  }

  /** Called by a scan on thread {@code me}: poison the node and keep it for that thread. */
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
   * the successful CAS on {@code top}. A node from the free list may be the same object as one a
   * stalled popper read earlier; that cannot corrupt the stack because a node is only recycled
   * after no hazard slot held it.
   *
   * @param me the calling thread's id
   * @param value the value; must not be {@link #POISON}
   * @throws IllegalArgumentException if {@code value} is {@link #POISON}
   */
  public void push(int me, long value) {
    if (value == POISON) {
      throw new IllegalArgumentException("POISON is reserved");
    }
    domain.checkThread(me);
    Node node = takeFree(me);
    if (node == null) {
      node = new Node();
      allocated.incrementAndGet();
    }
    node.value = value;
    while (true) {
      // Read the top and aim our node at it. No hazard slot is needed: we never read through the
      // old top, and if it was recycled and is back on top, our node still points at the top.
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
   * <p>Progress: lock-free: a retry means {@code protect} or the CAS lost to a thread that
   * succeeded. Linearization point: the successful CAS on {@code top}, or, when empty, the read of
   * the null top inside {@link HazardDomain#protect}. The unlinked node goes to {@link
   * HazardDomain#retire}; it is recycled only when no hazard slot holds it.
   *
   * @param me the calling thread's id
   * @return the removed value, or null if the stack was empty
   */
  public Long pop(int me) {
    while (true) {
      // Protect the top node: while the slot holds it, no scan recycles it.
      Node node = domain.protect(me, 0, top);
      if (node == null) {
        return null;
      }
      hook.at("stack.beforeRead");
      // Safe to read: the node is protected, so nobody rewrites its fields.
      Node below = node.next;
      long value = node.value;
      hook.at("stack.beforePopCas");
      // LINEARIZATION POINT when it succeeds: the node is unlinked.
      if (top.compareAndSet(node, below)) {
        domain.clear(me, 0); // we are done with the node's fields
        domain.retire(me, node); // recycled once no one holds it
        return value;
      }
      // Lost the race: another thread changed the top. protect overwrites the slot on retry.
    }
  }

  /**
   * Returns the top value without removing it. This is the operation hazard pointers exist for: it
   * reads through a node and has no CAS to catch a stale node, so only the hazard slot stands
   * between it and a recycled node.
   *
   * <p>Progress: lock-free, as {@link HazardDomain#protect}. Linearization point: the validating
   * re-read inside {@code protect}, which saw the node as the top.
   *
   * @param me the calling thread's id
   * @return the top value, or null if the stack was empty
   */
  public Long peek(int me) {
    Node node = domain.protect(me, 0, top);
    if (node == null) {
      return null;
    }
    hook.at("stack.beforeRead");
    long value = node.value; // protected, so this is the value the node had as the top
    domain.clear(me, 0);
    return value;
  }

  /**
   * Returns how many nodes were ever allocated. Reuse keeps this near the peak stack size when
   * every thread both pushes and pops. A recycled node goes to the thread that popped it, so a
   * thread that only pushes finds its free list empty and allocates every time.
   *
   * @return the number of allocations so far
   */
  public int nodesAllocated() {
    return allocated.get();
  }

  /**
   * Returns the reclamation domain, for its counters.
   *
   * @return the domain
   */
  public HazardDomain<?> domain() {
    return domain;
  }

  /**
   * Tells whether a node waits on a retired list; see {@link HazardDomain#holds}.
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
