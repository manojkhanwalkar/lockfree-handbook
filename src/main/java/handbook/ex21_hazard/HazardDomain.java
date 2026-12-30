package handbook.ex21_hazard;

import handbook.common.Hook;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Hazard pointers for nodes of type {@code N} that a structure recycles itself instead of leaving
 * them to the garbage collector.
 *
 * <p>The idea: before a thread dereferences a node it <em>publishes</em> the node in one of its
 * hazard slots, then re-reads the shared pointer it got the node from. If the pointer still names
 * the node, the node was not yet retired when the slot became visible, so any later scan sees the
 * slot. A thread that unlinks a node calls {@link #retire}; the node waits on that thread's private
 * retired list, and when the list holds {@code 2 * H} nodes ({@code H} = threads times slots per
 * thread) the thread scans all hazard slots and recycles every listed node that no slot holds.
 *
 * <pre>
 *   hazard slots (H of them)          thread 2's retired list (at most 2H long)
 *   [0] -> node A   [1] -> null       X, A, Y, Z ...   scan: A is published, keep it;
 *   [2] -> node F   [3] -> null                        X, Y, Z are unpublished, recycle them
 * </pre>
 *
 * <p>Memory bound: each thread's retired list never exceeds {@code 2H} nodes (the scan runs the
 * moment it would), and after a scan at most {@code H} nodes remain, one per published slot. So at
 * most {@code threads * 2H} nodes are ever waiting, however long any thread is frozen.
 *
 * <p>Caller contract: thread ids {@code 0..threads-1} are exclusive (one live thread per id, for
 * example from {@code handbook.common.Slots}); a node is retired once, by the thread that unlinked
 * it, and only after it is unreachable from the shared structure. See {@code docs/ex21_hazard.md}.
 * Example 22 (epochs) offers the same workload with a different trade-off.
 *
 * @param <N> the node type; nodes are compared by identity
 */
public class HazardDomain<N> {
  /**
   * Receives a node that no thread can still be using, so the owner may reuse it.
   *
   * @param <N> the node type
   */
  @FunctionalInterface
  public interface Recycler<N> {
    /**
     * Takes back a node. It must not throw: a scan that is cut short leaves the nodes it already
     * recycled on the list, and the next scan would recycle them a second time.
     *
     * @param me the id of the thread whose scan found the node unprotected
     * @param node the node, now safe to overwrite and reuse
     */
    void recycle(int me, N node);
  }

  /**
   * Distance between two hot cells: 16 references (64 bytes with compressed oops, 128 with plain
   * ones) so two threads' cells never share a cache line, and cell 0 is one stride in so it does
   * not share a line with the array header.
   */
  static final int STRIDE = 16;

  private static final int SIZE = 0;
  private static final int MAX = 1;
  private static final int RECYCLED = 2;
  private static final int SCANS = 3;

  private final int threads;
  private final int slotsPerThread;
  private final int threshold;
  private final Recycler<N> recycler;
  private final Hook hook;

  /**
   * The hazard slots. Written by the owning thread only (publish and clear), read by every scanning
   * thread. Volatile semantics, because publishing must be ordered before the re-read.
   */
  private final AtomicReferenceArray<N> hazards;

  /**
   * All retired lists in one array, one padded region per thread. Only the owner touches its own
   * region, so plain access is enough; the size is published through {@link #stats}.
   */
  private final Object[] lists;

  /** Per thread, padded: list size, high-water mark, nodes recycled, scans run. Owner writes. */
  private final AtomicLongArray stats;

  /** Per thread scratch set used by a scan; owner only. */
  private final Set<N>[] scratch;

  /**
   * Creates a domain.
   *
   * @param threads how many thread ids will use it, at least 1
   * @param slotsPerThread hazard slots each thread may hold at once, at least 1
   * @param recycler called with every node a scan finds unprotected
   * @param hook pause points: {@code hazard.beforePublish}, {@code hazard.afterProtect}, {@code
   *     hazard.beforeScan}
   */
  @SuppressWarnings("unchecked")
  public HazardDomain(int threads, int slotsPerThread, Recycler<N> recycler, Hook hook) {
    if (threads < 1 || slotsPerThread < 1) {
      throw new IllegalArgumentException("threads and slotsPerThread must be at least 1");
    }
    this.threads = threads;
    this.slotsPerThread = slotsPerThread;
    this.recycler = Objects.requireNonNull(recycler, "recycler");
    this.hook = Objects.requireNonNull(hook, "hook");
    int hazardCount = threads * slotsPerThread;
    this.threshold = 2 * hazardCount;
    this.hazards = new AtomicReferenceArray<>((hazardCount + 2) * STRIDE);
    this.lists = new Object[STRIDE + threads * (threshold + STRIDE)];
    this.stats = new AtomicLongArray((threads + 2) * STRIDE);
    this.scratch = (Set<N>[]) new Set<?>[threads];
    for (int i = 0; i < threads; i++) {
      scratch[i] = Collections.newSetFromMap(new IdentityHashMap<>(2 * hazardCount));
    }
  }

