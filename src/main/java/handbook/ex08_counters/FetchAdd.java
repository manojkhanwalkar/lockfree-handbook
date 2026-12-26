package handbook.ex08_counters;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A wait-free counter (where the hardware provides fetch-and-add): one {@code getAndIncrement} does
 * the whole job. The hardware makes the add succeed every time, so there is no failed attempt and
 * no retry. All threads still write the same cache line, so it does not scale perfectly.
 *
 * <p>Guide: {@code docs/ex08_counters.md}. AMP chapters 5 and 7.
 */
public final class FetchAdd implements Counter {
  /** The total. Written by every increment; read by everyone. Atomic: many writers. */
  private final AtomicLong value = new AtomicLong();

  /** Pause point {@code increment.beforeAdd}. Final and non-volatile on purpose. */
  private final Hook hook;

  /** Creates a counter at zero with no pause points. */
  public FetchAdd() {
    this(Hook.NONE);
  }

  /**
   * Creates a counter at zero that calls {@code hook} at {@code increment.beforeAdd}.
   *
   * @param hook the pause points, usually a stall-test gate
   */
  public FetchAdd(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Adds one.
   *
   * <p>Progress: wait-free where the hardware provides fetch-and-add: one instruction, no loop, so
   * at most one step per call whatever other threads do. Linearization point: the {@code
   * getAndIncrement}.
   *
   * @param me ignored
   */
  @Override
  public void increment(int me) {
    // Test hook: a stall test may freeze us here; nobody waits for us.
    hook.at("increment.beforeAdd");
    // LINEARIZATION POINT: the add cannot fail, so there is nothing to retry. Note: a hook-based
    // test cannot see a loop placed after the hook; the one-step bound comes from there being none.
    value.getAndIncrement();
  }

  /**
   * Returns the total.
   *
   * <p>Progress: wait-free, one volatile read. Linearization point: that read.
   *
   * @return the current total
   */
  @Override
  public long sum() {
    return value.get();
  }

  /** {@inheritDoc} Wait-free, no shared state; no linearization point. */
  @Override
  public String name() {
    return "FetchAdd";
  }
}
