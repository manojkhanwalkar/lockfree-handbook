package handbook.common;

import java.util.Locale;

/** Prints throughput, always labelled as indicative only. */
public final class Stopwatch {
  private final long start = System.nanoTime();

  /**
   * Formats a throughput line without printing it.
   *
   * @param label printed at the start of the line
   * @param operations how many operations were done
   * @param nanos how long they took, in nanoseconds; values below 1 count as 1
   * @return the line, with the rate in operations per second
   */
  public static String format(String label, long operations, long nanos) {
    double perSecond = operations * 1e9 / Math.max(1, nanos);
    return String.format(
        Locale.ROOT, "%s: %,.0f ops/s (indicative only, not a benchmark)", label, perSecond);
  }

  /**
   * Prints the throughput of {@code operations} done since this stopwatch was created.
   *
   * @param label printed at the start of the line
   * @param operations how many operations were done
   */
  public void report(String label, long operations) {
    System.out.println(format(label, operations, System.nanoTime() - start));
  }
}
