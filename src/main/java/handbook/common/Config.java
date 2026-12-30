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

  /**
   * Returns the number of worker threads examples and tests should use.
   *
   * @return {@code -Dhandbook.threads} if it is a positive number, else the number of processors
   *     but at least 4
   */
  public static int threads() {
    int configured = Integer.getInteger("handbook.threads", 0);
    return configured > 0 ? configured : Math.max(4, Runtime.getRuntime().availableProcessors());
  }

  /**
   * Returns the base seed, choosing and printing it on first use.
   *
   * @return {@code -Dhandbook.seed} if set, else a random number; the same on every later call
   * @throws NumberFormatException if {@code -Dhandbook.seed} is set but is not a {@code long}
   */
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
   * @return a new generator, positioned at the start of that stream
   */
  public static Random random(String label) {
    return new Random(mix(seed() * 31 + label.hashCode()));
  }

  /**
   * Returns the random generator of one thread of a run: each {@code thread} of the same {@code
   * seed} gets its own reproducible stream, unrelated to its neighbours'.
   *
   * @param seed the run's seed, itself derived from {@link #seed()} so that a run can be replayed
   * @param thread the thread's index
   * @return a new generator for that thread
   */
  public static Random random(long seed, int thread) {
    return new Random(mix(seed + thread));
  }

  /**
   * Scrambles a seed so that neighbouring seeds give unrelated streams (the finaliser of {@code
   * SplittableRandom}). Without it {@code new Random(s)} and {@code new Random(s + 1)} start almost
   * alike: their first {@code nextBoolean()} is nearly always the same, so "random" threads would
   * all begin with the same kind of operation.
   */
  private static long mix(long z) {
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }
}
