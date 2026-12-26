package handbook.ex01_progress;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.StallTest;
import handbook.common.Stopwatch;
import handbook.common.Workers;
import handbook.ex01_progress.StablePair.Pair;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntConsumer;

/**
 * Shows the four progress guarantees by freezing one thread inside each structure and asking
 * whether the other threads still finish.
 */
public final class Demo {
  /** Increments each of the three "other" threads does while a victim is frozen. */
  private static final int OTHER_CALLS = 1_000;

  private static final int OTHERS = 3;

  private Demo() {}

  /**
   * Runs all scenarios and exits non-zero if a check fails.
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
   * Runs all scenarios.
   *
   * @return true if every check passed; a failed check is printed and returns false
   */
  static boolean run() {
    return guarded(Demo::runScenarios);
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

  private static void runScenarios() {
    System.out.println("handbook.threads=" + Config.threads() + ", seed " + Config.seed());
    freezeScenario(
        "LockCounter (blocking)", LockCounter::new, "lock.held", Duration.ofMillis(500), false);
    freezeScenario(
        "CasCounter (lock-free)", CasCounter::new, "cas.beforeCas", Duration.ofSeconds(5), true);
    freezeScenario(
        "FetchAddCounter (wait-free)",
        FetchAddCounter::new,
        "fai.beforeAdd",
        Duration.ofSeconds(5),
        true);
    contendedCas();
    obstructionFreeRead();
    System.out.println("OK");
  }

  /**
   * Scenario: freeze one thread at {@code point} inside a counter, then let three other threads do
   * {@value #OTHER_CALLS} increments each. A blocking counter must stall them (we give up after the
   * timeout, then release the victim); a non-blocking one must let them finish while it is frozen.
   */
  private static void freezeScenario(
      String name,
      Function<Hook, Counter> make,
      String point,
      Duration timeout,
      boolean expectFinish) {
    System.out.println("== " + name + ": freeze one thread at " + point + " ==");
    if (!expectFinish) {
      System.out.println(
          "  (expected: blocked threads' stack dumps may follow on stderr; they are the stalled"
              + " others)");
    }
    var gate = new StallTest.Gate(point, 1);
    Counter counter = make.apply(gate);
    // The helper starts the victim on a daemon thread, runs the others, and always releases the
    // victim in a finally block, so even a failed check cannot leave a thread frozen.
    boolean finished =
        StallTest.othersFinish(
            gate,
            1,
            id -> counter.increment(),
            OTHERS,
            id -> {
              for (int i = 0; i < OTHER_CALLS; i++) {
                counter.increment();
              }
            },
            Duration.ofSeconds(10),
            timeout);
    System.out.println(
        "  other threads finished while it was frozen: " + (finished ? "YES" : "NO (stalled)"));
    check(
        finished == expectFinish,
        name + ": expected others to " + (expectFinish ? "finish" : "stall") + " but " + finished);
    // After the release, the victim and (for the blocking case) the stalled others complete, so no
    // increment is lost: 1 for the victim plus every call of every other thread.
    long expected = 1L + (long) OTHERS * OTHER_CALLS;
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (counter.get() != expected && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    System.out.println(
        "  after release: count = " + counter.get() + " (expected " + expected + ")");
    check(counter.get() == expected, name + ": count must be exact after the release");
  }

  /** Scenario: many threads fight over one CAS counter; failed CASes are retries, not losses. */
  private static void contendedCas() {
    int threads = Config.threads();
    int perThread = 100_000;
    System.out.println("== CasCounter under contention: " + threads + " threads ==");
    CasCounter counter = new CasCounter();
    Stopwatch watch = new Stopwatch();
    Workers.run(
        threads,
        Duration.ofSeconds(8),
        id -> {
          for (int i = 0; i < perThread; i++) {
            counter.increment();
          }
        });
    long total = (long) threads * perThread;
    watch.report("cas increments", total);
    System.out.println(
        "  count = " + counter.get() + ", failed CASes (retries) = " + counter.failedCasCount());
    check(counter.get() == total, "every increment must count exactly once");
  }

  /**
   * Scenario: a writer changes the pair between every two collects of one read. The reader makes no
   * progress for as long as that goes on, and finishes the moment the writer stops: that is
   * obstruction-freedom.
   */
  private static void obstructionFreeRead() {
    int rounds = 1_000;
    System.out.println("== StablePair: a writer interferes with every collect ==");
    StablePair[] self = new StablePair[1];
    AtomicInteger comparisons = new AtomicInteger();
    self[0] =
        new StablePair(point -> {
          if (point.equals("pair.betweenCollects")) {
            int n = comparisons.incrementAndGet();
            if (n <= rounds) {
              self[0].write(n); // the adversary writes between this read's two collects
            }
          }
        });
    Pair result = readWithin(self[0], Duration.ofSeconds(10));
    check(result != null, "read must finish once the writer stops, but it is still running");
    System.out.println(
        "  the read retried "
            + rounds
            + " times while writes kept landing, then returned "
            + result
            + " once the writer stopped");
    check(comparisons.get() == rounds + 1, "read should finish on the first quiet round");
    check(result.equals(new Pair(rounds, rounds)), "read must return the last written pair");
  }

  /**
   * Reads on a daemon thread with a deadline, so a progress regression fails instead of hanging.
   *
   * @return the pair, or null if the read had not finished in time
   */
  static Pair readWithin(StablePair pair, Duration limit) {
    AtomicReference<Pair> out = new AtomicReference<>();
    Thread reader = new Thread(() -> out.set(pair.read()), "demo-reader");
    reader.setDaemon(true);
    reader.start();
    try {
      reader.join(limit);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
    return out.get();
  }

  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
