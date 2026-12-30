package handbook.common.structures;

import handbook.common.Hook;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.ToIntFunction;

/**
 * A lock-free hash set with split ordering (Shalev and Shavit). Taught by example 16 ({@code
 * docs/ex16_hashset.md}); reused by example 25.
 *
 * <p>All items live in one linked list, sorted by the <em>bit-reversed</em> hash. A bucket is not a
 * separate list but a pointer to a permanent <em>sentinel</em> node inside that list, so a lookup
 * starts at its bucket's sentinel instead of at the head. Doubling the table changes only the
 * number of low hash bits that pick a bucket; because the order is by reversed bits, the items of
 * old bucket 1 (of 2) are already next to each other and a new sentinel 3 (of 4) is simply inserted
 * among them. No item moves.
 *
 * <pre>
 *   table size 2 (hash = value, printed as the node's item):
 *   S0 -> 4 -> 2 -> 6 -> S1 -> 1 -> 5 -> 3 -> 7
 *
 *   size 4: sentinel S2 (parent S0) and S3 (parent S1) are linked in place; nothing else changes:
 *   S0 -> 4 -> S2 -> 2 -> 6 -> S1 -> 1 -> 5 -> S3 -> 3 -> 7
 * </pre>
 *
 * <p>Keys: an item's key is {@code reverse(hash | 0x80000000)}, which is odd; a sentinel's key is
 * {@code reverse(index)}, which is even, so a sentinel never equals an item key. Keys are compared
 * as unsigned ints. Different items can share one key (equal hashes): they form a <em>run</em>,
 * scanned with {@code equals}, and a new item is linked at the run's end, so two racing adds of one
 * item collide on the same CAS.
 *
 * <p>Marks live inside each node's {@code next} ({@link AtomicMarkableReference}), exactly as in
 * the ordered list set of example 15: remove marks, any later walk unlinks. This class copies that
 * pattern because examples may not import each other.
 *
 * @param <T> element type; {@code equals} must agree with the hash function; not null
 */
public final class SplitOrderedSet<T> {

  /** Largest number of buckets; the bucket array is allocated once at this size. */
  public static final int MAX_BUCKETS = 1 << 14;

  /** The table doubles when the average number of items per bucket passes this. */
  static final int MAX_LOAD = 4;

  /**
   * A list node. {@code key} and {@code item} never change ({@code item} is null for a sentinel).
   * {@code next} holds the successor and this node's own deleted mark, written by CAS only.
   */
  private static final class Node<T> {
    final int key;
    final T item;
    final AtomicMarkableReference<Node<T>> next;

    Node(int key, T item, Node<T> successor) {
      this.key = key;
      this.item = item;
      this.next = new AtomicMarkableReference<>(successor, false);
    }
  }

  /**
   * Result of {@code find}: {@code pred} is the node before {@code curr}; {@code curr} is the match
   * if there is one, otherwise the first node with a larger key (null at the end). {@code match} is
   * the live node equal to the target, or null.
   */
  private record Window<T>(Node<T> pred, Node<T> curr, Node<T> match) {}

  private final ToIntFunction<? super T> hasher;
  // Pause points for stall tests. Final and non-volatile on purpose.
  private final Hook hook;
  // buckets[i] is sentinel i once initialised, else null. A reference per slot, not a hot cell:
  // see DEVIATIONS.md on padding. Bucket 0 is the list head and is never null.
  private final AtomicReferenceArray<Node<T>> buckets = new AtomicReferenceArray<>(MAX_BUCKETS);
  // Number of buckets in use: a power of two, only ever doubled by CAS.
  private final AtomicInteger tableSize = new AtomicInteger(2);
  // Approximate item count; only the resize decision reads it.
  private final AtomicInteger count = new AtomicInteger();

  /**
   * Creates an empty set with no pause points.
   *
   * @param hasher maps an element to its hash; tests pass a bad one to force collisions
   */
  public SplitOrderedSet(ToIntFunction<? super T> hasher) {
    this(hasher, Hook.NONE);
  }

  /**
   * Creates an empty set.
   *
   * @param hasher maps an element to its hash
   * @param hook called at {@code add.beforeCas} (just before the link CAS), {@code
   *     remove.beforeMark}, {@code remove.afterMark} (just after the marking CAS), {@code
   *     contains.beforeMarkRead}, {@code bucket.beforeLink} (just before a sentinel's link CAS) and
   *     {@code resize.beforeCas}; use {@link Hook#NONE} in production
   */
  public SplitOrderedSet(ToIntFunction<? super T> hasher, Hook hook) {
    this.hasher = Objects.requireNonNull(hasher, "hasher");
    this.hook = Objects.requireNonNull(hook, "hook");
    // Sentinel 0 has the smallest key (0), so it is the head of the whole list.
    buckets.set(0, new Node<>(sentinelKey(0), null, null));
  }

