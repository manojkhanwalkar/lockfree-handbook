package handbook.ex01_progress;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A wait-free counter: one atomic fetch-and-add and no retry loop, so every call finishes in a
 * fixed number of its own steps whatever the other threads do. On x86 {@code getAndIncrement} is a
 * single instruction ({@code lock xadd}); some other CPUs implement it as a retry loop, so this is
 * wait-free "where the hardware provides fetch-and-add".
 *
 * <p>Guide: {@code docs/ex01_progress.md}. AMP chapter 3.
 */
public final class FetchAddCounter implements Counter {
  /** The count. Written only by atomic adds, read by everyone. */
  private final AtomicLong value = new AtomicLong();

  /** Pause point {@code fai.beforeAdd}, just before the add. Final and non-volatile. */
  private final Hook hook;

  /** Creates a counter at zero with no pause points. */
  public FetchAddCounter() {
    this(Hook.NONE);
  }

  /**
   * Creates a counter at zero that calls {@code hook} at {@code fai.beforeAdd}.
   *
   * @param hook the pause points, usually a stall-test gate
   */
  public FetchAddCounter(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Adds one and returns the new value.
   *
   * <p>Progress: wait-free where the hardware provides fetch-and-add. The body has no loop and no
   * retry: it takes exactly one atomic step. Linearization point: the fetch-and-add.
   */
  @Override
  public long increment() {
    // Test pause point: a frozen thread has done nothing yet, and there is nothing to wait for.
    hook.at("fai.beforeAdd");
    // LINEARIZATION POINT: the add cannot fail and cannot be undone, so no retry exists.
    return value.getAndIncrement() + 1;
  }

  /**
   * Reads the value.
   *
   * <p>Progress: wait-free, one volatile read. Linearization point: that read.
   */
  @Override
  public long get() {
    return value.get();
  }
}
