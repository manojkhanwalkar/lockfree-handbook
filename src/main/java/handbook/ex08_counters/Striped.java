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
   * <p>Progress: wait-free, one read per cell. Linearization point: none in general; the result is
   * exact only if no increment overlaps the call. With increments of +1 only, it still lies between
   * the totals at the start and the end of the call (see {@link StripedCounter#sum}).
   *
   * @return the sum of all cells
   */
  @Override
  public long sum() {
    return cells.sum();
  }

  @Override
  public String name() {
    return "Striped";
  }
}
