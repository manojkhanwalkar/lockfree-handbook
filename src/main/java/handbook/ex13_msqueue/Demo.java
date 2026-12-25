package handbook.ex13_msqueue;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Shows the Michael-Scott queue's helping step. Scenario 1: one enqueuer is frozen right after
 * linking its node, so {@code tail} lags; another thread's enqueue repairs it and finishes.
 * Scenario 2: a concurrent run in which nothing may be lost or duplicated. Exits non-zero if a
 * check fails.
 */
public final class Demo {
  private Demo() {}

  /**
   * Runs the demo.
   *
   * @param args ignored
   * @throws Exception if a scenario fails
   */
  public static void main(String[] args) throws Exception {
    System.out.println("Seed " + Config.seed() + " (replay with -Dhandbook.seed)");
    frozenEnqueuer();
    concurrentRun();
    System.out.println("All checks passed.");
  }

  /** Freezes an enqueuer after its link CAS and shows another thread repairing tail. */
  private static void frozenEnqueuer() throws Exception {
    System.out.println("== Scenario 1: an enqueuer freezes after linking ==");
    var gate = new StallTest.Gate("enq.afterLink", 1);
    var queue = new MichaelScottQueue<String>(gate);
    Thread victim = new Thread(() -> queue.enqueue("frozen"), "victim");
    victim.setDaemon(true);
    victim.start();
    try {
      // The victim has linked its node but not moved tail, so tail must be lagging.
      check(gate.awaitFrozen(Duration.ofSeconds(5)), "victim did not reach the hook");
      System.out.println("victim frozen after linking; tail lagging = " + queue.isTailLagging());
      check(queue.isTailLagging(), "tail should lag while the enqueuer is frozen");

      // Another enqueue must find the lag, help, and finish despite the frozen thread.
      queue.enqueue("helper");
      System.out.println("helper enqueued; tail lagging = " + queue.isTailLagging());
      check(!queue.isTailLagging(), "helper should have repaired tail");

      gate.release();
      victim.join(5_000);
      check(!victim.isAlive(), "victim did not finish after release");
      String first = queue.dequeue();
      String second = queue.dequeue();
      System.out.println("dequeued in order: " + first + ", " + second);
      check("frozen".equals(first) && "helper".equals(second), "FIFO order broken");
      check(queue.dequeue() == null, "queue should be empty");
    } finally {
      gate.release();
    }
  }

  /** Many producers and consumers; every item must come out exactly once. */
  private static void concurrentRun() {
    System.out.println("== Scenario 2: concurrent producers and consumers ==");
    int threads = Config.threads();
    int perThread = 20_000;
    var queue = new MichaelScottQueue<Integer>();
    var conservation = new Conservation<Integer>();
    var taken = new ConcurrentLinkedQueue<Integer>();
    Workers.run(
        threads,
        Duration.ofSeconds(8),
        id -> {
          for (int i = 0; i < perThread; i++) {
            int item = id * perThread + i;
            conservation.in(item);
            queue.enqueue(item);
            Integer got = queue.dequeue();
            if (got != null) {
              conservation.out(got);
              taken.add(got);
            }
          }
        });
    List<Integer> leftover = new ArrayList<>();
    for (Integer got = queue.dequeue(); got != null; got = queue.dequeue()) {
      leftover.add(got);
    }
    conservation.check(leftover);
    System.out.println(
        threads
            + " threads, "
            + threads * perThread
            + " items: taken "
            + taken.size()
            + ", left "
            + leftover.size()
            + ", none lost or duplicated");
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new IllegalStateException("Check failed: " + message);
    }
  }
}
