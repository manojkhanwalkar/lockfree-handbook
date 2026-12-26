package handbook.ex01_progress;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * A lock-free counter: read the value, add one privately, and publish with one compare-and-set
 * (CAS). A failed CAS means another thread's increment got in first, so we read again and retry.
 * Nobody waits for anybody: a thread frozen before its CAS holds nothing.
 *
 * <p>Guide: {@code docs/ex01_progress.md}. AMP chapter 3.
 */
public final class CasCounter implements Counter {
  /**
   * The count. Written only by successful CASes, read by everyone; atomic as many threads write.
   */
  private final AtomicLong value = new AtomicLong();

  /**
   * How many CASes have failed, for the demo and tests. Statistics only; never read by the
   * algorithm.
   */
  private final LongAdder failedCas = new LongAdder();

  /** Pause point {@code cas.beforeCas}, between the read and the CAS. Final and non-volatile. */
  private final Hook hook;

  /** Creates a counter at zero with no pause points. */
  public CasCounter() {
    this(Hook.NONE);
  }

  /**
   * Creates a counter at zero that calls {@code hook} at {@code cas.beforeCas}.
   *
   * @param hook the pause points, usually a stall-test gate
   */
  public CasCounter(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Adds one and returns the new value.
   *
   * <p>Progress: lock-free. A CAS fails only because another increment succeeded, so some thread
   * always finishes, though one unlucky thread may retry forever. A frozen thread blocks nobody.
   * Linearization point: the successful CAS.
   */
  @Override
  public long increment() {
    while (true) {
      // Step 1: take a private copy. Other threads may change the value from now on.
      long seen = value.get();
      // Step 2: compute the new value. Nothing is visible to others yet.
      long updated = seen + 1;
      // Test pause point: a thread frozen here has published nothing and holds nothing.
      hook.at("cas.beforeCas");
      // Step 3: publish only if the value is still what we saw.
      // LINEARIZATION POINT: when this CAS succeeds, the increment has happened.
      if (value.compareAndSet(seen, updated)) {
        return updated;
      }
      // The CAS failed: another thread incremented first, so our copy is stale and no update is
      // lost. Count it, hint to the CPU that we are spinning, and go round with a fresh read.
      failedCas.increment();
      Thread.onSpinWait();
    }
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

  /**
   * Returns how many CAS attempts have failed (retries) since creation. Statistics only.
   *
   * <p>Progress: wait-free. Linearization point: the sum is a snapshot, not atomic with updates.
   *
   * @return the number of failed CASes so far
   */
  public long failedCasCount() {
    return failedCas.sum();
  }
}
