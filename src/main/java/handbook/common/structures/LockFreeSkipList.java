package handbook.common.structures;

import handbook.common.Hook;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.function.IntSupplier;

/**
 * A lock-free sorted set built as a skip list (Herlihy and Shavit, refined from Fraser). Taught by
 * example 17 and reused by example 18; guide: {@code docs/ex17_skiplist.md}.
 *
 * <p>Every node has one markable {@code next} pointer per level it takes part in. Level 0 (the
 * "bottom") is a plain sorted list like example 15 and alone decides membership; levels above are
 * shortcuts that only make searches shorter. A node of height 3 is linked into levels 0, 1 and 2:
 *
 * <pre>
 *   level 2:  head ----------------------> [7] --------------------> null
 *   level 1:  head ---------> [3] -------> [7] ------> [12] -------> null
 *   level 0:  head -> [1] --> [3] -> [5] -> [7] -> [9] -> [12] -> [15] -> null
 * </pre>
 *
 * <p>Add links the new node at the bottom first (that CAS is the add), then upward. Remove marks
 * from the top down, and the mark at the bottom decides which thread removed the item. Any thread
 * walking past a marked node at some level unlinks it at that level.
 *
 * <p>Reuse notes for example 18 (priority queue): {@link #bottomLevel()} walks the bottom level in
 * increasing order without writing, and {@link #remove(Comparable)} returns true for exactly one
 * caller per element, so {@code deleteMin} is "for each key of {@code bottomLevel()}, return the
 * first one whose {@code remove} you win".
 *
 * @param <T> element type; elements must be mutually comparable and not null
 */
public final class LockFreeSkipList<T extends Comparable<? super T>> {

  /** Number of levels; level 0 is the bottom. Enough for about 2^16 elements. */
  public static final int MAX_LEVELS = 16;

  /**
   * A node. {@code key} never changes (null only for the head). {@code next[l]} holds the successor
   * at level {@code l} and this node's own deleted mark at that level; CAS only.
   */
  private static final class Node<T> {
    final T key;
    final AtomicMarkableReference<Node<T>>[] next;

    // The generic array is created raw: Java forbids new AtomicMarkableReference<Node<T>>[n]. The
    // array never escapes this class and holds only AtomicMarkableReference<Node<T>> values.
    @SuppressWarnings("unchecked")
    Node(T key, int topLevel) {
      this.key = key;
      this.next = new AtomicMarkableReference[topLevel + 1];
    }

    int topLevel() {
      return next.length - 1;
    }
  }

  // The head takes part in every level; it is never removed or marked.
  private final Node<T> head = newHead();
  private final Hook hook;
  private final IntSupplier topLevels;

  /** Creates an empty set with random heights (each level half as likely) and no pause points. */
  public LockFreeSkipList() {
    this(Hook.NONE);
  }

  /**
   * Creates an empty set with random heights.
   *
   * @param hook called at {@code skip.beforeBottomLink}, {@code skip.afterBottomLink}, {@code
   *     skip.beforeUpperLink}, {@code skip.beforeBottomMark}, {@code skip.afterBottomMark} and
   *     {@code skip.beforeMarkRead}; use {@link Hook#NONE} in production
   */
  public LockFreeSkipList(Hook hook) {
    this(hook, LockFreeSkipList::randomTopLevel);
  }

  /**
   * Creates an empty set whose new nodes take their height from {@code topLevels}. Tests and the
   * demo use it for reproducible shapes.
   *
   * @param hook pause points, see {@link #LockFreeSkipList(Hook)}
   * @param topLevels called once per {@code add}; returns the highest level the new node joins,
   *     clamped to {@code 0 .. MAX_LEVELS - 1}; must be thread-safe
   */
  public LockFreeSkipList(Hook hook, IntSupplier topLevels) {
    this.hook = Objects.requireNonNull(hook, "hook");
    this.topLevels = topLevels;
    for (int level = 0; level < MAX_LEVELS; level++) {
      head.next[level] = new AtomicMarkableReference<>(null, false);
    }
  }

  private Node<T> newHead() {
    return new Node<>(null, MAX_LEVELS - 1);
  }

  /** Geometric height: level L is reached with probability 2^-L. */
  private static int randomTopLevel() {
    // The OR sets bit MAX_LEVELS-1 so the count of trailing zeros is at most MAX_LEVELS-1.
    return Integer.numberOfTrailingZeros(ThreadLocalRandom.current().nextInt() | (1 << 15));
  }

