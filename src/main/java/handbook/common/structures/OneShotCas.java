package handbook.common.structures;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A one-shot consensus cell: the first proposal to arrive is the decision, forever. It is what the
 * log nodes of the universal constructions (examples 6 and 7) use to choose their successor, so
 * every thread that reaches a node agrees on the same next node.
 *
 * <pre>
 *   cell = null
 *   A.decide(a): CAS(null, a) succeeds  -> returns a
 *   B.decide(b): CAS(null, b) fails     -> reads a, returns a
 *   C.get()                             -> a
 * </pre>
 *
 * <p>Unlike {@code CasConsensus} (example 5), there are no thread ids and no proposal slots: the
 * cell holds the proposal itself, which is enough when proposals are shared objects such as log
 * nodes.
 *
 * @param <T> the type of the decided value
 */
public final class OneShotCas<T> {
  /** Null while undecided; set once by a successful CAS and never changed again. */
  private final AtomicReference<T> decision = new AtomicReference<>();

  private final Hook hook;

  /** Creates an undecided cell with no pause points. */
  public OneShotCas() {
    this(Hook.NONE);
  }

  /**
   * Creates an undecided cell that calls {@code hook} at {@code oneshot.beforeDecide} (before the
   * CAS) and {@code oneshot.afterDecide} (after it, before the result is computed).
   *
   * @param hook the pause points, normally {@link Hook#NONE}
   * @throws NullPointerException if {@code hook} is {@code null}
   */
  public OneShotCas(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Proposes a value and returns the decided one.
   *
   * <p><b>Progress:</b> wait-free. One compare-and-set and at most one read, no loop, so the step
   * count is the same constant however many threads race or stall.
   *
   * <p><b>Linearization point:</b> the successful CAS (the winner's call, which fixes the decision
   * for everyone). A loser linearizes at its failed CAS, which is after the winning one.
   *
   * <p><b>Why it holds:</b> the cell goes from {@code null} to a value once and never back, so
   * exactly one CAS succeeds. A thread whose CAS fails knows the cell is already set, so its
   * following read cannot see {@code null} and returns the one value everybody agrees on.
   *
   * @param proposal the value to propose, not {@code null}
   * @return the decided value: {@code proposal} itself if this call won, else the winner's
   * @throws NullPointerException if {@code proposal} is {@code null}
   */
  public T decide(T proposal) {
    Objects.requireNonNull(proposal, "proposal");
    hook.at("oneshot.beforeDecide");
    boolean won = decision.compareAndSet(null, proposal); // LINEARIZATION POINT when it succeeds
    hook.at("oneshot.afterDecide");
    return won ? proposal : decision.get();
  }

  /**
   * Returns the decided value, or {@code null} if nobody has decided yet.
   *
   * <p><b>Progress:</b> wait-free; one volatile read.
   *
   * <p><b>Linearization point:</b> that read. It sees {@code null} before the winning CAS and the
   * decision after it, and the decision never changes, so the answer is legal at that instant.
   *
   * @return the decision, or {@code null}
   */
  public T get() {
    return decision.get();
  }
}