  /**
   * The key of an item: bit-reversed hash with the top bit forced on, so the key is odd.
   *
   * @param hash the item's hash
   * @return the item's position key in the list
   */
  public static int itemKey(int hash) {
    return Integer.reverse(hash | 0x80000000);
  }

  /**
   * The key of a bucket's sentinel: bit-reversed index, so the key is even.
   *
   * @param index the bucket number, not negative
   * @return the sentinel's position key in the list
   */
  public static int sentinelKey(int index) {
    return Integer.reverse(index);
  }

  /**
   * The bucket this one splits from: its index without the highest set bit.
   *
   * @param index the bucket number, not negative; bucket 0 is its own parent
   * @return the parent bucket's number
   */
  public static int parent(int index) {
    return index & ~Integer.highestOneBit(index);
  }

  private int bucket(int hash) {
    return hash & (tableSize.get() - 1);
  }

  /**
   * Returns the sentinel of the nearest bucket, this one or an ancestor, that is initialised.
   * Read-only. Its key is not larger than the target's, so a walk from it is correct, only longer.
   */
  private Node<T> nearestSentinel(int index) {
    int i = index;
    while (true) {
      Node<T> s = buckets.get(i);
      if (s != null) {
        return s;
      }
      // Bucket 0 is always set, so this ends.
      i = parent(i);
    }
  }

  /**
   * Returns the sentinel of bucket {@code index}, creating it (and first its parent) if needed.
   *
   * <p>Progress: lock-free: a retry means the link CAS failed, i.e. another thread linked a node at
   * the same spot. Recursion depth is at most 14. Linearization point: none visible to callers (the
   * set's contents do not change); the sentinel becomes part of the list at its link CAS.
   */
  private Node<T> sentinelFor(int index) {
    Node<T> existing = buckets.get(index);
    if (existing != null) {
      return existing;
    }
    // The parent's sentinel must be in the list first: it is where our walk starts.
    Node<T> start = sentinelFor(parent(index));
    int key = sentinelKey(index);
    Node<T> sentinel;
    while (true) {
      Window<T> w = find(start, key, null);
      if (w.match() != null) {
        // Another thread linked sentinel `index` first: adopt its node. Two sentinels with one key
        // would split the bucket's items between them.
        sentinel = w.match();
        break;
      }
      Node<T> fresh = new Node<>(key, null, w.curr());
      // A stall test freezes two threads here, both with the same window and nothing published.
      hook.at("bucket.beforeLink");
      // Link it, only if pred still points at curr and pred is not marked. If we lose, another
      // thread changed this spot (maybe linked this very sentinel); the next find tells us.
      if (w.pred().next.compareAndSet(w.curr(), fresh, false, false)) {
        sentinel = fresh;
        break;
      }
    }
    // Publish for later lookups. Every racer holds the same node, so a lost CAS changes nothing.
    buckets.compareAndSet(index, null, sentinel);
    return sentinel;
  }

  /** True if {@code curr} is the node we look for: an equal item, or (item null) the sentinel. */
  private static <T> boolean matches(Node<T> curr, T item) {
    return item == null ? curr.item == null : item.equals(curr.item);
  }

  /**
   * Walks from {@code start} to the window for {@code key} and {@code item}: skips nodes with a
   * smaller key and unequal nodes inside the run of equal keys, stopping at a live match or at the
   * first live node with a larger key (the end of the run). Every marked node met on the way is
   * unlinked first.
   *
   * <p>Progress: lock-free. A restart happens only when an unlink CAS fails, which means another
   * thread changed {@code pred.next}. Linearization point: none of its own; callers linearize at
   * the reads and CASes described on their methods.
   */
  private Window<T> find(Node<T> start, int key, T item) {
    retry:
    while (true) {
      Node<T> pred = start;
      Node<T> curr = pred.next.getReference();
      while (true) {
        if (curr == null) {
          return new Window<>(pred, null, null);
        }
        // Read curr's successor and curr's own mark in one atomic step.
        boolean[] marked = {false};
        Node<T> succ = curr.next.get(marked);
        while (marked[0]) {
          // curr is logically deleted. Unlink it: pred.next must still be (curr, unmarked); if
          // pred itself got marked or changed, our view is stale, so start over from the start.
          if (!pred.next.compareAndSet(curr, succ, false, false)) {
            continue retry;
          }
          curr = succ;
          if (curr == null) {
            return new Window<>(pred, null, null);
          }
          succ = curr.next.get(marked);
        }
        // curr is live. Keys are unsigned; sentinels (even) and items (odd) never share a key.
        int cmp = Integer.compareUnsigned(curr.key, key);
        if (cmp > 0) {
          return new Window<>(pred, curr, null);
        }
        if (cmp == 0 && matches(curr, item)) {
          return new Window<>(pred, curr, curr);
        }
        // Smaller key, or an unequal item inside the run: keep walking.
        pred = curr;
        curr = succ;
      }
    }
  }