  /**
   * Fills {@code preds[l]} and {@code succs[l]} for every level: {@code succs[l]} is the first node
   * at level {@code l} whose key is not smaller than {@code key} (null at the end) and {@code
   * preds[l]} the node before it. Every marked node met on the way is unlinked at that level first.
   *
   * <p>Progress: lock-free. A restart (from the head) happens only when an unlink CAS fails, which
   * means another thread changed {@code pred.next[level]}. Linearization point: none of its own.
   *
   * @return true if {@code succs[0]} holds an equal key; it was unmarked when read
   */
  private boolean find(T key, Node<T>[] preds, Node<T>[] succs) {
    boolean[] marked = {false};
    retry:
    while (true) {
      Node<T> pred = head;
      for (int level = MAX_LEVELS - 1; level >= 0; level--) {
        Node<T> curr = pred.next[level].getReference();
        while (curr != null) {
          // Read curr's successor at this level together with curr's mark at this level.
          Node<T> succ = curr.next[level].get(marked);
          if (marked[0]) {
            // curr is deleted at this level: cut it out. pred.next[level] must still be
            // (curr, unmarked); if not, our view is stale, so start again from the head.
            if (!pred.next[level].compareAndSet(curr, succ, false, false)) {
              continue retry;
            }
            curr = succ;
          } else if (curr.key.compareTo(key) < 0) {
            pred = curr;
            curr = succ;
          } else {
            break;
          }
        }
        preds[level] = pred;
        succs[level] = curr;
      }
      return succs[0] != null && succs[0].key.compareTo(key) == 0;
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> Node<T>[] newWindow() {
    // Raw array creation, as for Node.next; the array stays inside one add or remove call.
    return (Node<T>[]) new Node[MAX_LEVELS];
  }

  /**
   * Adds an element if no equal element is present.
   *
   * <p>Progress: lock-free. Every retry (a failed link CAS, or a restart inside {@code find}) means
   * another thread's CAS succeeded; the upper-level linking loop retries only on a failed CAS or a
   * stale window for the same reason, and stops as soon as a remover is seen. Linearization point:
   * the successful bottom-level link CAS (returns true); for false, the read in {@code find} that
   * saw an equal live element at the bottom. Upper levels are not part of membership: a node still
   * missing from them is already in the set.
   *
   * @param item the element, not null
   * @return true if it was added, false if an equal element was already present
   * @throws NullPointerException if {@code item} is null
   */
  public boolean add(T item) {
    Objects.requireNonNull(item, "item");
    int top = Math.max(0, Math.min(MAX_LEVELS - 1, topLevels.getAsInt()));
    Node<T>[] preds = newWindow();
    Node<T>[] succs = newWindow();
    while (true) {
      if (find(item, preds, succs)) {
        // LINEARIZATION POINT (false): an equal node was live at the bottom when find read it.
        return false;
      }
      // Build the node privately. Every level points at what find saw there. Nobody can see it.
      Node<T> node = new Node<>(item, top);
      for (int level = 0; level <= top; level++) {
        node.next[level] = new AtomicMarkableReference<>(succs[level], false);
      }
      // A stall test freezes the thread here: window found, nothing published.
      hook.at("skip.beforeBottomLink");
      // LINEARIZATION POINT (true): once this CAS succeeds the item is in the set. It fails if
      // preds[0] was marked or changed; nothing was published, so retry from a fresh find.
      if (!preds[0].next[0].compareAndSet(succs[0], node, false, false)) {
        continue;
      }
      // A stall test freezes the thread here: in the set, upper levels not yet linked.
      hook.at("skip.afterBottomLink");
      linkUpperLevels(item, node, top, preds, succs);
      return true;
    }
  }

  /**
   * Links an already added node into levels 1 and up. This is where skip lists usually go wrong: a
   * concurrent {@code find} can have moved the neighbours, or a remover can already be deleting the
   * node, and a deleted node must never be linked behind a live one.
   */
  private void linkUpperLevels(T item, Node<T> node, int top, Node<T>[] preds, Node<T>[] succs) {
    boolean[] marked = {false};
    build:
    for (int level = 1; level <= top; level++) {
      while (true) {
        // Re-read our own pointer at this level; a remover marks them from the top down.
        Node<T> expected = node.next[level].get(marked);
        if (marked[0]) {
          break build; // being removed: stop building, do not link a deleted node
        }
        // An equal key ahead of us at this level is an older node of the same element that a
        // remover is deleting: find stops at the first live node with key >= ours, so it never
        // reaches a dead node hidden behind us. Cut it out before linking in front of it.
        if (succs[level] != null && succs[level].key.compareTo(item) == 0) {
          find(item, preds, succs);
          if (succs[0] != node) {
            break build; // the node is no longer at the bottom: it was removed
          }
          continue;
        }
        // find may have shown new neighbours since we set our pointer: aim at them. This CAS fails
        // only if a remover marked the pointer in between.
        if (expected != succs[level]
            && !node.next[level].compareAndSet(expected, succs[level], false, false)) {
          break build;
        }
        hook.at("skip.beforeUpperLink");
        // Link into this level: preds[level] must still point at succs[level] and be unmarked.
        if (preds[level].next[level].compareAndSet(succs[level], node, false, false)) {
          break;
        }
        // The window at this level is stale: look again.
        find(item, preds, succs);
        if (succs[0] != node) {
          break build; // the node is no longer at the bottom: it was removed
        }
      }
    }
    // A remover may have marked the node while we were linking a level: that level's CAS can
    // succeed after the mark, leaving a marked node linked above. One find unlinks it.
    if (node.next[0].isMarked()) {
      find(item, preds, succs);
    }
  }

  /**
   * Removes an element.
   *
   * <p>Progress: lock-free. Marking an upper level retries only when its {@code next} changed (an
   * adder linked behind it: that thread progressed); the bottom mark CAS retries only for the same
   * reason; {@code find} is lock-free. Linearization point: the successful bottom-level marking CAS
   * (returns true). For false: when another remover won the bottom mark, that remover's marking
   * CAS; otherwise the read in {@code find} that saw no equal live element, or, if the node it read
   * from had been removed meanwhile, the moment that node was marked.
   *
   * @param item the element, not null
   * @return true if this call removed it, false if no equal element was present
   * @throws NullPointerException if {@code item} is null
   */
  public boolean remove(T item) {
    Objects.requireNonNull(item, "item");
    Node<T>[] preds = newWindow();
    Node<T>[] succs = newWindow();
    if (!find(item, preds, succs)) {
      // LINEARIZATION POINT (false): the read in find that saw no equal live node at the bottom,
      // or the marking of the node it read from, if that node was removed meanwhile.
      return false;
    }
    Node<T> victim = succs[0];
    boolean[] marked = {false};
    // Mark from the top down. Upper marks are only an announcement ("do not build on this node");
    // several removers may all mark them, so attemptMark is fine here.
    for (int level = victim.topLevel(); level >= 1; level--) {
      Node<T> succ = victim.next[level].get(marked);
      while (!marked[0]) {
        victim.next[level].attemptMark(succ, true);
        succ = victim.next[level].get(marked);
      }
    }
    Node<T> succ = victim.next[0].get(marked);
    // A stall test freezes the thread here: victim found, upper levels marked, bottom not yet.
    hook.at("skip.beforeBottomMark");
    while (true) {
      if (marked[0]) {
        // LINEARIZATION POINT (false): another remover's bottom mark CAS came first.
        return false;
      }
      // LINEARIZATION POINT (true): the bottom mark decides who removed the item. compareAndSet,
      // not attemptMark: attemptMark also succeeds on an already marked node, so two removers
      // would both report true.
      if (victim.next[0].compareAndSet(succ, succ, false, true)) {
        // A stall test freezes the thread here: removed, not yet unlinked anywhere.
        hook.at("skip.afterBottomMark");
        // Unlink the victim at every level; find cuts out every marked node it passes.
        find(item, preds, succs);
        return true;
      }
      // Failed: a neighbour linked behind the victim, or another remover marked it. Re-read.
      succ = victim.next[0].get(marked);
    }
  }

  /**
   * Reports whether an equal element is present.
   *
   * <p>Progress: wait-free when the set of possible elements is finite: it never writes, retries or
   * waits and takes at most one step per node on its path, and the lists hold at most one node per
   * possible element. With unlimited elements, other threads could keep linking nodes ahead of it.
   * Linearization point: for true, the read of the bottom node's mark that found it clear. For
   * false, a point inside the call at which no equal live element existed. If the walk ended on an
   * equal node: the moment that node was marked. Otherwise: the read of the pointer that led to the
   * next larger node or the end, or, if the node holding that pointer was already marked, the
   * moment it was marked. If the marking came before the call: the start of the call. The last read
   * is not always the point for false: an equal new node can have been added before it.
   *
   * @param item the element, not null
   * @return true if present and not marked deleted
   * @throws NullPointerException if {@code item} is null
   */
  public boolean contains(T item) {
    Objects.requireNonNull(item, "item");
    Node<T> curr = lowerBound(item, null);
    // A stall test freezes the thread here: node found, mark not yet read.
    hook.at("skip.beforeMarkRead");
    // LINEARIZATION POINT (true): this mark read found the mark clear. Not the point for false.
    return curr != null && curr.key.compareTo(item) == 0 && !curr.next[0].isMarked();
  }

  /**
   * Descends from the top level, only reading, and returns the first bottom-level node whose key is
   * not smaller than {@code key}; it may be marked. Marked nodes are walked past (they still point
   * forward) and not unlinked, but the search never goes down a level from one: a removed node's
   * lower pointers froze when they were marked, so they miss every node added since. Counts nodes
   * read into {@code steps[0]} when given.
   */
  private Node<T> lowerBound(T key, int[] steps) {
    Node<T> pred = head;
    Node<T> curr = null;
    boolean[] marked = {false};
    for (int level = MAX_LEVELS - 1; level >= 0; level--) {
      curr = pred.next[level].getReference();
      while (curr != null && curr.key.compareTo(key) < 0) {
        if (steps != null) {
          steps[0]++;
        }
        Node<T> succ = curr.next[level].get(marked);
        // Go down only from a node that is not marked. A late upper link can show a removed node
        // here until its adder's cleanup find has run (see linkUpperLevels).
        if (!marked[0]) {
          pred = curr;
        }
        curr = succ;
      }
    }
    return curr;
  }

  /**
   * Counts the nodes a search for {@code item} reads before it can decide, for the demo's
   * comparison with a plain list.
   *
   * <p>Progress: wait-free when the set of possible elements is finite. Linearization point: none
   * (a diagnostic).
   *
   * @param item the element to look for, not null
   * @return the number of nodes the descent stepped over, counted at every level
   */
  public int searchSteps(T item) {
    Objects.requireNonNull(item, "item");
    int[] steps = {0};
    lowerBound(item, steps);
    return steps[0];
  }

  /**
   * Returns an iterator over the live elements of the bottom level in increasing order, for example
   * 18's {@code deleteMin}. It never writes and never unlinks, so it cannot block or be blocked. It
   * is weakly consistent: an element present for the whole iteration is returned, an element added
   * or removed meanwhile may or may not be. It does not support {@code remove}; call {@link
   * #remove(Comparable)} for each returned key and keep the ones it returns true for.
   *
   * <p>Progress: each {@code hasNext} and {@code next} is wait-free when the set of possible
   * elements is finite (they only read). Linearization point: none; each returned element was live
   * (bottom mark clear) when the iterator read it.
   *
   * @return a new iterator; it reads the structure as it goes
   */
  public Iterator<T> bottomLevel() {
    return new BottomIterator();
  }

  /** Walks level 0 and skips nodes whose bottom mark is set; one node of look-ahead. */
  private final class BottomIterator implements Iterator<T> {
    private Node<T> ahead = liveAfter(head);

    @Override
    public boolean hasNext() {
      return ahead != null;
    }

    @Override
    public T next() {
      Node<T> returned = ahead;
      if (returned == null) {
        throw new NoSuchElementException();
      }
      ahead = liveAfter(returned);
      return returned.key;
    }

    /** First node after {@code node} at the bottom whose mark is clear, or null. */
    private Node<T> liveAfter(Node<T> node) {
      Node<T> curr = node.next[0].getReference();
      while (curr != null && curr.next[0].isMarked()) {
        curr = curr.next[0].getReference();
      }
      return curr;
    }
  }

  /**
   * Returns the live elements in increasing order, weakly consistent like {@link #bottomLevel()}.
   *
   * <p>Progress: wait-free when the set of possible elements is finite. Linearization point: none.
   *
   * @return a new sorted list
   */
  public List<T> toList() {
    List<T> out = new ArrayList<>();
    bottomLevel().forEachRemaining(out::add);
    return out;
  }

  /**
   * Returns the keys of every node linked at {@code level}, marked ones included, in order. A
   * diagnostic for tests and the demo; meaningful when no other thread is changing the set.
   *
   * <p>Progress: wait-free when the set of possible elements is finite. Linearization point: none.
   *
   * @param level 0 (bottom) up to {@code MAX_LEVELS - 1}
   * @return a new list
   */
  public List<T> levelKeys(int level) {
    List<T> out = new ArrayList<>();
    for (Node<T> n = head.next[level].getReference(); n != null; n = n.next[level].getReference()) {
      out.add(n.key);
    }
    return out;
  }

  /**
   * Counts the nodes at {@code level} whose mark at that level is set but which are still linked
   * there. Zero is expected at rest. A diagnostic, like {@link #levelKeys(int)}.
   *
   * <p>Progress: wait-free when the set of possible elements is finite. Linearization point: none.
   *
   * @param level 0 (bottom) up to {@code MAX_LEVELS - 1}
   * @return the number of marked nodes still linked at that level
   */
  public int markedLinked(int level) {
    int count = 0;
    for (Node<T> n = head.next[level].getReference(); n != null; n = n.next[level].getReference()) {
      if (n.next[level].isMarked()) {
        count++;
      }
    }
    return count;
  }
}
