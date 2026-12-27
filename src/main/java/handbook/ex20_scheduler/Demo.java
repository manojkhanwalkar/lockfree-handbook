package handbook.ex20_scheduler;

import handbook.common.Config;
import handbook.common.StallTest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

/**
 * Four scenarios on a {@link StealingPool}. 1: a parallel merge sort of one million integers,
 * checked against the JDK's sequential sort. 2: N-Queens for N = 10 (724 solutions). 3: a task that
 * throws; the exception reaches the caller and the pool keeps working. 4: the termination pitfall,
 * forced with a pause point on a pool that releases a unit before it counts the next one. The demo
 * prints tasks run and stolen per worker, and no timings.
 */
public final class Demo {
  private Demo() {}

  private static final Duration LIMIT = Duration.ofSeconds(30);

  /**
   * Runs the demo; exits with status 1 if a check failed.
   *
   * @param args ignored
   * @throws InterruptedException if interrupted while waiting for a thread
   */
  public static void main(String[] args) throws InterruptedException {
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
   * @throws InterruptedException if interrupted while waiting for a thread
   */
  static boolean run() throws InterruptedException {
    return guarded(Demo::runScenarios);
  }

  /** Runs {@code body}; a failed check is printed and reported as false instead of thrown. */
  static boolean guarded(Steps body) throws InterruptedException {
    try {
      body.run();
      return true;
    } catch (AssertionError e) {
      System.out.println("FAILED: " + e.getMessage());
      return false;
    }
  }

  /** Scenario steps; they may wait, so they may be interrupted. */
  @FunctionalInterface
  interface Steps {
    void run() throws InterruptedException;
  }

  /** Throws if {@code ok} is false, so {@link #guarded} can report it. */
  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static void runScenarios() throws InterruptedException {
    System.out.println("handbook.threads=" + Config.threads() + ", seed " + Config.seed());
    try {
      // A fresh pool per scenario, so the per-worker counters belong to that scenario alone.
      try (var pool = new StealingPool(Config.threads())) {
        sort(pool);
      }
      try (var pool = new StealingPool(Config.threads())) {
        queens(pool);
      }
      try (var pool = new StealingPool(Config.threads())) {
        failure(pool);
      }
    } catch (TimeoutException e) {
      throw new AssertionError("a run timed out: " + e.getMessage(), e);
    }
    pitfall();
    System.out.println("OK");
  }

  /** Scenario 1: merge sort of a million integers; the result must equal the sequential sort. */
  private static void sort(StealingPool pool) throws InterruptedException, TimeoutException {
    System.out.println("== Scenario 1: parallel merge sort of 1,000,000 integers ==");
    Random random = Config.random("demo-sort");
    int[] data = new int[1_000_000];
    for (int i = 0; i < data.length; i++) {
      data[i] = random.nextInt();
    }
    int[] expected = data.clone();
    Arrays.sort(expected);
    Workloads.parallelSort(pool, data, LIMIT);
    check(Arrays.equals(data, expected), "the parallel sort differs from the sequential sort");
    System.out.println("sorted; identical to Arrays.sort");
    printStats(pool);
  }

  /** Scenario 2: N-Queens, N = 10; one task per free column in the first rows. */
  private static void queens(StealingPool pool) throws InterruptedException, TimeoutException {
    System.out.println("== Scenario 2: N-Queens, N = 10 ==");
    long solutions = Workloads.queens(pool, 10, LIMIT);
    System.out.println("solutions: " + solutions);
    check(solutions == 724, "10 queens have 724 solutions, got " + solutions);
    printStats(pool);
  }

  /** Scenario 3: a failing task reaches the caller; the pool is not stuck and runs on. */
  private static void failure(StealingPool pool) throws InterruptedException, TimeoutException {
    System.out.println("== Scenario 3: a task that throws ==");
    Task bad =
        new Task() {
          @Override
          protected void compute(Forker forker) {
            for (int i = 0; i < 100; i++) {
              forker.fork(
                  new Task() {
                    @Override
                    protected void compute(Forker f) {
                      throw new IllegalArgumentException("boom from a child");
                    }
                  });
            }
          }
        };
    try {
      pool.invoke(bad, LIMIT);
      check(false, "the failure did not reach the caller");
    } catch (CompletionException e) {
      System.out.println("the caller got: " + e.getCause());
      check(e.getCause() instanceof IllegalArgumentException, "wrong cause: " + e.getCause());
    }
    check(Workloads.queens(pool, 8, LIMIT) == 92, "the pool must keep working");
    System.out.println("the pool still works: 8 queens have 92 solutions");
  }

  /** What the pitfall demo observed at the moment the worker was frozen. */
  record PitfallResult(
      long countAtGap, boolean callerReturnedEarly, boolean continuationRanBeforeReturn) {}

  /** Scenario 4: the same run with the right and with the wrong release order. */
  private static void pitfall() throws InterruptedException {
    System.out.println("== Scenario 4: count before you release, or the count touches zero ==");
    PitfallResult right = pitfall(false);
    System.out.println(
        "count first, release second: outstanding units at the gap = "
            + right.countAtGap()
            + "; invoke returned early: "
            + right.callerReturnedEarly());
    check(right.countAtGap() == 2, "the right order keeps the count above zero");
    check(!right.callerReturnedEarly(), "invoke must wait for the continuation");
    check(right.continuationRanBeforeReturn(), "the continuation must run before invoke returns");
    PitfallResult wrong = pitfall(true);
    System.out.println(
        "release first, count second: outstanding units at the gap = "
            + wrong.countAtGap()
            + "; invoke returned early: "
            + wrong.callerReturnedEarly()
            + "; continuation had run: "
            + wrong.continuationRanBeforeReturn());
    check(wrong.countAtGap() == 0, "the wrong order must touch zero");
    check(wrong.callerReturnedEarly(), "the wrong order must let invoke return too early");
    check(!wrong.continuationRanBeforeReturn(), "the continuation must not have run yet");
  }

  /**
   * Runs a root that forks two leaves, on a one-worker pool whose worker is frozen at {@code
   * pool.finish.between}: the moment the last child has brought the parent's count to zero and the
   * parent's continuation is being scheduled. Everything else is forced by that one worker, so the
   * result does not depend on luck.
   */
  static PitfallResult pitfall(boolean brokenOrder) throws InterruptedException {
    var gate = new StallTest.Gate("pool.finish.between", 1);
    var continuationRan = new AtomicBoolean();
    var ranBeforeReturn = new AtomicBoolean();
    var failure = new AtomicReference<Throwable>();
    Task root =
        new Task() {
          @Override
          protected void compute(Forker forker) {
            for (int i = 0; i < 2; i++) {
              forker.fork(
                  new Task() {
                    @Override
                    protected void compute(Forker f) {}
                  });
            }
          }

          @Override
          protected void onChildrenDone() {
            continuationRan.set(true);
          }
        };
    try (var pool = new StealingPool(1, 64, gate, brokenOrder, 16)) {
      Thread caller =
          new Thread(
              () -> {
                try {
                  pool.invoke(root, LIMIT);
                  ranBeforeReturn.set(continuationRan.get());
                } catch (Throwable t) {
                  failure.set(t);
                }
              },
              "pitfall-caller");
      caller.setDaemon(true);
      caller.start();
      try {
        check(gate.awaitFrozen(Duration.ofSeconds(5)), "the worker did not reach the gap");
        final long atGap = root.run.detector.outstanding();
        // With the wrong order the count is zero, so the caller returns while the worker is still
        // frozen. With the right order it cannot return, so there is nothing to wait for.
        if (brokenOrder) {
          caller.join(5_000);
        }
        final boolean early = !caller.isAlive();
        gate.release();
        caller.join(5_000);
        check(!caller.isAlive(), "the caller did not finish");
        check(failure.get() == null, "the run failed: " + failure.get());
        return new PitfallResult(atGap, early, ranBeforeReturn.get());
      } finally {
        gate.release();
      }
    }
  }

  private static void printStats(StealingPool pool) {
    long run = 0;
    long stolen = 0;
    for (StealingPool.WorkerStats s : pool.stats()) {
      System.out.println(
          "  worker "
              + s.worker()
              + ": tasks run "
              + s.unitsRun()
              + ", stolen "
              + s.unitsStolen()
              + ", lost steals "
              + s.stealsAborted());
      run += s.unitsRun();
      stolen += s.unitsStolen();
    }
    System.out.println("  total: tasks run " + run + ", stolen " + stolen);
  }
}
