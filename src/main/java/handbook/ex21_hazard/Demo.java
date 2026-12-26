package handbook.ex21_hazard;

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
 * Runs hazard pointers: the scripted use-after-free on the broken domain, the same schedule on the
 * correct one, a reader frozen while it holds a node, and a random load that checks the memory
 * bound.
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
    System.out.println("== Scenario 1: publish without re-reading (broken) ==");
    var broken =
        Schedule.run(BrokenHazardDomain::new, false, line -> System.out.println("  " + line));
    check(
        broken.victimResult() == HazardStack.POISON,
        "the broken domain should have let peek read the poison marker, got "
            + broken.victimResult());
    System.out.println("  peek returned the poison marker: it read a recycled node");

    System.out.println("== Scenario 2: publish, then re-read (correct) ==");
    var safe = Schedule.run(HazardDomain::new, false, line -> System.out.println("  " + line));
    check(
        safe.victimResult() != null && safe.victimResult() == 2L,
        "the correct domain should retry and return 2, got " + safe.victimResult());
    check(safe.publishes() == broken.publishes() + 1, "the correct protect retries once");
    System.out.println("  the re-read saw a new top, so peek retried and returned 2");

    frozenReader();
    randomLoad();
    System.out.println("OK");
  }

  /** Scenario 3: a reader frozen while it holds a node; the others keep recycling the rest. */
  private static void frozenReader() {
    int threads = Config.threads();
    int perThread = 20_000;
    System.out.println(
        "== Scenario 3: a reader frozen while it holds a node, " + threads + " threads ==");
    var gate = new StallTest.Gate("hazard.afterProtect", 1);
    var stack = new HazardStack(threads, gate);
    stack.push(1, 777);
    HazardStack.Node held = stack.topNode();
    AtomicReference<Throwable> readerFailure = new AtomicReference<>();
    Thread reader = Schedule.daemon("reader", () -> stack.pop(0), readerFailure);
    try {
      reader.start();
      check(Schedule.awaitFrozen(gate), "the reader never froze holding the node");
      // The reader holds the only node. Thread 1 now pops it from under the reader: the node is
      // unlinked and retired, but it is published, so no scan may recycle it.
      var popped = new AtomicReference<Long>();
      var unlinkFailure = new AtomicReference<Throwable>();
      Thread unlinker = Schedule.daemon("unlinker", () -> popped.set(stack.pop(1)), unlinkFailure);
      unlinker.start();
      Schedule.join(unlinker, "unlinker");
      check(unlinkFailure.get() == null, "the unlinker failed: " + unlinkFailure.get());
      check(popped.get() != null && popped.get() == 777, "thread 1 should pop 777");
      long before = stack.domain().recycledTotal();
      Duration took =
          Workers.run(
              threads - 1,
              Duration.ofSeconds(8),
              id -> {
                int me = id + 1; // id 0 is the frozen reader
                for (int i = 0; i < perThread; i++) {
                  stack.push(me, (long) me * perThread + i);
                  Long v = stack.pop(me);
                  check(v == null || v != HazardStack.POISON, "a pop returned the poison marker");
                }
              });
      long recycled = stack.domain().recycledTotal() - before;
      System.out.println(
          "  while the reader was frozen, the others pushed and popped "
              + (threads - 1) * perThread
              + " times in "
              + took.toMillis()
              + " ms");
      System.out.println(
          "  nodes recycled meanwhile: "
              + recycled
              + ", nodes allocated in all: "
              + stack.nodesAllocated()
              + ", waiting on retired lists: "
              + stack.domain().retiredTotal()
              + " (bound "
              + threads * stack.domain().scanThreshold()
              + ")");
      check(recycled > 0, "nothing was recycled while a reader was frozen");
      check(held.value == 777, "the held node was overwritten while it was published");
      check(stack.waiting(held), "the held node should still wait on a retired list");
      check(
          stack.domain().retiredTotal() <= (long) threads * stack.domain().scanThreshold(),
          "the retired lists exceeded the bound");
      System.out.println("  the held node is untouched (value still 777): every other node cycled");
    } finally {
      gate.release();
    }
    Schedule.join(reader, "reader");
    check(readerFailure.get() == null, "the reader failed: " + readerFailure.get());
    // The reader released its slot. Thread 1 holds the node on its list; give it work until a
    // scan runs and frees the node.
    for (int i = 0; i <= stack.domain().scanThreshold(); i++) {
      stack.push(1, i);
      stack.pop(1);
    }
    check(!stack.waiting(held), "the node should be recycled after the reader let go");
    System.out.println("  after the reader let go, a scan recycled the held node too");
  }

  /** Scenario 4: random load; nothing lost or doubled, no poison, memory bound holds. */
  private static void randomLoad() {
    int threads = Config.threads();
    int perThread = 20_000;
    System.out.println("== Scenario 4: mixed load, " + threads + " threads, seed " + Config.seed());
    var stack = new HazardStack(threads);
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
              check(got != null && got != HazardStack.POISON, "bad pop result " + got);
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
    int bound = stack.domain().scanThreshold();
    for (int t = 0; t < threads; t++) {
      check(stack.domain().maxRetired(t) <= bound, "thread " + t + " exceeded the retired bound");
    }
    System.out.println(
        "  "
            + (long) threads * perThread
            + " pushes used "
            + stack.nodesAllocated()
            + " nodes; recycled "
            + stack.domain().recycledTotal()
            + "; longest retired list "
            + maxRetired(stack)
            + " (bound "
            + bound
            + ")");
  }

  private static int maxRetired(HazardStack stack) {
    int max = 0;
    for (int t = 0; t < stack.domain().threads(); t++) {
      max = Math.max(max, stack.domain().maxRetired(t));
    }
    return max;
  }
}
