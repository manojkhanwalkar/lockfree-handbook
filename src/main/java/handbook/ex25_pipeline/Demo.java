package handbook.ex25_pipeline;

import handbook.common.Config;
import handbook.common.StallTest;
import handbook.common.Workers;
import handbook.ex25_pipeline.EventPipeline.Event;
import handbook.ex25_pipeline.EventPipeline.Progress;
import handbook.ex25_pipeline.EventPipeline.Shutdown;
import java.time.Duration;
import java.util.Arrays;
import java.util.function.IntConsumer;

/**
 * Three scenarios. 1: the shutdown pitfall, with the wrong order of "empty" and "done" losing the
 * last event on a fixed schedule and the right order keeping it. 2: a frozen worker stalls its own
 * ring while a producer that sends only to the other worker carries on. 3: the pipeline run, with 4
 * producers, 2 workers and 1 million events of which one in ten is a duplicate; the totals must
 * equal a sequential run.
 */
public final class Demo {
  private static final Duration LIMIT = Duration.ofSeconds(30);

  private Demo() {}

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
    shutdownPitfall();
    frozenWorker();
    fullRun();
    System.out.println("OK");
  }

  /**
   * Freezes the only worker right after a pass that found its ring empty, submits the last event
   * and finishes the producer, then lets the worker go. Returns how many events were accepted.
   */
  static long lastEventRun(Shutdown order) throws InterruptedException {
    var gate = new StallTest.Gate("worker.idle.0", 1);
    var pipeline = new EventPipeline(1, 1, 1, 8, 1, order, gate, null, 0);
    try {
      pipeline.start();
      check(gate.awaitFrozen(Duration.ofSeconds(5)), "the worker never went idle");
      check(pipeline.trySubmit(0, new Event(1, 0)), "the ring should have room");
      pipeline.finish(0);
      gate.release();
      check(pipeline.awaitDrained(Duration.ofSeconds(5)), "the worker did not exit");
      return pipeline.accepted();
    } finally {
      gate.release();
      pipeline.close();
    }
  }

  /** Scenario 1: the same schedule under both orders of the shutdown checks. */
  private static void shutdownPitfall() throws InterruptedException {
    System.out.println("== Scenario 1: look for events first, or read done first ==");
    long wrong = lastEventRun(Shutdown.EMPTY_THEN_DONE);
    long right = lastEventRun(Shutdown.DONE_THEN_EMPTY);
    System.out.println("1 event submitted after the worker's empty check, then done was set");
    System.out.println("empty check, then done flag: " + wrong + " accepted (the event is lost)");
    System.out.println("done flag, then empty check: " + right + " accepted");
    check(wrong == 0, "the wrong order should lose the event");
    check(right == 1, "the right order must keep the event");
  }

  /**
   * Scenario 2: worker 0 freezes mid-event; worker 1's events all go through because the producer
   * sends it only events that worker 1 handles. With the hash routing for every event it would soon
   * wait on worker 0's full ring too.
   */
  private static void frozenWorker() throws InterruptedException {
    System.out.println(
        "== Scenario 2: a frozen worker stalls its rings; a producer that avoids them carries on"
            + " ==");
    var gate = new StallTest.Gate("worker.beforeProcess.0", 1);
    var pipeline = new EventPipeline(1, 2, 1, 4, 1, Shutdown.DONE_THEN_EMPTY, gate, null, 0);
    try {
      pipeline.start();
      long id = 0;
      // The first event for worker 0 freezes it; four more fill its ring of four slots.
      long fed = 0;
      while (fed < 5) {
        if (pipeline.workerFor(id) == 0) {
          check(pipeline.trySubmit(0, new Event(id, 0)), "worker 0's ring filled too early");
          fed++;
          if (fed == 1) {
            check(gate.awaitFrozen(Duration.ofSeconds(5)), "worker 0 never froze");
          }
        }
        id++;
      }
      while (pipeline.workerFor(id) != 0) {
        id++;
      }
      boolean accepted = pipeline.trySubmit(0, new Event(id, 0));
      System.out.println("worker 0 frozen, its ring full: trySubmit returned " + accepted);
      check(!accepted, "a full ring must refuse the event");
      long other = 0;
      long sentToOne = 0;
      // Producer 0 sends worker 1 only events it handles, so it never waits on worker 0's ring.
      // trySubmit with a deadline, so a stalled pipeline fails a check instead of hanging the demo.
      long sendUntil = System.nanoTime() + LIMIT.toNanos();
      Waiter waiter = new Waiter();
      while (sentToOne < 1_000) {
        if (pipeline.workerFor(other + 1_000_000) == 1) {
          Event e = new Event(other + 1_000_000, 0);
          while (!pipeline.trySubmit(0, e)) {
            check(System.nanoTime() < sendUntil, "worker 1's ring stayed full: it is stalled too");
            waiter.await();
          }
          waiter.reset();
          sentToOne++;
        }
        other++;
      }
      long waitedUntil = System.nanoTime() + LIMIT.toNanos();
      while (pipeline.progress().perWorker().get(1) < sentToOne) {
        check(System.nanoTime() < waitedUntil, "worker 1 did not finish its events");
        Thread.onSpinWait();
      }
      System.out.println("worker 1 accepted all " + sentToOne + " of its events meanwhile");
      System.out.println("pipeline progress: " + pipeline.progress());
    } finally {
      gate.release();
      pipeline.close();
    }
  }

  /** Scenario 3: 4 producers, 2 workers, 1 million events, one in ten a duplicate. */
  private static void fullRun() throws InterruptedException {
    var load = new Workload(1_000_000);
    int producers = 4;
    System.out.println("== Scenario 3: " + producers + " producers, 2 workers, 1000000 events ==");
    ReportLines lines = new ReportLines();
    var pipeline =
        new EventPipeline(
            producers,
            2,
            Workload.TYPES,
            4_096,
            EventPipeline.DEFAULT_PUBLISH_EVERY,
            Shutdown.DONE_THEN_EMPTY,
            handbook.common.Hook.NONE,
            lines,
            20);
    try {
      pipeline.start();
      Workers.run(
          producers,
          LIMIT,
          id -> {
            for (long i = id; i < load.events(); i += producers) {
              pipeline.submit(id, load.eventAt(i));
            }
            pipeline.finish(id);
          });
      check(pipeline.awaitDrained(LIMIT), "the workers did not drain");
    } finally {
      pipeline.close();
    }
    long[] expected = load.sequentialCounts();
    long[] actual = pipeline.countsByType();
    System.out.println("accepted " + pipeline.accepted() + " of " + load.events() + " events");
    System.out.println("by type " + Arrays.toString(actual));
    System.out.println("sequential run " + Arrays.toString(expected));
    check(pipeline.accepted() == load.distinct(), "accepted != distinct ids");
    check(Arrays.equals(expected, actual), "counts differ from the sequential run");
    check(lines.nonDecreasing(), "the reporter saw a total go down");
    check(pipeline.progress().total() == load.distinct(), "the final snapshot is short");
  }

  /** Prints the reporter's lines (at most a dozen) and checks that totals never go down. */
  private static final class ReportLines implements java.util.function.Consumer<Progress> {
    private long last = -1;
    private int printed;
    private boolean ok = true;

    @Override
    public void accept(Progress p) {
      // Only the reporter thread calls this, so the fields need no synchronisation; main reads
      // them after close() has joined that thread.
      ok &= p.total() >= last;
      boolean changed = p.total() != last;
      last = p.total();
      if (changed && printed < 12) {
        printed++;
        System.out.println("report: total " + p.total() + " per worker " + p.perWorker());
      }
    }

    boolean nonDecreasing() {
      return ok;
    }
  }
}
