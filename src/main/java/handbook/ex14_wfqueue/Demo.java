package handbook.ex14_wfqueue;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.IntConsumer;

/**
 * Two scenarios. 1: a thread freezes right after announcing an enqueue, so it never links its own
 * node; another thread's enqueue completes that call first. 2: a concurrent run in which nothing
 * may be lost or duplicated and the largest number of helping steps of one call is printed.
 */
public final class Demo {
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
    frozenEnqueuer();
    concurrentRun();
    System.out.println("OK");
  }

  /** Scenario 1: freeze thread 0 after it announces; thread 1 completes thread 0's call. */
  private static void frozenEnqueuer() throws InterruptedException {
    System.out.println("== Scenario 1: an enqueuer freezes right after announcing ==");
    var gate = new StallTest.Gate("wfq.afterPublish", 1);
    var queue = new WaitFreeQueue<String>(2, gate);
    Throwable[] failure = new Throwable[1];
    Thread victim =
        new Thread(
            () -> {
              try {
                queue.enqueue(0, "frozen");
              } catch (Throwable t) {
                failure[0] = t;
              }
            },
            "victim");
    victim.setDaemon(true);
    victim.start();
    try {
      check(gate.awaitFrozen(Duration.ofSeconds(5)), "victim did not reach the hook");
      System.out.println(
          "thread 0 announced enqueue(frozen) and froze; pending=" + queue.isPending(0));
      check(queue.isPending(0), "the frozen call must still be pending");

      // Thread 1 announces a later call. Its ticket is larger, so it must finish thread 0's call
      // before it returns; it helps thread 0 first only because id 0 < 1 (help scans in id order).
      queue.enqueue(1, "helper");
      System.out.println(
          "thread 1 enqueued helper; thread 0's call pending="
              + queue.isPending(0)
              + ", steps used by thread 1="
              + queue.lastSteps(1));
      check(!queue.isPending(0), "thread 1 should have completed thread 0's call");
    } finally {
      gate.release();
    }
    victim.join(5_000);
    check(!victim.isAlive(), "victim did not finish after release");
    check(failure[0] == null, "victim failed: " + failure[0]);
    String first = queue.dequeue(1);
    String second = queue.dequeue(1);
    System.out.println("dequeued in order: " + first + ", " + second);
    check("frozen".equals(first) && "helper".equals(second), "FIFO order broken");
    check(queue.dequeue(1) == null, "queue should be empty");
  }

  /** Scenario 2: every thread enqueues and dequeues; nothing may be lost or duplicated. */
  private static void concurrentRun() {
    int threads = Config.threads();
    int perThread = 20_000;
    System.out.println("== Scenario 2: " + threads + " threads, " + perThread + " items each ==");
    var queue = new WaitFreeQueue<Integer>(threads);
    var conservation = new Conservation<Integer>();
    var taken = new ConcurrentLinkedQueue<Integer>();
    var most = new java.util.concurrent.atomic.AtomicInteger();
    Workers.run(
        threads,
        Duration.ofSeconds(8),
        id -> {
          for (int i = 0; i < perThread; i++) {
            int item = id * perThread + i;
            conservation.in(item);
            queue.enqueue(id, item);
            int enqueueSteps = queue.lastSteps(id);
            Integer got = queue.dequeue(id);
            most.accumulateAndGet(Math.max(enqueueSteps, queue.lastSteps(id)), Math::max);
            if (got != null) {
              conservation.out(got);
              taken.add(got);
            }
          }
        });
    List<Integer> leftover = new ArrayList<>();
    for (Integer got = queue.dequeue(0); got != null; got = queue.dequeue(0)) {
      leftover.add(got);
    }
    conservation.check(leftover);
    System.out.println(
        "taken "
            + taken.size()
            + ", left "
            + leftover.size()
            + ", none lost or duplicated; most helping steps in one call: "
            + most.get());
  }
}
