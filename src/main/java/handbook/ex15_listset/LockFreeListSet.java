package handbook.ex15_listset;

import handbook.common.Hook;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicMarkableReference;

/**
 * A lock-free sorted linked-list set (Harris, refined by Michael). Guide: {@code
 * docs/ex15_listset.md}.
 *
 * <p>Nodes are kept in increasing order. Elements are compared with {@code compareTo}, never by
 * hash code, so two different elements can never be mistaken for each other because their hashes
 * collide; two elements that compare equal are the same element. Each node's {@code next} is an
 * {@link AtomicMarkableReference}: a pointer plus a one-bit "this node is deleted" mark that one
 * CAS reads and changes together. Remove first <em>marks</em> the node (logical deletion), then
 * <em>unlinks</em> it (physical deletion). Any thread that walks past a marked node unlinks it.
 *
 * <pre>
 *   head(sentinel) -> [1] -> [4] -> [9] -> null          (no marks)
 *
 *   remove(4) marked [4] and froze before unlinking:
 *   head(sentinel) -> [1] -> [4]* -> [9] -> null         (* = next of [4] carries the mark)
 *
 *   the next add or remove that walks past [4] unlinks it:
 *   head(sentinel) -> [1] -> [9] -> null
 * </pre>
 *
 * <p>Why the mark lives inside the pointer: an insert after [4] is a CAS on {@code [4].next} that
 * expects "unmarked, pointing at [9]". Once [4] is marked that CAS cannot succeed, so a new node
 * can never be hung behind a node that is about to be unlinked and lost. A separate boolean flag
 * would need two steps (check the flag, then CAS the pointer) and loses inserts in between; see
 * {@link BrokenFlagListSet}.
 *
 * <p>Reuse notes for the hash set and skip list examples: the private {@code find} method returns a
 * {@code Window} (pred, curr) around the first node whose key is not smaller than the target,
 * having unlinked every marked node on the way. Lower levels of a skip list use exactly this.
 * Garbage collection removes ABA here: an unlinked node is never reused while a thread holds it.
 *
 * @param <T> element type; elements must be mutually comparable and not null
 */
public final class LockFreeListSet<T extends Comparable<? super T>> {

  /**
   * A list node. {@code key} never changes (null only for the head sentinel). {@code next} holds
   * the successor and this node's own deleted mark; it is written by CAS only.
   */
  private static final class Node<T> {
    final T key;
    final AtomicMarkableReference<Node<T>> next;

    Node(T key, Node<T> successor) {
      this.key = key;
      this.next = new AtomicMarkableReference<>(successor, false);
    }
  }

  /**
   * Result of {@code find}: {@code pred} is unmarked at the time of the check; curr may be null.
   */
  private record Window<T>(Node<T> pred, Node<T> curr) {}

  // Sentinel before the first element; never removed, never marked. Final: the list always
  // starts here, so readers need no volatile read to find it.
  private final Node<T> head = new Node<>(null, null);
  // Pause points for stall tests. Final and non-volatile on purpose (see spec).
  private final Hook hook;

  /** Creates an empty set with no pause points. */
  public LockFreeListSet() {
    this(Hook.NONE);
  }

