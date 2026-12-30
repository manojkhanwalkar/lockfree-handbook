package handbook.ex22_epoch;

import handbook.common.Hook;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Epoch-based reclamation for nodes of type {@code N} that a structure recycles itself instead of
 * leaving them to the garbage collector.
 *
 * <p>The idea: a global epoch counter. A thread that is about to read shared nodes {@linkplain #pin
 * pins}: it copies the global epoch into its own cell. It {@linkplain #unpin unpins} when it holds
 * no node any more. The global epoch advances only when every pinned thread has the current epoch
 * in its cell. A thread that unlinks a node {@linkplain #retire retires} it, tagged with the global
 * epoch read <em>after</em> the unlink, on its own list; the node is recycled once the global epoch
 * is at least the tag plus two.
 *
 * <pre>
 *   global epoch 5      cells: [0] 5   [1] -   [2] 4         (- = not pinned)
 *   thread 1's list:    (node A, tag 3) (node B, tag 4) (node C, tag 5)
 *   epoch 5 >= 3 + 2: recycle A.   B needs epoch 6, C needs 7.   Thread 2 pinned at 4 stops the
 *   epoch at 5, so B and C wait until thread 2 unpins.
 * </pre>
 *
 * <p>Why two: a node a reader can still reach was unlinked after the reader's pin became visible,
 * at a moment when the global epoch was some {@code g}, so its tag is at least {@code g} and it may
 * be recycled only at epoch {@code g + 2} or later. While the reader stays pinned the epoch cannot
 * get there. It can reach {@code g + 1}: because the reader's cell equals {@code g}, or because an
 * advance had already read the cell before the pin. An advance to {@code g + 2} must read the cell
 * after that, finds a value of at most {@code g}, and gives up.
 *
 * <p>Memory: <strong>not bounded by the algorithm</strong>. One thread that stays pinned stops the
 * epoch, so nothing retired after that is ever recycled and the retired lists grow. Each thread's
 * list is capped at {@code limit}; a node retired past the cap is simply dropped for the garbage
 * collector (safe in Java, a leak in C++), and counted by {@link #dropped()}.
 *
 * <p>Caller contract: thread ids {@code 0..threads-1} are exclusive (one live thread per id); a
 * thread pins before it reads a shared pointer it will dereference and unpins after its last use of
 * any node it read; a node is retired once, by the thread that unlinked it. See {@code
 * docs/ex22_epoch.md}. Example 21 (hazard pointers) offers the same workload with a different
 * trade-off.
 *
 * @param <N> the node type
 */
public class EpochDomain<N> {
  /**
   * Receives a node that no thread can still be using, so the owner may reuse it.
   *
   * @param <N> the node type
   */
  @FunctionalInterface
  public interface Recycler<N> {
    /**
     * Takes back a node. It must not throw: a collect that is cut short has already recycled nodes
     * whose place on the list it did not record.
     *
     * @param me the id of the thread whose collect found the node reclaimable
     * @param node the node, now safe to overwrite and reuse
     */
    void recycle(int me, N node);
  }

  /** The value in a thread's cell while it is not pinned. */
  static final long INACTIVE = -1;

  /**
   * Distance between two hot cells: 16 longs (128 bytes), so two threads' cells never share a cache
   * line, and cell 0 is one stride in so it does not share a line with the array header.
   */
  static final int STRIDE = 16;

  private static final int HEAD = 0;
  private static final int TAIL = 1;
  private static final int MAX = 2;
  private static final int RECYCLED = 3;
  private static final int DROPPED = 4;
  private static final int SINCE = 5;
  private static final int INITIAL_CAPACITY = 16;

  private final int threads;
  private final int batch;
  private final int limit;
  private final Recycler<N> recycler;
  private final Hook hook;

  /** The global epoch. Written by a successful advance only (one CAS), read on every pin. */
  private final AtomicLong global = new AtomicLong();

  /** Per-thread cell: {@link #INACTIVE} or the epoch pinned at. Owner writes, all read. */
  private final AtomicLongArray cells;

  /** Per thread, padded: head, tail, high-water mark, recycled, dropped, retires since collect. */
  private final AtomicLongArray stats;

  /** Per-thread retired lists (nodes and tags, ordered by tag), touched by the owner only. */
  private final Object[][] nodes;

  private final long[][] tags;

  /**
   * Creates a domain.
   *
   * @param threads how many thread ids will use it, at least 1
   * @param batch a thread tries to advance the epoch and collect after this many retires, at least
   *     1
   * @param limit the most nodes one thread's retired list may hold; further nodes go to the garbage
   *     collector. At least {@code batch}
   * @param recycler called with every node a collect finds reclaimable
   * @param hook pause points: {@code epoch.whilePinned} is fired by {@code EpochStack}; the domain
   *     fires {@code epoch.beforeAdvance}
   */
  public EpochDomain(int threads, int batch, int limit, Recycler<N> recycler, Hook hook) {
    if (threads < 1 || batch < 1 || limit < batch) {
      throw new IllegalArgumentException("need threads >= 1, batch >= 1 and limit >= batch");
    }
    this.threads = threads;
    this.batch = batch;
    this.limit = limit;
    this.recycler = Objects.requireNonNull(recycler, "recycler");
    this.hook = Objects.requireNonNull(hook, "hook");
    this.cells = new AtomicLongArray((threads + 2) * STRIDE);
    for (int t = 0; t < threads; t++) {
      cells.set(cell(t), INACTIVE);
    }
    this.stats = new AtomicLongArray((threads + 2) * STRIDE);
    this.nodes = new Object[threads][];
    this.tags = new long[threads][];
    int initial = Math.min(INITIAL_CAPACITY, limit);
    for (int t = 0; t < threads; t++) {
      nodes[t] = new Object[initial];
      tags[t] = new long[initial];
    }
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

  private int cell(int me) {
    return (me + 1) * STRIDE;
  }

  private int stat(int me, int field) {
    checkThread(me);
    return (me + 1) * STRIDE + field;
  }

  /**
   * Pins the calling thread: copies the global epoch into its cell. Until {@link #unpin}, the epoch
   * cannot advance by two, so no node this thread reaches afterwards can be recycled.
   *
   * <p>Progress: wait-free, one read of the global epoch and one volatile write, no loop. No
   * linearization point: the write changes only the caller's own cell. Only {@link #tryAdvance}
   * reads it, and the result of that call depends on it (a pinned thread blocks the advance), but
   * no stack operation's result does. The write must be volatile (a full fence on x86), not a
   * release store: later reads of shared pointers must not move before it. A test cannot show that,
   * because x86 does not reorder a store with a later load the way a weaker store would allow.
   *
   * @param me the calling thread's id
   * @throws IllegalArgumentException if {@code me} is not a thread id of this domain
   * @throws IllegalStateException if {@code me} is already pinned
   */
  public void pin(int me) {
    checkThread(me);
    int c = cell(me);
    if (cells.getPlain(c) != INACTIVE) {
      throw new IllegalStateException("thread " + me + " is already pinned");
    }
    cells.set(c, global.get());
  }

  /**
   * Unpins the calling thread: the node pointers it read must not be used any more.
   *
   * <p>Progress: wait-free, one release store. No linearization point. A release store suffices:
   * every use of a node precedes it in program order, and the advance that lets the node be
   * recycled reads the cell with a volatile read.
   *
   * @param me the calling thread's id
   * @throws IllegalArgumentException if {@code me} is not a thread id of this domain
   * @throws IllegalStateException if {@code me} is not pinned
   */
  public void unpin(int me) {
    checkThread(me);
    int c = cell(me);
    if (cells.getPlain(c) == INACTIVE) {
      throw new IllegalStateException("thread " + me + " is not pinned");
    }
    cells.setRelease(c, INACTIVE);
  }

  /**
   * The epoch a node retired by {@code me} right now is tagged with: a fresh read of the global
   * epoch. Overridden only by the broken domain.
   *
   * @param me the retiring thread's id; not used here
   * @return the current global epoch
   */
  long tagFor(int me) {
    return global.get();
  }

  /**
   * Hands over a node the caller has just unlinked. It goes on the caller's private list with the
   * tag {@code epoch() read now}; every {@code batch} retires the caller tries to advance the epoch
   * and collects.
   *
   * <p>Progress: wait-free, a bounded number of steps: an append (which may first compact the list
   * or double its array, copying at most {@code limit} entries), and every {@code batch}th call one
   * {@link #tryAdvance} and one {@link #collect}, each bounded by {@code threads} and {@code limit}
   * steps, independent of other threads, provided the {@link Recycler} is wait-free. Linearization
   * point: none; retiring is thread-private.
   *
   * <p>The tag must be read <em>after</em> the unlink. A tag read before it could be older than the
   * epoch of a reader that still reaches the node; a tag copied from the thread's pinned epoch (see
   * {@code BrokenEpochDomain}) can lag the global epoch by one for the same reason.
   *
   * @param me the calling thread's id
   * @param node a node that is no longer reachable from the shared structure; retired once only
   * @throws NullPointerException if {@code node} is null
   * @throws IllegalArgumentException if {@code me} is not a thread id of this domain
   */
  public void retire(int me, N node) {
    Objects.requireNonNull(node, "node");
    int head = (int) stats.getPlain(stat(me, HEAD));
    int tail = (int) stats.getPlain(stat(me, TAIL));
    long tag = tagFor(me);
    if (tail == nodes[me].length) {
      if (head > 0) {
        System.arraycopy(nodes[me], head, nodes[me], 0, tail - head);
        System.arraycopy(tags[me], head, tags[me], 0, tail - head);
        Arrays.fill(nodes[me], tail - head, tail, null);
        tail -= head;
        head = 0;
        stats.setRelease(stat(me, HEAD), 0);
      } else if (tail < limit) {
        int grown = (int) Math.min(limit, 2L * tail);
        nodes[me] = Arrays.copyOf(nodes[me], grown);
        tags[me] = Arrays.copyOf(tags[me], grown);
      } else {
        // List full: a reader is stalled. Drop the node for the garbage collector.
        stats.setRelease(stat(me, DROPPED), stats.getPlain(stat(me, DROPPED)) + 1);
        afterRetire(me);
        return;
      }
    }
    nodes[me][tail] = node;
    tags[me][tail] = tag;
    tail++;
    stats.setRelease(stat(me, TAIL), tail);
    if (tail - head > stats.getPlain(stat(me, MAX))) {
      stats.setRelease(stat(me, MAX), tail - head);
    }
    afterRetire(me);
  }

  private void afterRetire(int me) {
    long since = stats.getPlain(stat(me, SINCE)) + 1;
    if (since >= batch) {
      stats.setRelease(stat(me, SINCE), 0);
      tryAdvance(me);
      collect(me);
    } else {
      stats.setRelease(stat(me, SINCE), since);
    }
  }

  /**
   * Advances the global epoch by one if every pinned thread has the current epoch in its cell, and
   * returns the epoch afterwards. Does nothing, and returns the current epoch, when some thread is
   * pinned at an older one: that is how one stalled thread stops reclamation.
   *
   * <p>Progress: wait-free, {@code threads} reads and at most one CAS; a failed CAS means another
   * thread advanced the epoch, which is what this call wanted. It does not wait for the laggard.
   * Linearization point: the successful CAS (the advance), or the read of the laggard's cell that
   * refused it.
   *
   * @param me the calling thread's id
   * @return the global epoch after the call
   * @throws IllegalArgumentException if {@code me} is not a thread id of this domain
   */
  public long tryAdvance(int me) {
    checkThread(me);
    long current = global.get();
    for (int t = 0; t < threads; t++) {
      long pinned = cells.get(cell(t));
      if (pinned != INACTIVE && pinned != current) {
        return current; // t is pinned in an older epoch: it may still use nodes retired in it
      }
    }
    hook.at("epoch.beforeAdvance");
    // LINEARIZATION POINT when it succeeds. Failure: someone else advanced from the same epoch.
    return global.compareAndSet(current, current + 1) ? current + 1 : global.get();
  }

  /**
   * Recycles every node on {@code me}'s list whose tag is at least two epochs behind the global
   * epoch. Tags on a list never decrease, so it stops at the first node that is not yet old enough.
   *
   * <p>Progress: wait-free if the {@link Recycler} is: one read of the global epoch and at most one
   * step per listed node, at most {@code limit}. Linearization point: none; it edits private data
   * after one read of the epoch, and a stale (smaller) epoch only makes it recycle less.
   *
   * @param me the calling thread's id
   * @throws IllegalArgumentException if {@code me} is not a thread id of this domain
   */
  @SuppressWarnings("unchecked")
  public void collect(int me) {
    int head = (int) stats.getPlain(stat(me, HEAD));
    int tail = (int) stats.getPlain(stat(me, TAIL));
    long now = global.get();
    long recycled = 0;
    while (head < tail && tags[me][head] + 2 <= now) {
      N node = (N) nodes[me][head];
      nodes[me][head] = null; // do not keep recycled nodes reachable from the list
      head++;
      recycler.recycle(me, node);
      recycled++;
    }
    if (head == tail) {
      head = 0;
      tail = 0;
      stats.setRelease(stat(me, TAIL), 0);
    }
    stats.setRelease(stat(me, HEAD), head);
    stats.setRelease(stat(me, RECYCLED), stats.getPlain(stat(me, RECYCLED)) + recycled);
  }

  /**
   * Returns the global epoch. Wait-free, one read.
   *
   * @return the current epoch
   */
  public long epoch() {
    return global.get();
  }

  /**
   * Returns the epoch {@code me} is pinned at, or {@code -1} if it is not pinned. Wait-free, one
   * read.
   *
   * @param me a thread id
   * @return the pinned epoch or -1
   * @throws IllegalArgumentException if {@code me} is not a thread id of this domain
   */
  public long pinnedEpoch(int me) {
    checkThread(me);
    return cells.get(cell(me));
  }

  /**
   * Returns how many nodes wait on {@code me}'s list. Exact when called by {@code me} or after it
   * stopped; a snapshot otherwise. Wait-free.
   *
   * @param me a thread id
   * @return the current list length
   * @throws IllegalArgumentException if {@code me} is not a thread id of this domain
   */
  public int retired(int me) {
    long size = stats.get(stat(me, TAIL)) - stats.get(stat(me, HEAD));
    return (int) Math.max(0, size); // a snapshot can see the tail reset before the head
  }

  /**
   * Returns the longest list {@code me} ever had, never more than {@link #limit()}. Wait-free.
   *
   * @param me a thread id
   * @return the high-water mark
   * @throws IllegalArgumentException if {@code me} is not a thread id of this domain
   */
  public int maxRetired(int me) {
    return (int) stats.get(stat(me, MAX));
  }

  /**
   * Returns how many nodes wait across all lists. A snapshot while threads run. Wait-free.
   *
   * @return the sum of all list lengths
   */
  public long retiredTotal() {
    long sum = 0;
    for (int t = 0; t < threads; t++) {
      sum += retired(t);
    }
    return sum;
  }

  /**
   * Returns how many nodes all collects have recycled so far. A snapshot while threads run.
   * Wait-free: one read per thread.
   *
   * @return the total number of recycled nodes
   */
  public long recycledTotal() {
    long sum = 0;
    for (int t = 0; t < threads; t++) {
      sum += stats.get(stat(t, RECYCLED));
    }
    return sum;
  }

  /**
   * Returns how many nodes were dropped to the garbage collector because a list was full.
   * Wait-free: one read per thread.
   *
   * @return the total number of dropped nodes
   */
  public long dropped() {
    long sum = 0;
    for (int t = 0; t < threads; t++) {
      sum += stats.get(stat(t, DROPPED));
    }
    return sum;
  }

  /**
   * Returns the list cap per thread. Wait-free: one read of a final field.
   *
   * @return the cap
   */
  public int limit() {
    return limit;
  }

  /**
   * Returns how many retires a thread makes between attempts to advance and collect. Wait-free: one
   * read of a final field.
   *
   * @return the batch size
   */
  public int batch() {
    return batch;
  }

  /**
   * Returns how many threads this domain was built for. Wait-free: one read of a final field.
   *
   * @return the thread count
   */
  public int threads() {
    return threads;
  }

  /**
   * Tells whether {@code node} waits on some list. A diagnostic for tests and the demo: exact only
   * while no thread calls {@link #retire}; otherwise a racy snapshot of plain arrays. Wait-free: a
   * scan bounded by the thread count and the list cap.
   *
   * @param node the node to look for
   * @return true if a list holds it
   */
  @SuppressWarnings("ReferenceEquality") // nodes are compared by identity, never by equals
  public boolean holds(N node) {
    for (int t = 0; t < threads; t++) {
      int head = (int) stats.get(stat(t, HEAD));
      int tail = (int) stats.get(stat(t, TAIL));
      Object[] list = nodes[t];
      for (int i = head; i < tail && i < list.length; i++) {
        if (list[i] == node) {
          return true;
        }
      }
    }
    return false;
  }
}
