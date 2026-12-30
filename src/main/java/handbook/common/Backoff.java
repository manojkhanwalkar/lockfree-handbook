package handbook.common;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;

/**
 * Bounded exponential backoff with random jitter.
 *
 * <p>After a failed CAS, retrying at once makes every contender collide again. Backing off for a
 * random time that doubles on each failure spreads them out. Short waits spin with {@link
 * Thread#onSpinWait()}; once the limit is reached the thread parks briefly so a crowd of contenders
 * does not burn every core. One instance belongs to one thread.
 */
public final class Backoff {
  private final int minSpins;
  private final int maxSpins;
  private int limit;

  /**
   * Creates a backoff policy.
   *
   * @param minSpins the first limit, in spin iterations
   * @param maxSpins the cap on the limit
   */
  public Backoff(int minSpins, int maxSpins) {
    if (minSpins <= 0 || maxSpins < minSpins) {
      throw new IllegalArgumentException("need 0 < minSpins <= maxSpins");
    }
    this.minSpins = minSpins;
    this.maxSpins = maxSpins;
    this.limit = minSpins;
  }

  /** Creates a policy with defaults that suit a short CAS loop (16 to 4096 spins). */
  public Backoff() {
    this(16, 4096);
  }

  /** Waits for a random time up to the current limit, then doubles the limit (up to the cap). */
  public void backoff() {
    int spins = ThreadLocalRandom.current().nextInt(limit) + 1;
    for (int i = 0; i < spins; i++) {
      Thread.onSpinWait();
    }
    if (limit >= maxSpins) {
      // At the cap, spinning is wasteful: yield the CPU for a moment instead.
      LockSupport.parkNanos(ThreadLocalRandom.current().nextLong(1_000, 50_000));
    } else {
      limit = next(limit, maxSpins);
    }
  }

  /**
   * The limit after {@code limit}: doubled in long, so that it cannot overflow, up to the cap.
   *
   * @param limit the current limit, in spin iterations
   * @param maxSpins the cap on the limit
   * @return the new limit
   */
  static int next(int limit, int maxSpins) {
    return (int) Math.min(maxSpins, 2L * limit);
  }

  /**
   * Returns the current limit; useful in tests.
   *
   * @return the current limit, in spin iterations
   */
  public int limit() {
    return limit;
  }

  /** Resets the limit after a success. */
  public void reset() {
    limit = minSpins;
  }
}
