package handbook.common.structures;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * A work-stealing deque (Chase and Lev, as presented in AMP chapter 16). Taught by example 19 and
 * reused by example 20; guide: {@code docs/ex19_deque.md}.
 *
 * <p>One thread, the <em>owner</em>, works at the bottom end: {@link #push} and {@link #pop} (a
 * stack, last in first out). Every other thread is a <em>thief</em> and calls {@link #steal} at the
 * top end (first in first out). The two ends only meet when one item is left, and then a single CAS
 * on {@code top} decides who gets it.
 *
 * <pre>
 *   top (CAS, only grows)                      bottom (owner writes, volatile)
 *    |                                          |
 *    v                                          v
 *   [ 3 ][ 4 ][ 5 ][ 6 ][ 7 ][ . ][ . ]   index = value mod capacity (a circular array)
 *    ^ thieves take here          owner pushes and pops here ^
 * </pre>
 *
 * <p><b>API for example 20.</b> Only the owner thread may call {@code push} and {@code pop}; this
 * class does not check that. Any thread, the owner included, may call {@code steal}.
 *
 * <ul>
 *   <li>{@link #push}: adds at the bottom. Never returns a value. Null is rejected with {@link
 *       NullPointerException}. Throws {@link IllegalStateException} when the deque already holds
 *       {@code maxCapacity} items; nothing is changed then.
 *   <li>{@link #pop}: removes and returns the newest item (bottom). Returns {@code null} when the
 *       deque is empty, and also when the last item was taken by a thief at the same moment. The
 *       owner treats both as "nothing to do here, go and steal".
 *   <li>{@link #steal}: returns {@link Steal.Stolen} holding the oldest item, {@link Steal.Empty}
 *       when it saw no item, or {@link Steal.Aborted} when another thread took the item it was
 *       aiming at first. Aborted means "try again or try another victim"; the deque may still hold
 *       items. {@code Empty} is exact except while the owner is in the middle of a {@code pop} of
 *       the last item, when it can be reported although that item is about to be returned by {@code
 *       pop}.
 * </ul>
 *
 * <p>Items are never null. A popped or stolen item stays referenced by its array slot until the
 * slot is overwritten or the buffer is replaced, so a very large item can be retained for a while;
 * the deque never holds more than {@code maxCapacity} slots.
 *
 * <p>Pause points for stall tests: {@code deque.push.afterGrow}, {@code deque.pop.afterBottom},
 * {@code deque.pop.beforeCas}, {@code deque.steal.afterTop}, {@code deque.steal.afterBuffer} and
 * {@code deque.steal.beforeCas}.
 *
 * @param <T> item type; items must not be null
 */
public final class WorkStealingDeque<T> {

  /**
   * Outcome of {@link #steal}: an item, nothing seen, or a lost race.
   *
   * @param <T> the item type
   */
  public sealed interface Steal<T> {
    /**
     * A thief took {@code item}.
     *
     * @param <T> the item type
     * @param item the stolen item, never null
     */
    record Stolen<T>(T item) implements Steal<T> {
      /** Rejects a null item. */
      public Stolen {
        Objects.requireNonNull(item, "item");
      }
    }

    /**
     * The thief saw no item; see {@link WorkStealingDeque#steal()} for when that is exact.
     *
     * @param <T> the item type
     */
    record Empty<T>() implements Steal<T> {}

    /**
     * Another thread took the item the thief was aiming at; the deque may still hold items.
     *
     * @param <T> the item type
     */
    record Aborted<T>() implements Steal<T> {}
  }

  // Shared, immutable outcomes, so an empty or aborted steal allocates nothing.
  private static final Steal<Object> EMPTY = new Steal.Empty<>();
  private static final Steal<Object> ABORTED = new Steal.Aborted<>();

  /** The smallest capacity, so the mask arithmetic always has a bit to work with. */
  private static final int MIN_CAPACITY = 2;

  /** Default {@code maxCapacity}: 16 million slots, enough for any teaching workload. */
  public static final int DEFAULT_MAX_CAPACITY = 1 << 24;

  /**
   * A circular array. The slots are atomic so a thief's read of a slot the owner wrote is ordered
   * by the memory model. A buffer is never shrunk and never written after a bigger one replaced it,
   * which is what lets a slow thief keep reading an old buffer safely.
   */
  private static final class Buffer<T> {
    private final AtomicReferenceArray<T> slots;
    private final int mask;

    Buffer(int capacity) {
      this.slots = new AtomicReferenceArray<>(capacity);
      this.mask = capacity - 1;
    }

    int capacity() {
      return slots.length();
    }

    // The index is taken modulo the capacity; capacity is a power of two, so a mask does it.
    T get(long index) {
      return slots.get((int) (index & mask));
    }

    void put(long index, T item) {
      slots.set((int) (index & mask), item);
    }

    /** Returns a buffer of twice the size holding the live items {@code top..bottom-1}. */
    Buffer<T> grown(long top, long bottom) {
      Buffer<T> bigger = new Buffer<>(capacity() * 2);
      for (long i = top; i < bottom; i++) {
        bigger.put(i, get(i));
      }
      return bigger;
    }
  }

  // top: the index of the oldest item. Written only by CAS (thieves and the owner's last-item
  // case), only ever increased, so a CAS on it can never suffer ABA.
  private final AtomicLong top = new AtomicLong();

  // bottom: one past the newest item. Written only by the owner; volatile because thieves read it.
  // It must be a volatile (sequentially consistent) write: pop writes it and then reads top, and
  // that store-then-load order must not be reordered (see pop).
  private volatile long bottom;

  // The current buffer. Written only by the owner when it grows; volatile so thieves see the new
  // array, and published before the item that needed the space.
  private volatile Buffer<T> buffer;

  private final int maxCapacity;
  private final Hook hook;

  /** Creates an empty deque with 32 slots, growing up to {@link #DEFAULT_MAX_CAPACITY}. */
  public WorkStealingDeque() {
    this(32);
  }

  /**
   * Creates an empty deque.
   *
   * @param initialCapacity starting number of slots; a power of two, at least 2
   */
  public WorkStealingDeque(int initialCapacity) {
    this(initialCapacity, DEFAULT_MAX_CAPACITY, Hook.NONE);
  }

  /**
   * Creates an empty deque.
   *
   * @param initialCapacity starting number of slots; a power of two, at least 2
   * @param maxCapacity the most slots it will ever grow to; a power of two, at least {@code
   *     initialCapacity}, at most 2^30. A push that would need more throws.
   * @param hook pause points for stall tests; {@link Hook#NONE} in production
   */
  public WorkStealingDeque(int initialCapacity, int maxCapacity, Hook hook) {
    if (!isPowerOfTwo(initialCapacity) || initialCapacity < MIN_CAPACITY) {
      throw new IllegalArgumentException("initialCapacity must be a power of two >= 2");
    }
    // An int power of two is at most 2^30, so no separate upper bound is needed.
    if (!isPowerOfTwo(maxCapacity) || maxCapacity < initialCapacity) {
      throw new IllegalArgumentException(
          "maxCapacity must be a power of two, at least initialCapacity");
    }
    this.buffer = new Buffer<>(initialCapacity);
    this.maxCapacity = maxCapacity;
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  private static boolean isPowerOfTwo(int n) {
    return n > 0 && (n & (n - 1)) == 0;
  }

  /**
   * Adds {@code item} at the bottom. Owner only.
   *
   * <p>Progress: wait-free. There is no retry loop and no waiting for another thread; the only
   * repeated work is copying the live items when the buffer grows, which takes at most {@code
   * maxCapacity} steps and does not depend on what other threads do. Linearization point: the
   * volatile write {@code bottom = b + 1}; from then on a thief that reads {@code bottom} can see
   * the item. If the buffer must grow, the new buffer is published before that write.
   *
   * @param item the item; not null
   * @throws NullPointerException if {@code item} is null
   * @throws IllegalStateException if the deque holds {@code maxCapacity} items
   */
  public void push(T item) {
    Objects.requireNonNull(item, "item");
    // Only the owner writes bottom, so this read cannot be stale.
    long b = bottom;
    // Thieves only ever increase top, so a stale t makes the deque look fuller than it is. That
    // can only cause an early grow, never an overwrite of a live slot.
    long t = top.get();
    Buffer<T> buf = buffer;
    if (b - t >= buf.capacity()) {
      // The buffer holds capacity items: writing slot b would overwrite the slot of index t.
      if (buf.capacity() >= maxCapacity) {
        throw new IllegalStateException("deque is full (" + maxCapacity + " items)");
      }
      // Copy into a bigger buffer and leave the old one untouched: a thief may still be reading
      // it, and the items it can reach there are the same as in the new buffer.
      buf = buf.grown(t, b);
      buffer = buf;
      hook.at("deque.push.afterGrow");
    }
    // Write the item before publishing bottom, so a thief that sees the new bottom sees the item.
    buf.put(b, item);
    // LINEARIZATION POINT: the item is now reachable by thieves.
    bottom = b + 1;
  }

  /**
   * Removes and returns the newest item (bottom end), or null. Owner only.
   *
   * <p>Returns null when the deque is empty, and when the last item was taken by a thief first.
   *
   * <p>Progress: wait-free. There is no loop and at most one CAS whose failure is not retried.
   * Linearization point, by case: with more than one item left, the volatile write {@code bottom =
   * b}, because a thief reads {@code top} before {@code bottom} and so can no longer reach index
   * {@code b}; for the last item, the successful CAS on {@code top}; when the CAS fails, the
   * thief's successful CAS that took the item (a moment inside this call, just before it returns
   * null); when the deque is empty, the read of {@code top} that showed it.
   *
   * @return the newest item, or null if there is none to take
   */
  public T pop() {
    // Reserve index b by moving bottom below it, then look at top. The owner is the only writer
    // of buffer, so reading it later is safe.
    long b = bottom - 1;
    // This volatile write must be visible to thieves before the read of top below. If it could
    // be delayed (a release-only write), a thief could read the old bottom while we read the old
    // top, and both would take the last item.
    bottom = b;
    hook.at("deque.pop.afterBottom");
    long t = top.get();
    if (b < t) {
      // Empty: thieves took everything. Put bottom back to the empty position (it equals t).
      bottom = t;
      return null;
    }
    Buffer<T> buf = buffer;
    T item = buf.get(b);
    if (b > t) {
      // More than one item was left: a thief cannot reach index b any more. No CAS needed.
      return item;
    }
    // Exactly one item left (b == t): the owner and the thieves compete for it with one CAS.
    hook.at("deque.pop.beforeCas");
    // LINEARIZATION POINT (last item): if the CAS wins, the owner took it.
    boolean won = top.compareAndSet(t, t + 1);
    // Win or lose, the deque is now empty at top == t + 1; bottom must say the same.
    bottom = t + 1;
    // On a loss a thief took the item; report "nothing" and let the caller go stealing.
    return won ? item : null;
  }

  /**
   * Tries once to take the oldest item (top end). Any thread.
   *
   * <p>Progress: wait-free for a single attempt (one read of {@code top}, {@code bottom} and the
   * buffer, one slot read and one CAS, no loop). A caller that retries after {@link Steal.Aborted}
   * is lock-free: an abort means another thread's CAS on {@code top} succeeded.
   *
   * <p>Linearization point: a {@link Steal.Stolen} result takes effect at the successful CAS on
   * {@code top}. {@link Steal.Aborted} and {@link Steal.Empty} take nothing and have no single
   * point where the deque is certainly in a given state: an abort is the failed CAS (some other
   * thread moved {@code top} since this call read it, so the deque may still hold items), and an
   * empty is the read of {@code bottom} that was not above the earlier read of {@code top}. That is
   * exact except during an owner {@link #pop} of the last item, which lowers {@code bottom} before
   * its CAS: a steal that reads it in that window reports empty although the item is still there
   * for a moment. Treat both as "no item taken by this call".
   *
   * @return {@code Stolen(item)}, {@code Empty} or {@code Aborted}
   */
  public Steal<T> steal() {
    // The read order matters: top, then bottom, then buffer. Reading bottom after top means the
    // owner's pop (which lowers bottom before reading top) is seen if it can affect index t.
    long t = top.get();
    hook.at("deque.steal.afterTop");
    long b = bottom;
    if (b <= t) {
      // No item between top and bottom, as far as this call can tell.
      return empty();
    }
    // Read the buffer after bottom: the owner publishes a bigger buffer before the bottom that
    // needs it, so this buffer holds index t (the old one does too: grown() copies, never moves).
    Buffer<T> buf = buffer;
    hook.at("deque.steal.afterBuffer");
    // Read the item BEFORE the CAS: after a successful CAS the owner may reuse the slot.
    T item = buf.get(t);
    hook.at("deque.steal.beforeCas");
    // LINEARIZATION POINT (Stolen): the CAS moves top past the item. It fails if another thief
    // or the owner's pop took index t first. top only increases, so a stale t cannot succeed.
    if (top.compareAndSet(t, t + 1)) {
      return new Steal.Stolen<>(item);
    }
    // Lost the race. Nothing was taken and nothing is retried here.
    return aborted();
  }

  /**
   * Returns the number of items, approximately: exact when no operation is running, otherwise a
   * snapshot of two reads that may be off by the operations in flight. Wait-free, no linearization
   * point (a diagnostic, not part of the deque's contract).
   *
   * @return the approximate number of items, at least 0; between 0 and {@link #capacity()} only
   *     when no other operation is running (with a stale {@code top} it can read higher)
   */
  public int size() {
    // Read top first: it only grows, so reading bottom second keeps the difference non-negative
    // unless pop is in its short window; clamp that.
    long t = top.get();
    long b = bottom;
    return (int) Math.max(0, b - t);
  }

  /**
   * Returns the current number of slots. Wait-free, a diagnostic; it grows by doubling and never
   * shrinks.
   *
   * @return the capacity of the current buffer
   */
  public int capacity() {
    return buffer.capacity();
  }

  @SuppressWarnings("unchecked")
  private static <T> Steal<T> empty() {
    return (Steal<T>) EMPTY;
  }

  @SuppressWarnings("unchecked")
  private static <T> Steal<T> aborted() {
    return (Steal<T>) ABORTED;
  }
}