  /** Cell index of slot {@code slot} of thread {@code me}. */
  private int hazardIndex(int me, int slot) {
    if (me < 0 || me >= threads || slot < 0 || slot >= slotsPerThread) {
      throw new IllegalArgumentException("bad thread id " + me + " or slot " + slot);
    }
    return (me * slotsPerThread + slot + 1) * STRIDE;
  }

  /**
   * Rejects a thread id outside {@code 0..threads-1}.
   *
   * @param me the id to check
   * @throws IllegalArgumentException if the id is out of range
   */
  void checkThread(int me) {
    if (me < 0 || me >= threads) {
      throw new IllegalArgumentException("bad thread id " + me);
    }
  }

  private int statIndex(int me, int field) {
    checkThread(me);
    return (me + 1) * STRIDE + field;
  }

  private int listBase(int me) {
    checkThread(me);
    return STRIDE + me * (threshold + STRIDE);
  }

  /**
   * Publishes {@code node} in a hazard slot with volatile (sequentially consistent) semantics. The
   * store must become visible before the caller's next read of the source pointer; that ordering is
   * what makes the re-read in {@link #protect} meaningful.
   *
   * @param me the calling thread's id
   * @param slot the slot to write, from 0 to {@code slotsPerThread - 1}
   * @param node the node to protect
   * @throws IllegalArgumentException if {@code me} or {@code slot} is out of range
   */
  void publish(int me, int slot, N node) {
    hazards.set(hazardIndex(me, slot), node);
  }

  /**
   * Reads {@code source}, protects the node it names and returns it.
   *
   * <p>Steps: read the pointer, publish the node in the slot, then read the pointer again. If it
   * changed, the node may already have been retired before our slot was visible, so go round again.
   * If it did not change, the node was still linked after the slot was visible, so every scan that
   * could recycle it sees the slot. The node stays safe until {@link #clear} or until the slot is
   * reused.
   *
   * <p>Progress: lock-free, not wait-free. A retry happens only because the pointer changed, which
   * means another thread's operation succeeded, but a thread can lose that race forever.
   *
   * <p>Linearization point: the second read of {@code source} that returns the published node (the
   * returned node was the pointer's value at that instant), or the single read that returns null.
   *
   * @param me the calling thread's id
   * @param slot which of the thread's slots to use
   * @param source the shared pointer the node is read from
   * @return the protected node, or null if {@code source} was null (the slot is then cleared)
   */
  @SuppressWarnings("ReferenceEquality") // identity is the point: is it the same node object?
  public N protect(int me, int slot, AtomicReference<N> source) {
    while (true) {
      // Step 1: read the pointer. The node may be retired and recycled at any moment from now on.
      N seen = source.get();
      if (seen == null) {
        clear(me, slot); // nothing to protect, and do not keep an old node alive
        return null;
      }
      hook.at("hazard.beforePublish");
      // Step 2: publish. Volatile store, so it is visible before the re-read below.
      publish(me, slot, seen);
      // Step 3: re-read. LINEARIZATION POINT when it returns the same node.
      if (source.get() == seen) {
        hook.at("hazard.afterProtect");
        return seen;
      }
      // The pointer moved on, so someone else's operation succeeded. Our node may be retired and
      // already recycled; the published slot does not help. Start again with a fresh read.
    }
  }

  /**
   * Releases a hazard slot: the node it held may now be recycled by the next scan.
   *
   * <p>Progress: wait-free, one release store. No linearization point: the store changes only the
   * caller's own slot, which no operation's result depends on. A release store suffices because
   * every use of the node precedes it in program order, and a scan's volatile read of the cleared
   * slot orders those uses before the node is recycled.
   *
   * @param me the calling thread's id
   * @param slot the slot to clear
   */
  public void clear(int me, int slot) {
    hazards.setRelease(hazardIndex(me, slot), null);
  }

  /**
   * Hands over a node the caller has just unlinked. It goes on the caller's private retired list;
   * when the list reaches {@link #scanThreshold()} nodes a scan recycles the unprotected ones.
   *
   * <p>Progress: wait-free if the {@link Recycler} is (it runs inside the scan): at most one scan
   * of {@code H} slot reads and at most {@code 2H} list checks, independent of other threads.
   * Linearization point: none needed, since retiring is thread-private; the node is unreachable for
   * new readers from the caller's unlinking CAS on.
   *
   * @param me the calling thread's id
   * @param node a node that is no longer reachable from the shared structure; retired once only
   * @throws NullPointerException if {@code node} is null
   * @throws IllegalArgumentException if {@code me} is not a thread id of this domain
   * @throws IllegalStateException if the list is already full after a scan, which only happens when
   *     a node was retired twice while published; the list would write into the next thread's
   *     region
   */
  public void retire(int me, N node) {
    Objects.requireNonNull(node, "node");
    int base = listBase(me);
    int size = (int) stats.getPlain(statIndex(me, SIZE));
    if (size >= threshold) {
      throw new IllegalStateException(
          "retired list full after a scan: a node was retired twice while published");
    }
    lists[base + size] = node;
    size++;
    stats.setRelease(statIndex(me, SIZE), size);
    if (size > stats.getPlain(statIndex(me, MAX))) {
      stats.setRelease(statIndex(me, MAX), size);
    }
    if (size >= threshold) {
      scan(me);
    }
  }

