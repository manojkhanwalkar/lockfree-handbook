package handbook.ex08_counters;

import handbook.common.Hook;
import handbook.common.structures.StripedCounter;

/**
 * A wait-free counter with one cell per thread, built on {@link StripedCounter}. Each thread adds
 * to its own cell, so threads do not contend at all; {@link #sum()} adds the cells up.
 *
 * <p>Guide: {@code docs/ex08_counters.md}. AMP chapters 5 and 7.
 */
public final class Striped implements Counter {
  /** The cells; shared structure taught by this example. Never reassigned. */
  private final StripedCounter cells;

  /**
   * Creates a counter at zero with no pause points.
   *
   * @param slots how many threads (slot ids {@code 0..slots-1}) will increment
   */
  public Striped(int slots) {
    this(slots, Hook.NONE);
  }

  /**
   * Creates a counter at zero that calls {@code hook} at {@code add.beforeAdd} and {@code
   * sum.afterCell}.
   *
   * @param slots how many threads (slot ids {@code 0..slots-1}) will increment
   * @param hook the pause points, usually a stall-test gate
   */
  public Striped(int slots, Hook hook) {
    this.cells = new StripedCounter(slots, hook);
  }

  /**
   * Adds one to the caller's own cell.
   *
   * <p>Progress: wait-free where the hardware provides fetch-and-add: one add on a cell no other
   * thread writes, at most one step. Linearization point: that add (see {@link
   * StripedCounter#add}).
   *
   * @param me the caller's slot id; each concurrent thread needs its own for the full benefit
   */
  @Override
  public void increment(int me) {
    cells.add(me, 1);
  }

  /**
   * Returns the total.
   *
   * <p>Progress: wait-free, one read per cell. Linearizable here because every delta is +1: each
   * cell only grows and the total goes up one unit at a time, so there is an instant during the
   * call at which the total equals the result; that instant is the linearization point (it exists,
   * but is not a single step of this method). {@code StripedCounter#sum} with mixed deltas has no
   * such point.
   *
   * @return the sum of all cells
   */
  @Override
  public long sum() {
    return cells.sum();
  }

  /** {@inheritDoc} Wait-free, no shared state; no linearization point. */
  @Override
  public String name() {
    return "Striped";
  }
}