  /**
   * Creates an empty set.
   *
   * @param hook called at {@code add.beforeCas} (just before the link CAS) and {@code
   *     remove.beforeMark}, {@code remove.afterMark} (just after the marking CAS) and {@code
   *     contains.beforeMarkRead}; use {@link Hook#NONE} in production
   */
  public LockFreeListSet(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Finds the window around {@code key}: {@code curr} is the first node whose key is not smaller
   * than {@code key} (or null at the end), {@code pred} is the node before it. Every marked node
   * met on the way is unlinked first.
   *
   * <p>Progress: lock-free. A restart happens only when an unlink CAS fails, and that means another
   * thread changed {@code pred.next}, which is that thread's progress. Linearization point: none of
   * its own; callers linearize at the reads and CASes described on their methods.
   */
  private Window<T> find(T key) {
    retry:
    while (true) {
      Node<T> pred = head;
      Node<T> curr = pred.next.getReference();
      while (true) {
        if (curr == null) {
          return new Window<>(pred, null);
        }
        // Read curr's successor and curr's own mark in one atomic step.
        boolean[] marked = {false};
        Node<T> succ = curr.next.get(marked);
        while (marked[0]) {
          // curr is logically deleted. Unlink it: pred.next must still be (curr, unmarked); if pred
          // itself got marked or changed, our view is stale, so start over from head.
          if (!pred.next.compareAndSet(curr, succ, false, false)) {
            continue retry;
          }
          // Unlinked (by us). curr is gone; look at its successor.
          curr = succ;
          if (curr == null) {
            return new Window<>(pred, null);
          }
          succ = curr.next.get(marked);
        }
        // curr is live. Stop at the first key that is not smaller than the target.
        if (curr.key.compareTo(key) >= 0) {
          return new Window<>(pred, curr);
        }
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
    while (true) {
      // Step 1: locate the window; any marked nodes on the way are unlinked.
      Window<T> w = find(item);
      if (w.curr() != null && w.curr().key.compareTo(item) == 0) {
        // LINEARIZATION POINT (false): curr was live and equal when find read its next field.
        return false;
      }
      // Step 2: build the node privately, pointing at curr. Nobody can see it yet.
      Node<T> node = new Node<>(item, w.curr());
      // A stall test freezes the thread here: window found, link not yet attempted.
      hook.at("add.beforeCas");
      // Step 3: link it, only if pred still points at curr and pred is not marked.
      // LINEARIZATION POINT (true): when this CAS succeeds the element is in the set.
      if (w.pred().next.compareAndSet(w.curr(), node, false, false)) {
        return true;
      }
      // The CAS failed: pred was marked, or someone linked or unlinked at this spot. The window
      // is stale; retry from a fresh find. Nothing was published, so nothing needs undoing.
    }
  }

  /**
   * Removes an element.
   *
   * <p>Progress: lock-free. A retry happens only when the marking CAS fails (someone else changed
   * or marked the node) or {@code find} restarts; both mean another thread progressed. The unlink
   * after the mark is a single best-effort CAS that is never retried. Linearization point: the
   * successful marking CAS (returns true); for false, the read in {@code find} that saw no equal
   * live element.
   *
   * @param item the element, not null
   * @return true if this call removed it, false if no equal element was present
   * @throws NullPointerException if {@code item} is null
   */
  public boolean remove(T item) {
    Objects.requireNonNull(item, "item");
    while (true) {
      // Step 1: locate the window.
      Window<T> w = find(item);
      if (w.curr() == null || w.curr().key.compareTo(item) != 0) {
        // LINEARIZATION POINT (false): no live equal element when find read the window.
        return false;
      }
      Node<T> victim = w.curr();
      Node<T> succ = victim.next.getReference();
      // A stall test freezes the thread here: victim found, mark not yet attempted.
      hook.at("remove.beforeMark");
      // Step 2: mark the victim, only if its next is still (succ, unmarked). This is logical
      // deletion. If a concurrent add changed victim.next, or another remover marked it, this
      // fails and we retry; the retry's find then reports the element gone if it was removed.
      // LINEARIZATION POINT (true): when this CAS succeeds the element is no longer in the set.
      // (compareAndSet, not attemptMark: attemptMark also "succeeds" when the node is already
      // marked, which would let two removers both report success.)
      if (!victim.next.compareAndSet(succ, succ, false, true)) {
        continue;
      }
      // A stall test freezes the thread here: marked, not yet unlinked.
      hook.at("remove.afterMark");
      // Step 3: try once to unlink. Failure is fine: the pointer changed, and a later find will
      // unlink the marked node. Either way the removal already took effect at the mark.
      w.pred().next.compareAndSet(victim, succ, false, false);
      return true;
    }
  }

  /**
   * Reports whether an equal element is present.
   *
   * <p>Progress: wait-free when the set of possible elements is finite: it never writes, never
   * retries and never waits, so it makes at most one step per node that stays on its path, and the
   * list holds at most one node per possible element. With unlimited elements, other threads could
   * keep linking new nodes ahead of it, so it is then only guaranteed to finish if they stop.
   * Linearization point: for true, the read of the mark of the first node not smaller than {@code
   * item}, which found it clear. For false, a point inside the call at which no equal live element
   * existed. If the walk ended on an equal node: the moment that node was marked. Otherwise: the
   * read of the pointer that led to the next larger node or the end, or, if the node holding that
   * pointer was already marked, the moment it was marked. If the marking came before the call: the
   * start of the call. The last read is not always the point for false: an equal new node can have
   * been added before it.
   *
   * @param item the element, not null
   * @return true if present and not marked deleted
   * @throws NullPointerException if {@code item} is null
   */
  public boolean contains(T item) {
    Objects.requireNonNull(item, "item");
    // Walk with plain pointer reads. Marked nodes are passed over, not unlinked: contains
    // never writes. A marked node may still point forward to live nodes, so the walk is safe.
    Node<T> curr = head.next.getReference();
    while (curr != null && curr.key.compareTo(item) < 0) {
      curr = curr.next.getReference();
    }
    // A stall test freezes the thread here: node found, mark not yet read.
    hook.at("contains.beforeMarkRead");
    // LINEARIZATION POINT (true): the mark read below found the mark clear. For false it is not
    // the point: a marked node means a remover's CAS already happened, and the element was absent
    // from that CAS until a new equal node was linked, which may be before this read.
    return curr != null && curr.key.compareTo(item) == 0 && !curr.next.isMarked();
  }

  /**
   * Returns the live elements in increasing order. Not atomic: concurrent changes may or may not
   * appear, but every element present for the whole call does, in order.
   *
   * <p>Progress: wait-free when the set of possible elements is finite (one pass, no writes, no
   * retries). Linearization point: none; the result is weakly consistent, not a snapshot.
   *
   * @return a new list, sorted
   */
  public List<T> toList() {
    List<T> out = new ArrayList<>();
    for (Node<T> n = head.next.getReference(); n != null; n = n.next.getReference()) {
      if (!n.next.isMarked()) {
        out.add(n.key);
      }
    }
    return out;
  }

  /**
   * Counts the nodes still linked, including marked ones not yet unlinked. A diagnostic for the
   * demo and tests: after a frozen remover it exceeds {@code toList().size()} by the number of
   * pending unlinks.
   *
   * <p>Progress: wait-free when the set of possible elements is finite. Linearization point: none
   * (weakly consistent).
   *
   * @return the number of nodes reachable from the head
   */
  public int physicalLength() {
    int count = 0;
    for (Node<T> n = head.next.getReference(); n != null; n = n.next.getReference()) {
      count++;
    }
    return count;
  }
}
