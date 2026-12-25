package handbook.common;

import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Run-time settings read from system properties.
 *
 * <p>{@code -Dhandbook.threads=N} sets the thread count (default {@code max(4,
 * availableProcessors())}). {@code -Dhandbook.seed=N} fixes the random seed so that a failing run
 * can be replayed; the seed in use is printed once per JVM.
 */
public final class Config {
  private static final Object LOCK = new Object();
  private static Long seed;

  private Config() {}

  /** Returns the number of worker threads examples and tests should use. */
  public static int threads() {
    int configured = Integer.getInteger("handbook.threads", 0);
    return configured > 0 ? configured : Math.max(4, Runtime.getRuntime().availableProcessors());
  }

  /** Returns the base seed, choosing and printing it on first use. */
  public static long seed() {
    synchronized (LOCK) {
      if (seed == null) {
        String configured = System.getProperty("handbook.seed");
        seed =
            configured != null
                ? Long.parseLong(configured)
                : ThreadLocalRandom.current().nextLong();
        System.out.println("handbook.seed=" + seed + " (replay with -Dhandbook.seed=" + seed + ")");
      }
      return seed;
    }
  }

  /**
   * Returns a random generator derived from the base seed and a label, so that each use site gets
   * its own reproducible stream.
   *
   * @param label names the use site; the same label always gives the same stream for one seed
   */
  public static Random random(String label) {
    return new Random(seed() * 31 + label.hashCode());
  }
}