  /**
   * Adds an element if no equal element is present.
   *
   * <p>Progress: lock-free. A retry happens only when the link CAS fails or {@code find} restarts,
   * and each means another thread's CAS succeeded. Linearization point: the successful link CAS
   * (returns true); for false, the read in {@code find} that saw an equal live element.
   *
   * @param item the element, not null
   * @return true if it was added, false if an equal element was already present
   * @throws NullPointerException if {@code item} is null
   */
  public boolean add(T item) {
    Objects.requireNonNull(item, "item");
    int hash = hasher.applyAsInt(item);
    int key = itemKey(hash);
    // Read the size once: the table only grows, so a bucket of this size is an ancestor-or-self of
    // the bucket at any later size, and its sentinel is a valid place to start.
    Node<T> start = sentinelFor(bucket(hash));
    while (true) {
      Window<T> w = find(start, key, item);
      if (w.match() != null) {
        // LINEARIZATION POINT (false): the equal node was live when find read its next field.
        return false;
      }
      // Build the node privately, pointing at the first larger key: the end of the equal-key run.
      Node<T> node = new Node<>(key, item, w.curr());
      // A stall test freezes the thread here: window found, link not yet attempted.
      hook.at("add.beforeCas");
      // LINEARIZATION POINT (true): when this CAS succeeds the element is in the set. Two racing
      // adds of one item both aim at the end of the run, so only one CAS can succeed; the other
      // re-finds and sees the winner's node.
      if (w.pred().next.compareAndSet(w.curr(), node, false, false)) {
        grow(count.incrementAndGet());
        return true;
      }
      // The CAS failed: the window is stale. Nothing was published, so nothing needs undoing.
    }
  }

  /**
   * Doubles the table once if the average load passed the limit. One CAS, no loop: if it fails,
   * another thread already doubled it. Readers never wait for it: a lookup that read the old size
   * still lands in an ancestor bucket whose sentinel is in the list.
   */
  private void grow(int items) {
    int size = tableSize.get();
    if (items > MAX_LOAD * size && size < MAX_BUCKETS) {
      // A stall test freezes the thread here: the decision is made, the table not yet doubled.
      hook.at("resize.beforeCas");
      // The new buckets start empty (null) and fill in on first use; no item is touched.
      tableSize.compareAndSet(size, size << 1);
    }
  }

  /**
   * Removes an element.
   *
   * <p>Progress: lock-free. A retry happens only when the marking CAS fails or {@code find}
   * restarts; both mean another thread progressed. The unlink after the mark is one best-effort CAS
   * that is never retried. Linearization point: the successful marking CAS (returns true); for
   * false, the read in {@code find} that saw no equal live element.
   *
   * @param item the element, not null
   * @return true if this call removed it, false if no equal element was present
   * @throws NullPointerException if {@code item} is null
   */
  public boolean remove(T item) {
    Objects.requireNonNull(item, "item");
    int hash = hasher.applyAsInt(item);
    int key = itemKey(hash);
    // Read-only start: removing never needs to create a sentinel.
    Node<T> start = nearestSentinel(bucket(hash));
    while (true) {
      Window<T> w = find(start, key, item);
      Node<T> victim = w.match();
      if (victim == null) {
        // LINEARIZATION POINT (false): no equal live node when find read the window.
        return false;
      }
      Node<T> succ = victim.next.getReference();
      // A stall test freezes the thread here: victim found, mark not yet attempted.
      hook.at("remove.beforeMark");
      // LINEARIZATION POINT (true): when this CAS succeeds the element is gone. compareAndSet, not
      // attemptMark: attemptMark also succeeds on an already marked node, so two removers of one
      // element could both report true.
      if (!victim.next.compareAndSet(succ, succ, false, true)) {
        continue;
      }
      // A stall test freezes the thread here: marked, not yet unlinked.
      hook.at("remove.afterMark");
      // Try once to unlink. Failure is fine: a later find unlinks it.
      w.pred().next.compareAndSet(victim, succ, false, false);
      count.decrementAndGet();
      return true;
    }
  }

