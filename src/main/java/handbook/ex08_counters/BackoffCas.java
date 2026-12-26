package handbook.ex08_counters;

import handbook.common.Backoff;
import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * The same CAS loop as {@link PlainCas}, but a thread that loses a race waits a random, growing
 * time before it tries again. The waiting spreads the contenders out, so fewer CASes fail and the
 * cache line moves between cores less often. It is still only lock-free.
 *
 * <p>Guide: {@code docs/ex08_counters.md}. AMP chapters 5 and 7.
 */
public final class BackoffCas implements Counter {
  /** The total. Written only by successful CASes; read by everyone. Atomic: many writers. */
  private final AtomicLong value = new AtomicLong();

  /** Failed CAS attempts, counted for the demo (striped, so cheap). Written only after failure. */
  private final LongAdder failures = new LongAdder();

  /** Pause point {@code increment.beforeCas}. Final and non-volatile on purpose. */
  private final Hook hook;

  /** Creates a counter at zero with no pause points. */
  public BackoffCas() {
    this(Hook.NONE);
  }

  /**
   * Creates a counter at zero that calls {@code hook} at {@code increment.beforeCas}.
   *
   * @param hook the pause points, usually a stall-test gate
   */
  public BackoffCas(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Adds one.
   *
   * <p>Progress: lock-free, for the same reason as {@link PlainCas#increment}: a failed CAS means
   * another increment succeeded. The backoff is bounded and uses no lock, so it cannot stop anyone
   * else. Linearization point: the successful CAS.
   *
   * @param me ignored
   */
  @Override
  public void increment(int me) {
    Backoff backoff = null; // created only after a loss, so the uncontended path allocates nothing
    while (true) {
      // Step 1: private copy of the current value.
      long seen = value.get();

      // Test hook: a stall test may freeze us between reading and publishing.
      hook.at("increment.beforeCas");

      // Step 2: publish seen + 1 only if the value is unchanged since step 1.
      // LINEARIZATION POINT: when this CAS succeeds the increment has happened.
      if (value.compareAndSet(seen, seen + 1)) {
        return;
      }

      // The CAS failed: someone else incremented first. Count it, then wait a random, growing
      // time so the losers do not all collide again, and retry from a fresh read.
      failures.increment();
      if (backoff == null) {
        backoff = new Backoff();
      }
      backoff.backoff();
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
    return "BackoffCas";
  }
}