  /**
   * Recycles every node on {@code me}'s retired list that no hazard slot holds.
   *
   * <p>Progress: wait-free if the {@link Recycler} is: {@code H} slot reads, then one membership
   * test per listed node. No loop waits for another thread. Linearization point: none; a scan only
   * reads slots (each volatile read is where it sees that slot) and edits private data. A node
   * published after the scan read its slot is safe to miss: its publisher re-reads the pointer and
   * sees the node unlinked.
   */
  @SuppressWarnings("unchecked")
  private void scan(int me) {
    hook.at("hazard.beforeScan");
    Set<N> published = scratch[me];
    published.clear();
    // Step 1: read every hazard slot once. A node unpublished from here on can only be one that
    // a protect has not yet validated; that protect will see the node unlinked and retry.
    for (int t = 0; t < threads; t++) {
      for (int s = 0; s < slotsPerThread; s++) {
        N held = hazards.get(hazardIndex(t, s));
        if (held != null) {
          published.add(held);
        }
      }
    }
    // Step 2: keep the published nodes, recycle the rest.
    int base = listBase(me);
    int size = (int) stats.getPlain(statIndex(me, SIZE));
    int kept = 0;
    long recycled = 0;
    for (int i = 0; i < size; i++) {
      N node = (N) lists[base + i];
      if (published.contains(node)) {
        lists[base + kept++] = node;
      } else {
        recycler.recycle(me, node);
        recycled++;
      }
    }
    for (int i = kept; i < size; i++) {
      lists[base + i] = null; // do not keep recycled nodes reachable from the list
    }
    stats.setRelease(statIndex(me, SIZE), kept);
    stats.setRelease(statIndex(me, RECYCLED), stats.getPlain(statIndex(me, RECYCLED)) + recycled);
    stats.setRelease(statIndex(me, SCANS), stats.getPlain(statIndex(me, SCANS)) + 1);
  }

  /**
   * The retired-list length at which a thread scans: {@code 2 * threads * slotsPerThread}. Also the
   * largest retired list any thread can have.
   *
   * @return the scan threshold, and the per-thread bound
   */
  public int scanThreshold() {
    return threshold;
  }

  /**
   * Returns how many nodes wait on {@code me}'s retired list. Exact when called by {@code me} or
   * after it stopped; a snapshot otherwise. Wait-free, one read.
   *
   * @param me a thread id
   * @return the current retired-list length
   */
  public int retired(int me) {
    return (int) stats.get(statIndex(me, SIZE));
  }

  /**
   * Returns the longest retired list {@code me} ever had. Wait-free, one read.
   *
   * @param me a thread id
   * @return the high-water mark, never more than {@link #scanThreshold()}
   */
  public int maxRetired(int me) {
    return (int) stats.get(statIndex(me, MAX));
  }

  /**
   * Returns how many nodes are waiting across all threads. A snapshot while threads run. Wait-free,
   * {@code threads} reads.
   *
   * @return the sum of all retired-list lengths
   */
  public long retiredTotal() {
    long sum = 0;
    for (int t = 0; t < threads; t++) {
      sum += retired(t);
    }
    return sum;
  }

  /**
   * Returns how many nodes all scans have recycled so far. A snapshot while threads run. Wait-free,
   * {@code threads} reads.
   *
   * @return the total number of recycled nodes
   */
  public long recycledTotal() {
    long sum = 0;
    for (int t = 0; t < threads; t++) {
      sum += stats.get(statIndex(t, RECYCLED));
    }
    return sum;
  }

  /**
   * Returns how many scans thread {@code me} has run. Wait-free, one read.
   *
   * @param me a thread id
   * @return the scan count
   */
  public long scans(int me) {
    return stats.get(statIndex(me, SCANS));
  }

  /**
   * Tells whether {@code node} waits on some retired list. A diagnostic for tests and the demo:
   * exact only while no thread calls {@link #retire}; otherwise a racy snapshot of plain arrays.
   * Wait-free: at most {@code threads * 2H} reads.
   *
   * @param node the node to look for
   * @return true if a retired list holds it
   */
  @SuppressWarnings("ReferenceEquality") // nodes are compared by identity, never by equals
  public boolean holds(N node) {
    for (int t = 0; t < threads; t++) {
      int base = listBase(t);
      int size = retired(t);
      for (int i = 0; i < size; i++) {
        if (lists[base + i] == node) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Returns how many threads this domain was built for.
   *
   * @return the thread count
   */
  public int threads() {
    return threads;
  }
}