  /**
   * Reports whether an equal element is present.
   *
   * <p>Progress: lock-free; it never writes, never retries and never waits for another thread.
   * Wait-free only when there are finitely many possible elements and no two of them share a key
   * (the hash ignoring its top bit): then the list holds a bounded number of nodes and the walk
   * ends. If elements share a key, a remove and a re-add of one of them puts a fresh node at the
   * end of the run, so a walk can keep following fresh nodes for as long as others keep doing that.
   * It does not create sentinels; it starts at the nearest initialised ancestor bucket.
   * Linearization point: for true, the read of the mark of an equal node, which found it clear. For
   * false, a point inside the call at which no equal live element existed: the earlier of (a) the
   * read that showed the next larger key or the end, and (b) the moment just before an equal node
   * is linked during the call. If it passed equal nodes, the last one it passed was marked at some
   * point before its walk ended, and the point is no earlier than that mark (or the start of the
   * call). The read of a mark is not the point for false: a remover and an adder may replace the
   * node with an equal new one before the walk ends, and an element equal to the target may be
   * linked after the walk passed an unequal node and before it read that node's successor.
   *
   * @param item the element, not null
   * @return true if present and not marked deleted
   * @throws NullPointerException if {@code item} is null
   */
  public boolean contains(T item) {
    Objects.requireNonNull(item, "item");
    int hash = hasher.applyAsInt(item);
    int key = itemKey(hash);
    // Plain pointer reads; marked nodes are passed, not unlinked: contains never writes.
    Node<T> curr = nearestSentinel(bucket(hash)).next.getReference();
    while (curr != null) {
      int cmp = Integer.compareUnsigned(curr.key, key);
      if (cmp > 0) {
        return false;
      }
      if (cmp == 0 && item.equals(curr.item)) {
        // A stall test freezes the thread here: equal node found, mark not yet read.
        hook.at("contains.beforeMarkRead");
        // LINEARIZATION POINT (true): the mark read below found the mark clear. A marked equal
        // node does not end the walk: a later node in the run may be a live re-add.
        if (!curr.next.isMarked()) {
          return true;
        }
      }
      curr = curr.next.getReference();
    }
    return false;
  }

  /**
   * Returns the live elements in list order (bit-reversed hash order, not insertion order). Not
   * atomic: concurrent changes may or may not appear.
   *
   * <p>Progress: lock-free (one pass, no writes); wait-free only when there are finitely many
   * possible elements and no two share a key. Linearization point: none; the result is weakly
   * consistent, not a snapshot.
   *
   * @return a new list
   */
  public List<T> toList() {
    List<T> out = new ArrayList<>();
    for (Node<T> n = head().next.getReference(); n != null; n = n.next.getReference()) {
      if (n.item != null && !n.next.isMarked()) {
        out.add(n.item);
      }
    }
    return out;
  }

  /**
   * Returns the live list as text, sentinels as {@code S<index>} and items as {@code toString}, for
   * the demo and tests. Weakly consistent, like {@link #toList()}.
   *
   * <p>Progress: lock-free; wait-free only when there are finitely many possible elements and no
   * two share a key. Linearization point: none.
   *
   * @return one string per live node, in list order, starting with {@code S0}
   */
  public List<String> describe() {
    List<String> out = new ArrayList<>();
    out.add("S0");
    for (Node<T> n = head().next.getReference(); n != null; n = n.next.getReference()) {
      if (!n.next.isMarked()) {
        out.add(n.item == null ? "S" + Integer.reverse(n.key) : String.valueOf(n.item));
      }
    }
    return out;
  }

  /**
   * Returns the current number of buckets, a power of two between 2 and {@link #MAX_BUCKETS}.
   *
   * <p>Progress: wait-free (one read). Linearization point: that read.
   *
   * @return the table size
   */
  public int tableSize() {
    return tableSize.get();
  }

  /**
   * Returns the item count the resize decision uses. It can be briefly off while adds and removes
   * are between their CAS and their counter update.
   *
   * <p>Progress: wait-free (one read). Linearization point: none (approximate).
   *
   * @return the approximate number of elements
   */
  public int approximateSize() {
    return count.get();
  }

  private Node<T> head() {
    return buckets.get(0);
  }
}
