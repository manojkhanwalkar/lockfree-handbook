package handbook.ex05_consensus;

/**
 * A one-shot consensus object: every participating thread proposes a value, and all of them get the
 * same answer back, which must be one of the proposals.
 *
 * <p>Three rules define it:
 *
 * <ul>
 *   <li><b>Agreement:</b> all calls to {@link #decide} return the same value.
 *   <li><b>Validity:</b> that value is some thread's proposal (not an invented one).
 *   <li><b>Wait-freedom:</b> every call returns in a bounded number of its own steps, however the
 *       other threads are scheduled or stalled. All three implementations in this package have no
 *       loop at all, so the bound is a small constant.
 * </ul>
 *
 * <p>"One-shot" means each thread id may call {@code decide} at most once. The guide is {@code
 * docs/ex05_consensus.md}.
 *
 * @param <T> the type of the proposed values
 */
public interface Consensus<T> {

  /**
   * Proposes a value and returns the value all threads agree on.
   *
   * <p>Implementations document their own progress guarantee and linearization point.
   *
   * @param me the caller's thread id, {@code 0 <= me < threads()}; each id may call at most once
   * @param proposal the value this thread proposes; must not be {@code null}
   * @return the agreed value, which is the proposal of one of the threads
   * @throws NullPointerException if {@code proposal} is {@code null}
   * @throws IllegalArgumentException if {@code me} is out of range
   * @throws IllegalStateException if {@code me} has already called {@code decide}
   */
  T decide(int me, T proposal);

  /**
   * Returns how many threads this object serves: ids {@code 0..threads()-1}.
   *
   * @return the number of thread ids
   */
  int threads();
}
