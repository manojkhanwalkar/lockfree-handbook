package handbook.ex08_counters;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.Stopwatch;
import handbook.common.Workers;
import handbook.common.structures.StripedCounter;
import java.time.Duration;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/**
 * Runs the four counters at 1, 2, 4 and max threads, then shows why {@code sum()} is not a
 * snapshot.
 */
public final class Demo {
  /** Increments per thread in the throughput table: enough to see contention, quick to run. */
  private static final int PER_THREAD = 200_000;

  private Demo() {}

  /**
   * Runs both scenarios and exits non-zero if a check fails.
   *
   * @param args ignored
   */
  public static void main(String[] args) {
    finish(run(), System::exit);
  }

  /** Calls {@code exit} with status 1 if the demo failed; does nothing on success. */
  static void finish(boolean ok, IntConsumer exit) {
    if (!ok) {
      exit.accept(1);
    }
  }

  /**
   * Runs both scenarios.
   *
   * @return true if every check passed; a failed check is printed and returns false
   */
  static boolean run() {
    return guarded(() -> {
      throughputTable();
      tornSum();
      System.out.println("OK");
    });
  }

  /** Runs {@code body}; a failed check is printed and reported as false instead of thrown. */
  static boolean guarded(Runnable body) {
    try {
      body.run();
      return true;
    } catch (AssertionError e) {
      System.out.println("FAILED: " + e.getMessage());
      return false;
    }
  }

  /**
   * Scenario 1: every version counts {@code threads * PER_THREAD} increments; the total must be
   * exact once the threads finish. Failed CASes per success show contention directly: it is zero
   * for the versions that never retry, and usually largest for the plain CAS loop.
   */
  private static void throughputTable() {
    int max = Config.threads();
    System.out.println("== Scenario 1: throughput and CAS failures, seed " + Config.seed());
    for (int threads : new TreeSet<>(List.of(1, 2, 4, max))) {
      List<IntFunction<Counter>> versions =
          List.of(n -> new PlainCas(), n -> new BackoffCas(), n -> new FetchAdd(), Striped::new);
      for (IntFunction<Counter> version : versions) {
        Counter counter = version.apply(threads);
        Duration took =
            Workers.run(
                threads,
                Duration.ofSeconds(8),
                id -> {
                  // The worker id doubles as the slot id: unique per thread, 0..threads-1.
                  for (int i = 0; i < PER_THREAD; i++) {
                    counter.increment(id);
                  }
                });
        long expected = (long) threads * PER_THREAD;
        check(counter.sum() == expected, counter.name() + " lost increments: " + counter.sum());
        System.out.printf(
            "  %2d threads  %-10s %s  failed CAS per success: %.3f%n",
            threads,
            counter.name(),
            Stopwatch.format("", expected, took.toNanos()).replace(": ", "").trim(),
            (double) counter.failedCas() / expected);
      }
    }
  }

  /**
   * Scenario 2: {@code sum()} read while an add is running. Two cells hold 1 and 0, so the total is
   * 1 and, because we only <em>move</em> the one unit between cells, the total is 1 before and
   * after the move and is never 0 (it is briefly 2 between the two adds). A hook runs between the
   * sum's two cell reads and moves the unit from cell 1 to cell 0. The sum has already read cell 0
   * (before the move) and now reads cell 1 (after it), so it answers 0: a total the counter never
   * held. Contrast example 4, whose snapshot cannot do this.
   */
  private static void tornSum() {
    System.out.println("== Scenario 2: sum() is not an atomic snapshot ==");
    AtomicBoolean armed = new AtomicBoolean();
    StripedCounter[] holder = new StripedCounter[1];
    Hook hook =
        point -> {
          // Interfere once, right after sum() has read cell 0 and before it reads cell 1.
          if (point.equals("sum.afterCell") && armed.compareAndSet(true, false)) {
            holder[0].add(0, 1); // the unit arrives in cell 0, which sum() already passed...
            holder[0].add(1, -1); // ...and leaves cell 1, which sum() has not read yet.
          }
        };
    StripedCounter counter = new StripedCounter(2, hook);
    holder[0] = counter;
    counter.add(1, 1); // the one unit starts in cell 1
    long quiet = counter.sum();
    System.out.println("  sum with nothing running: " + quiet);
    check(quiet == 1, "a quiet sum must be exact, saw " + quiet);
    armed.set(true);
    long torn = counter.sum();
    System.out.println(
        "  sum while the unit moves between cells: "
            + torn
            + " (the total was 1 before and after, never 0)");
    check(torn == 0, "expected the torn value 0, saw " + torn);
    long after = counter.sum();
    System.out.println("  sum after the move finished: " + after);
    check(after == 1, "a quiet sum must be exact again, saw " + after);
  }

  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
