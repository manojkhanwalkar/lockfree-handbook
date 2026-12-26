package handbook.ex08_counters;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * A lock-free counter: read the value, add one, and publish with compare-and-set (CAS). If the CAS
 * fails another thread incremented first, so we read again and retry at once, with no pause. Under
 * heavy contention most attempts fail and the same cache line bounces between cores.
 *
 * <p>Guide: {@code docs/ex08_counters.md}. AMP chapters 5 and 7.
 */
public final class PlainCas implements Counter {
  /** The total. Written only by successful CASes; read by everyone. Atomic: many writers. */
  private final AtomicLong value = new AtomicLong();

  /**
   * Counts failed CAS attempts for the demo. A {@link LongAdder} is itself striped, so counting
   * failures adds little contention to the thing being measured. Written only after a failure.
   */
  private final LongAdder failures = new LongAdder();

  /** Pause point {@code increment.beforeCas}. Final and non-volatile on purpose. */
  private final Hook hook;

  /** Creates a counter at zero with no pause points. */
  public PlainCas() {
    this(Hook.NONE);
  }

  /**
   * Creates a counter at zero that calls {@code hook} at {@code increment.beforeCas}.
   *
   * @param hook the pause points, usually a stall-test gate
   */
  public PlainCas(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Adds one.
   *
   * <p>Progress: lock-free. A CAS fails only because another increment succeeded, so some call
   * always finishes; one unlucky thread may retry forever, and a thread frozen anywhere blocks
   * nobody. Linearization point: the successful CAS.
   *
   * @param me ignored
   */
  @Override
  public void increment(int me) {
    while (true) {
      // Step 1: private copy of the current value. Others may change it from now on.
      long seen = value.get();

      // Test hook: a stall test may freeze us between reading and publishing.
      hook.at("increment.beforeCas");

      // Step 2: publish seen + 1, but only if the value is still what we read.
      // LINEARIZATION POINT: when this CAS succeeds the increment has happened.
      if (value.compareAndSet(seen, seen + 1)) {
        return;
      }

      // The CAS failed: another thread got in first and our copy is stale. Count the failure and
      // go round again with a fresh read, immediately. Nothing was published, so nothing is lost.
      failures.increment();
    }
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

  /**
   * {@inheritDoc}
   *
   * <p>Progress: wait-free, one read of a {@code LongAdder}. Not linearizable while increments run
   * (it sums striped cells one by one); exact once they stop. No linearization point.
   */
  @Override
  public long failedCas() {
    return failures.sum();
  }

  /** {@inheritDoc} Wait-free, no shared state; no linearization point. */
  @Override
  public String name() {
    return "PlainCas";
  }
}
