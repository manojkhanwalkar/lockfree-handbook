package handbook.common;

/**
 * A named pause point inside an algorithm.
 *
 * <p>An algorithm takes a {@code Hook} in its constructor and calls {@link #at(String)} at the
 * points its spec names (for example {@code "enq.afterLink"}). Production code passes {@link
 * #NONE}, which does nothing. A stall test passes a hook that freezes a chosen thread there, so the
 * test can check that the other threads still finish.
 */
@FunctionalInterface
public interface Hook {
  /** A hook that does nothing, for production use. */
  Hook NONE = point -> {};

  /**
   * Called by the algorithm when it reaches a named point.
   *
   * @param point the name of the point, such as {@code "pop.beforeCas"}
   */
  void at(String point);
}
