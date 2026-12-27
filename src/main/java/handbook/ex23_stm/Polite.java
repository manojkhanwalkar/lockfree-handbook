package handbook.ex23_stm;

import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntConsumer;

/**
 * Waits a random, growing time up to {@code maxWaits} times so the rival can finish, then aborts
 * it. The bounded patience keeps the transaction obstruction-free (a frozen rival is aborted after
 * a bounded wait); the randomness makes it unlikely that two rivals keep colliding in lockstep. It
 * makes livelock unlikely, not impossible.
 *
 * <p>The default waiter spins for a random number of iterations (at most about 4,000) with {@code
 * Thread.onSpinWait()}. It never blocks and never touches the interrupt flag, so a set flag is left
 * set for the caller.
 */
public final class Polite implements ContentionManager {
  /** Default patience: waits before aborting a rival. */
  public static final int DEFAULT_MAX_WAITS = 4;

  private final int maxWaits;
  private final IntConsumer waiter;

  /** Creates a manager with the default patience and a randomised spin. */
  public Polite() {
    this(DEFAULT_MAX_WAITS, Polite::randomSpin);
  }

  /**
   * Creates a manager.
   *
   * @param maxWaits how many times to wait before aborting the rival; 0 behaves like {@link
   *     Aggressive}
   * @param waiter called with the attempt number instead of waiting; tests pass a recorder
   * @throws IllegalArgumentException if {@code maxWaits} is negative
   */
  public Polite(int maxWaits, IntConsumer waiter) {
    if (maxWaits < 0) {
      throw new IllegalArgumentException("maxWaits must not be negative: " + maxWaits);
    }
    this.maxWaits = maxWaits;
    this.waiter = Objects.requireNonNull(waiter, "waiter");
  }

  private static void randomSpin(int attempt) {
    // The cap (2^12 iterations, tens of microseconds) keeps every wait short after many attempts.
    long bound = 1L << Math.min(attempt + 4, 12);
    long spins = ThreadLocalRandom.current().nextLong(1, bound + 1);
    for (long i = 0; i < spins; i++) {
      Thread.onSpinWait();
    }
  }

  @Override
  public boolean abortOther(Transaction me, Transaction other, int attempt) {
    if (attempt < maxWaits) {
      waiter.accept(attempt);
      return false;
    }
    return true;
  }

  @Override
  public void beforeRetry(int attempt) {
    waiter.accept(attempt);
  }
}
