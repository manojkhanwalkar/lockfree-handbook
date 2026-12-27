package handbook.ex22_epoch;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

/**
 * Runs epoch-based reclamation: the scripted early-recycle schedule on the broken and the correct
 * domain, a reader frozen while pinned (nothing is recycled until it resumes), and a random load.
 */
public final class Demo {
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
    System.out.println("== Scenario 1: tag with the pinned epoch (broken) ==");
    var broken = Schedule.run(BrokenEpochDomain::new, line -> System.out.println("  " + line));
    check(
        broken.victimResult() != null && broken.victimResult() == EpochStack.POISON,
        "the broken domain should have let peek read the poison marker, got "
            + broken.victimResult());
    check(broken.recycledWhilePinned() == 1, "the broken domain recycles one epoch too early");
    System.out.println("  peek returned the poison marker: it read a recycled node");

    System.out.println("== Scenario 2: tag with a fresh read of the epoch (correct) ==");
    var safe = Schedule.run(EpochDomain::new, line -> System.out.println("  " + line));
    check(
        safe.victimResult() != null && safe.victimResult() == 7L,
        "the correct domain should return 7, got " + safe.victimResult());
    check(safe.recycledWhilePinned() == 0, "nothing may be recycled while the reader is pinned");
    check(safe.recycledAfter() == 1, "the node should be recycled after the reader unpinned");
    System.out.println("  the node waited one more epoch and peek returned 7");

    frozenReader();
    randomLoad();
    System.out.println("OK");
  }

  /** At least two ids: one frozen reader and one worker, however few threads were asked for. */
  static int demoThreads() {
    return Math.max(Config.threads(), 2);
  }

  /** Scenario 3: a reader frozen while pinned; nothing is recycled until it resumes. */
  static void frozenReader() {
    int threads = demoThreads();
    int perThread = 3_000;
    long pops = (long) (threads - 1) * perThread;
    System.out.println("== Scenario 3: a reader frozen while pinned, " + threads + " threads ==");
    var gate = new StallTest.Gate("epoch.whilePinned", 1);
    var stack = new EpochStack(threads, 8, 4_096, gate);
    stack.push(1, 777);
    AtomicReference<Throwable> readerFailure = new AtomicReference<>();
    Thread reader = Schedule.daemon("reader", () -> stack.peek(0), readerFailure);
    try {
      reader.start();
      check(Schedule.awaitFrozen(gate), "the reader never froze while pinned");
      Duration took =
          Workers.run(
              threads - 1,
              Duration.ofSeconds(8),
              id -> {
                int me = id + 1; // id 0 is the frozen reader
                for (int i = 0; i < perThread; i++) {
                  stack.push(me, (long) me * perThread + i);
                  Long v = stack.pop(me);
                  check(v != null && v != EpochStack.POISON, "a pop returned " + v);
                }
              });
      var domain = stack.domain();
      System.out.println(
          "  while the reader was frozen, the others pushed and popped "
              + pops
              + " times in "
              + took.toMillis()
              + " ms");
      System.out.println(
          "  nodes recycled meanwhile: "
              + domain.recycledTotal()
              + ", waiting on retired lists: "
              + domain.retiredTotal()
              + ", nodes allocated in all: "
              + stack.nodesAllocated()
              + ", epoch: "
              + domain.epoch()
              + " (the reader is pinned at "
              + domain.pinnedEpoch(0)
              + ")");
      check(domain.recycledTotal() == 0, "something was recycled while a reader was pinned");
      check(domain.retiredTotal() == pops, "every popped node should still be waiting");
      check(domain.epoch() <= domain.pinnedEpoch(0) + 1, "the epoch passed the pinned reader");
    } finally {
      gate.release();
    }
    Schedule.join(reader, "reader");
    check(readerFailure.get() == null, "the reader failed: " + readerFailure.get());
    var domain = stack.domain();
    domain.tryAdvance(0);
    domain.tryAdvance(0);
    for (int t = 0; t < threads; t++) {
      domain.collect(t); // every worker has finished, so the main thread may collect for them
    }
    System.out.println(
        "  after the reader resumed: recycled "
            + domain.recycledTotal()
            + ", still waiting "
            + domain.retiredTotal());
    check(domain.retiredTotal() == 0, "nodes still wait after the reader let go");
    check(domain.recycledTotal() == pops, "not every waiting node was recycled");
  }

  /** Scenario 4: random load; nothing lost or doubled, no poison. */
  static void randomLoad() {
    int threads = demoThreads();
    int perThread = 20_000;
    System.out.println("== Scenario 4: mixed load, " + threads + " threads, seed " + Config.seed());
    var stack = new EpochStack(threads);
    var conservation = new Conservation<Long>();
    Workers.run(
        threads,
        Duration.ofSeconds(8),
        id -> {
          var random = Config.random("demo" + id);
          for (int i = 0; i < perThread; i++) {
            long value = (long) id * perThread + i; // distinct across threads
            conservation.in(value);
            stack.push(id, value);
            if (random.nextBoolean()) {
              Long got = stack.pop(id);
              check(got != null && got != EpochStack.POISON, "bad pop result " + got);
              conservation.out(got);
            }
          }
        });
    List<Long> left = new ArrayList<>();
    for (Long v; (v = stack.pop(0)) != null; ) {
      left.add(v);
    }
    // conservation counts every pushed value once: popped during the run plus left now.
    conservation.check(left);
    int longest = 0;
    for (int t = 0; t < threads; t++) {
      longest = Math.max(longest, stack.domain().maxRetired(t));
    }
    System.out.println(
        "  "
            + (long) threads * perThread
            + " pushes used "
            + stack.nodesAllocated()
            + " nodes; recycled "
            + stack.domain().recycledTotal()
            + "; longest retired list "
            + longest
            + " (no algorithmic bound; the cap is "
            + stack.domain().limit()
            + ")");
  }
}
