package handbook.ex06_universal_lf;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

/**
 * Turns an {@link java.util.ArrayDeque} and a {@link java.util.TreeMap} into concurrent objects
 * with no extra code, then freezes a thread right after it placed its operation in the log.
 * Scenario 1 checks that no queue item is lost or duplicated under load. Scenario 2 checks that
 * every key written concurrently to the map is present, in order. Scenario 3 shows that a frozen
 * thread's operation is already in the log (others see its effect) and that the others finish.
 */
public final class Demo {
  private static final Duration TIMEOUT = Duration.ofSeconds(8);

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

  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("Check failed: " + message);
    }
  }

  private static void runScenarios() {
    System.out.println("handbook.threads=" + Config.threads() + ", seed " + Config.seed());
    queueUnderLoad();
    mapUnderLoad();
    frozenAfterDecide();
    System.out.println("OK");
  }

  /** Scenario 1: every item enqueued comes out exactly once, whatever the interleaving. */
  private static void queueUnderLoad() {
    System.out.println("== Scenario 1: an ArrayDeque used by many threads ==");
    int threads = Config.threads();
    int perThread = 5_000;
    var queue = new UniversalQueue<Integer>();
    var conservation = new Conservation<Integer>();
    var taken = new ConcurrentLinkedQueue<Integer>();
    Workers.run(
        threads,
        TIMEOUT,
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

  /** Scenario 2: a TreeMap shared by threads that each write their own keys. */
  private static void mapUnderLoad() {
    System.out.println("== Scenario 2: a TreeMap used by many threads ==");
    int threads = Config.threads();
    int perThread = 500;
    var map = new UniversalMap<Integer, Integer>();
    Workers.run(
        threads,
        TIMEOUT,
        id -> {
          for (int i = 0; i < perThread; i++) {
            map.put(i * threads + id, id);
          }
        });
    List<Integer> keys = map.keys();
    boolean inOrder = true;
    for (int i = 0; i < keys.size(); i++) {
      inOrder &= keys.get(i) == i;
    }
    System.out.println(keys.size() + " keys, in order = " + inOrder);
    check(keys.size() == threads * perThread, "a key is missing");
    check(inOrder, "keys not 0..n-1 in order");
  }

  /** Scenario 3: a thread frozen after its decide; its operation is already in the log. */
  private static void frozenAfterDecide() {
    System.out.println("== Scenario 3: a thread freezes right after placing its operation ==");
    var gate = new StallTest.Gate("universal.afterDecide", 1);
    var queue = new UniversalQueue<String>(gate);
    Thread victim = new Thread(() -> queue.enqueue("frozen"), "victim");
    victim.setDaemon(true);
    victim.start();
    try {
      check(awaitFrozen(gate), "victim did not reach the hook");
      System.out.println("victim frozen after decide, before replaying its own operation");
      // The victim's node is already in the log, so this thread replays it and sees it.
      // Run on a helper with a bounded wait: a blocking regression fails the check, not hangs.
      var result = new AtomicReference<String>();
      Thread taker = new Thread(() -> result.set(queue.dequeue()), "taker");
      taker.setDaemon(true);
      taker.start();
      check(finished(taker), "dequeue blocked while the victim is frozen");
      String first = result.get();
      System.out.println("another thread dequeued: " + first);
      check("frozen".equals(first), "frozen operation should already be in the log");
    } finally {
      gate.release();
    }
    check(finished(victim), "victim did not finish after release");
    System.out.println("victim released and finished");
  }

  /** Waits up to five seconds for a thread to freeze at the gate. */
  static boolean awaitFrozen(StallTest.Gate gate) {
    try {
      return gate.awaitFrozen(Duration.ofSeconds(5));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
  }

  /** Waits up to five seconds for {@code thread} to end; true if it did. */
  static boolean finished(Thread thread) {
    try {
      thread.join(5_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
    return !thread.isAlive();
  }
}
