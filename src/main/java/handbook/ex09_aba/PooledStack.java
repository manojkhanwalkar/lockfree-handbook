package handbook.ex09_aba;

import java.util.List;
import java.util.StringJoiner;

/**
 * A stack that recycles popped nodes through a free pool instead of leaving them to the garbage
 * collector. Example 9 has two implementations: one that is broken by the ABA problem and one that
 * is not.
 *
 * @param <T> the element type; {@code null} elements are rejected
 */
public interface PooledStack<T> {
  /** The most nodes {@link #snapshot()} and {@link #describe()} follow; a corrupt list may loop. */
  int MAX_SNAPSHOT = 8;

  /**
   * Pushes a value, reusing a pooled node when one is free.
   *
   * @param value the value to push
   * @throws NullPointerException if {@code value} is null
   */
  void push(T value);

  /**
   * Removes and returns the top value.
   *
   * @return the removed value, or {@code null} if the stack was empty
   */
  T pop();

  /**
   * Lists the values from the top down, for display only. It is not linearizable: it reads the
   * nodes one by one while others may change them. It follows at most {@code MAX_SNAPSHOT + 1}
   * nodes, so a corrupted list that loops cannot hang it.
   *
   * <p>Progress: wait-free (at most {@code MAX_SNAPSHOT + 1} reads); not linearizable, display
   * only.
   *
   * @return up to {@code MAX_SNAPSHOT + 1} values, top first
   */
  List<T> snapshot();

  /**
   * Returns how many nodes were ever allocated; a push that reuses a pooled node does not add one.
   *
   * <p>Progress: wait-free (one read); the value is only a counter read, for the demo.
   *
   * @return the number of nodes allocated so far
   */
  int nodesAllocated();

  /**
   * Describes the stack for the demo, for example {@code top -> a -> b}.
   *
   * <p>Progress: wait-free, bounded like {@link #snapshot()}; not linearizable, the picture is the
   * point.
   *
   * @return a one-line picture of {@link #snapshot()}
   */
  default String describe() {
    List<T> values = snapshot();
    if (values.isEmpty()) {
      return "(empty)";
    }
    StringJoiner joined = new StringJoiner(" -> ", "top -> ", "");
    for (int i = 0; i < Math.min(values.size(), MAX_SNAPSHOT); i++) {
      joined.add(String.valueOf(values.get(i)));
    }
    return values.size() > MAX_SNAPSHOT
        ? joined + " -> ... (loops or too long)"
        : joined.toString();
  }
}
