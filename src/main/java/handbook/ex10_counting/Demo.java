package handbook.ex10_counting;

import handbook.common.Config;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

/**
 * Shows how a counting network spreads tokens over its output wires, then shows that it is not
 * linearizable: on a width-2 network a later call returns a smaller ticket than an earlier call
 * that had already finished.
 *
 * <p>Run: {@code java -cp target/classes handbook.ex10_counting.Demo}. Exits non-zero if a check
 * fails.
 */
public final class Demo {
  private static final int WIDTH = 8;
  private static final int PER_THREAD = 10_001;
  private static final Duration LIMIT = Duration.ofSeconds(8);

  private Demo() {}

  /**
   * Runs the demo.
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
   * @return true if every check passed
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

  /** Throws if {@code ok} is false, so {@link #guarded} can report it. */
  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static void runScenarios() {
    int threads = Math.max(4, Config.threads());
    System.out.println("handbook.threads=" + threads + ", seed " + Config.seed());
    distribution(threads);
    notLinearizable();
    System.out.println("OK");
  }

  /**
   * Scenario 1: many threads enter on random input wires. At rest the wire counts differ by at most
   * one and decrease from wire 0 upward (the step property), although no thread coordinated.
   */
  private static void distribution(int threads) {
    System.out.println("== Output distribution, width " + WIDTH + " ==");
    NetworkCounter counter = new NetworkCounter(WIDTH);
    long seed = Config.seed();
    Workers.run(
        threads,
        LIMIT,
        id -> {
          Random random = Config.random(seed, id);
          // Thread 0 sends three extra tokens so the total is not a multiple of the width.
          for (int i = 0; i < PER_THREAD + (id == 0 ? 3 : 0); i++) {
            counter.next(random.nextInt(WIDTH));
          }
        });
    long total = (long) threads * PER_THREAD + 3;
    StringBuilder line = new StringBuilder();
    long sum = 0;
    boolean step = true;
    for (int wire = 0; wire < WIDTH; wire++) {
      long count = counter.exitCount(wire);
      sum += count;
      line.append(wire).append(':').append(count).append(' ');
      // At rest the base share is total / WIDTH; the first (total % WIDTH) wires get one more.
      step &= count == total / WIDTH + (wire < total % WIDTH ? 1 : 0);
    }
    System.out.println(total + " tokens, tokens per wire: " + line.toString().trim());
    check(sum == total, "tokens lost: " + sum);
    check(step, "the wire counts do not have the step property");
  }

  /**
   * The body of the helper thread: B then C, each result stored in {@code out}. Any failure is
   * stored in {@code failure[0]} so the caller can name the real cause after the join.
   */
  static Runnable followUpCalls(NetworkCounter counter, long[] out, Throwable[] failure) {
    return () -> {
      try {
        out[0] = counter.next(1);
        out[1] = counter.next(0);
      } catch (Throwable t) {
        failure[0] = t;
      }
    };
  }

  /**
   * Scenario 2: width 2. A takes wire 0 and is frozen before its counter. B takes wire 1 and
   * returns 1. C starts after B returned, takes wire 0 and returns 0. B finished before C began,
   * yet B's ticket is larger, so no order of one-at-a-time calls explains this run.
   */
  static void notLinearizable() {
    System.out.println("== Not linearizable, width 2 ==");
    StallTest.Gate gate = new StallTest.Gate("network.beforeOutputCounter", 1);
    NetworkCounter counter = new NetworkCounter(2, gate);
    AtomicLong a = new AtomicLong(-1);
    Throwable[] failure = new Throwable[1];
    Thread threadA =
        new Thread(
            () -> {
              try {
                a.set(counter.next(0));
              } catch (Throwable t) {
                failure[0] = t;
              }
            },
            "A");
    threadA.setDaemon(true);
    threadA.start();
    try {
      check(gate.awaitFrozen(LIMIT), "A never reached the output counter");
      // Only one thread may freeze (maxFrozen 1), so B and C pass the hook. They run on a helper
      // thread so that a regression that blocks them fails the check below instead of hanging.
      long[] bc = {-1, -1};
      Throwable[] helperFailure = new Throwable[1];
      Thread helper = new Thread(followUpCalls(counter, bc, helperFailure), "B-then-C");
      helper.setDaemon(true);
      helper.start();
      helper.join(LIMIT.toMillis());
      check(!helper.isAlive(), "B and C were blocked by the frozen A");
      check(helperFailure[0] == null, "B or C failed: " + helperFailure[0]);
      long b = bc[0];
      long c = bc[1];
      System.out.println("A is frozen on wire 0; B finishes on wire 1 and returns " + b);
      System.out.println("C starts after B returned, uses wire 0 and returns " + c);
      check(b == 1, "B should return 1, got " + b);
      check(c == 0, "C should return 0, got " + c);
      check(c < b, "a later call must have the smaller ticket");
      gate.release();
      threadA.join(LIMIT.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    } finally {
      // Always release A, even when a check failed, so no thread stays frozen.
      gate.release();
    }
    check(!threadA.isAlive(), "A did not finish after release");
    check(failure[0] == null, "A failed: " + failure[0]);
    System.out.println("A is released and returns " + a.get() + ": tickets are still unique");
    check(a.get() == 2, "A should return 2, got " + a.get());
  }
}
