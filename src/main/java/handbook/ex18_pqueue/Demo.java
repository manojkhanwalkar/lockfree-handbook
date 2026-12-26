package handbook.ex18_pqueue;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/**
 * Four scenarios. 1: priority order, with equal priorities in arrival order. 2: a remover frozen
 * after its claim holds nobody up. 3: the stale walk, which shows the queue is not linearizable
 * (and says when that matters). 4: concurrent adds, then at rest a drain in sorted order, and a
 * parallel removal that takes exactly the smallest entries.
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
    order();
    frozenClaimer();
    staleWalk();
    atRest();
    System.out.println("OK");
  }

  /** Scenario 1: smallest priority first; equal priorities leave in arrival order. */
  private static void order() {
    System.out.println("== Scenario 1: priority order, ties in arrival order ==");
    var queue = new SkipListPriorityQueue<String>();
    queue.add("low", 9);
    queue.add("urgent-first", 1);
    queue.add("middle", 5);
    queue.add("urgent-second", 1);
    List<String> out = new ArrayList<>();
    for (String s = queue.removeMin(); s != null; s = queue.removeMin()) {
      out.add(s);
    }
    System.out.println("removed in order: " + out);
    check(
        out.equals(List.of("urgent-first", "urgent-second", "middle", "low")),
        "wrong order: " + out);
  }

  /** Scenario 2: one remover freezes after its claim; the others still drain the rest. */
  private static void frozenClaimer() {
    System.out.println("== Scenario 2: a remover frozen after its claim ==");
    var gate = new StallTest.Gate("pq.afterClaim", 1);
    var queue = new SkipListPriorityQueue<Integer>(gate);
    int n = 200;
    for (int i = 0; i < n; i++) {
      queue.add(i, i);
    }
    AtomicInteger removed = new AtomicInteger();
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> queue.removeMin(),
            3,
            id -> {
              while (queue.removeMin() != null) {
                removed.incrementAndGet();
              }
            },
            Duration.ofSeconds(5));
    System.out.println(
        "victim claimed entry 0 and froze; the others removed "
            + removed.get()
            + " of the other "
            + (n - 1)
            + " and finished: "
            + ok);
    check(ok, "the others must finish while one remover is frozen");
    check(removed.get() == n - 1, "the others removed " + removed.get() + " not " + (n - 1));
  }

  /** Scenario 3: the stale walk; the recorded history has no legal sequential order. */
  private static void staleWalk() throws InterruptedException {
    System.out.println("== Scenario 3: a walker misses a smaller entry (not linearizable) ==");
    var outcome = StaleWalk.run();
    System.out.println(
        "queue held 3 (its add is in the history); two removers froze holding it; add(1) finished,"
            + " then add(9) finished");
    System.out.println(
        "the removers returned " + outcome.results() + "; the queue still holds " + outcome.left());
    System.out.println("a legal sequential order of these calls exists: " + outcome.linearizable());
    check(outcome.results().equals(List.of(3, 9)), "unexpected results " + outcome.results());
    check(outcome.left().equals(List.of(1)), "unexpected leftover " + outcome.left());
    check(!outcome.linearizable(), "the history must not be linearizable");
    System.out.println(
        "Why: a removeMin that returns 9 says 1 was not there yet, but 9 only arrived after add(1)"
            + " finished.");
    System.out.println(
        "It matters when callers rely on strict order across overlapping calls (an event"
            + " simulation, a merge that must never emit 9 before an available 1).");
    System.out.println(
        "It rarely matters for a scheduler or work queue: an item still waiting is served next,"
            + " and at rest the order is exact.");
  }

  /** Scenario 4: at rest the queue is exact, whatever the concurrency before it. */
  private static void atRest() {
    int threads = Config.threads();
    int perThread = 2_000;
    System.out.println("== Scenario 4: " + threads + " threads add, then drain at rest ==");
    var queue = new SkipListPriorityQueue<Integer>();
    Workers.run(
        threads,
        Duration.ofSeconds(8),
        id -> {
          for (int i = 0; i < perThread; i++) {
            // Distinct values 0..threads*perThread-1, so conservation can tell them apart.
            queue.add(id * perThread + i, (id * perThread + i) % 500);
          }
        });
    int total = threads * perThread;
    check(queue.linked() == total, "linked " + queue.linked() + " not " + total);
    // Parallel removal only: the set removed must be exactly the smallest k priorities.
    int k = total / 2;
    var taken = new ConcurrentLinkedQueue<Integer>();
    AtomicInteger tickets = new AtomicInteger();
    Workers.run(
        threads,
        Duration.ofSeconds(8),
        id -> {
          while (tickets.getAndIncrement() < k) {
            taken.add(queue.removeMin());
          }
        });
    int highestTaken = taken.stream().mapToInt(v -> v % 500).max().orElseThrow();
    List<Integer> rest = new ArrayList<>();
    int lowestLeft = Integer.MAX_VALUE;
    int previous = 0;
    for (Integer v = queue.removeMin(); v != null; v = queue.removeMin()) {
      rest.add(v);
      // At rest the drain is in order: priorities never go down.
      check(rest.size() == 1 || v % 500 >= previous, "out of order at rest: " + v);
      previous = v % 500;
      lowestLeft = Math.min(lowestLeft, previous);
    }
    System.out.println(
        "removed "
            + taken.size()
            + " in parallel (highest priority taken "
            + highestTaken
            + "), then the remaining "
            + rest.size()
            + " in one thread (lowest priority left "
            + lowestLeft
            + ")");
    check(taken.size() == k, "took " + taken.size() + " not " + k);
    check(highestTaken <= lowestLeft, "a smaller entry was left behind");
    var all = new Conservation<Integer>();
    for (int v = 0; v < total; v++) {
      all.in(v);
    }
    taken.forEach(all::out);
    rest.forEach(all::out);
    all.check(List.of());
    System.out.println(
        "nothing lost, nothing removed twice; the queue is empty: " + queue.unclaimed().isEmpty());
    check(queue.unclaimed().isEmpty() && queue.linked() == 0, "the queue must be empty");
  }
}
