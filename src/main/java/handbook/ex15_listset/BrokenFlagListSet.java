package handbook.ex15_listset;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The pitfall, as code: a list set whose "deleted" flag is a separate field instead of part of the
 * pointer. It looks right and loses inserts. Used only by the demo, the tests and the guide.
 *
 * <p>The bug: {@code add} checks that {@code pred} is not deleted, then CASes {@code pred.next}.
 * Those are two steps. If a remover flags and unlinks {@code pred} in between, the CAS still
 * succeeds (the pointer did not change) and hangs the new node behind a node that is no longer in
 * the list. The element is lost although {@code add} returned true. In {@link LockFreeListSet} the
 * mark and the pointer are one CAS, so that CAS fails instead.
 *
 * <p>Not a usable set: no progress or linearizability claims; it is deliberately wrong. Single
 * remover and adder only, no helping, no retry.
 *
 * @param <T> element type
 */
public final class BrokenFlagListSet<T extends Comparable<? super T>> {

  private static final class Node<T> {
    final T key;
    // The flaw: a separate flag that the pointer CAS knows nothing about.
    volatile boolean deleted;
    final AtomicReference<Node<T>> next = new AtomicReference<>();

    Node(T key) {
      this.key = key;
    }
  }

  private final Node<T> head = new Node<>(null);
  private final Hook hook;

  /**
   * Creates an empty set.
   *
   * @param hook called at {@code add.beforeCas}, between the flag check and the CAS
   */
  public BrokenFlagListSet(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Adds an element after checking that its predecessor is not flagged deleted.
   *
   * @param item the element, not null
   * @return true if it linked a node (which may nevertheless have been lost)
   */
  public boolean add(T item) {
    while (true) {
      Node<T> pred = head;
      Node<T> curr = pred.next.get();
      while (curr != null && curr.key.compareTo(item) < 0) {
        pred = curr;
        curr = curr.next.get();
      }
      if (curr != null && curr.key.compareTo(item) == 0 && !curr.deleted) {
        return false;
      }
      if (pred.deleted) {
        continue; // the check that is not atomic with the CAS below
      }
      Node<T> node = new Node<>(item);
      node.next.set(curr);
      hook.at("add.beforeCas");
      if (pred.next.compareAndSet(curr, node)) {
        return true; // pred may have been unlinked since the check: node is then unreachable
      }
    }
  }

  /**
   * Removes an element: flag it, then unlink it with a plain CAS on the predecessor.
   *
   * @param item the element, not null
   * @return true if the element was found and unlinked
   */
  public boolean remove(T item) {
    Node<T> pred = head;
    Node<T> curr = pred.next.get();
    while (curr != null && curr.key.compareTo(item) < 0) {
      pred = curr;
      curr = curr.next.get();
    }
    if (curr == null || curr.key.compareTo(item) != 0) {
      return false;
    }
    curr.deleted = true;
    return pred.next.compareAndSet(curr, curr.next.get());
  }

  /**
   * Reports whether an element is reachable from the head and not flagged.
   *
   * @param item the element, not null
   * @return true if present
   */
  public boolean contains(T item) {
    Node<T> curr = head.next.get();
    while (curr != null && curr.key.compareTo(item) < 0) {
      curr = curr.next.get();
    }
    return curr != null && curr.key.compareTo(item) == 0 && !curr.deleted;
  }
}
