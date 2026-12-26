package handbook.ex09_aba;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * Runs the scripted ABA schedule on the broken stack, then on the stamped stack, then a short
 * random load on the stamped stack.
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
    System.out.println("== Scenario 1: plain reference, nodes recycled (broken) ==");
    var broken = Schedule.run(PooledStackBroken::new, line -> System.out.println("  " + line));
    check(broken.nodesAllocated() == 3, "the push of x should have reused a pooled node");
    check(
        broken.drained().contains("b"),
        "expected b to come back after it was popped, got " + broken.drained());
    System.out.println("  b was popped by the rival and is back on the stack: corrupted");

    System.out.println("== Scenario 2: stamped reference (fixed) ==");
    var stamped = Schedule.run(PooledStackStamped::new, line -> System.out.println("  " + line));
    check(
        stamped.victimResult().equals("x") && stamped.drained().equals(List.of("c")),
        "expected victim x then c, got " + stamped.victimResult() + " " + stamped.drained());
    check(stamped.hookCalls() == broken.hookCalls() + 1, "the stamped pop should retry once");
    System.out.println("  the stale CAS failed, the victim retried, nothing was lost or doubled");

    stress();
    System.out.println("OK");
  }

  /** Scenario 3: threads push and pop on the stamped stack, reusing nodes all the time. */
  private static void stress() {
    int threads = Config.threads();
    int perThread = 20_000;
    System.out.println("== Scenario 3: stamped stack under load, seed " + Config.seed() + " ==");
    var stack = new PooledStackStamped<Integer>();
    var conservation = new Conservation<Integer>();
    Workers.run(
        threads,
        Duration.ofSeconds(8),
        id -> {
          for (int i = 0; i < perThread; i++) {
            int value = id * perThread + i;
            conservation.in(value);
            stack.push(value);
            if (i % 4 != 3) { // every fourth value stays on the stack
              Integer got = stack.pop();
              if (got != null) {
                conservation.out(got);
              }
            }
          }
        });
    List<Integer> left = new ArrayList<>();
    for (Integer v; (v = stack.pop()) != null; ) {
      left.add(v);
    }
    conservation.check(left);
    System.out.println(
        "  "
            + threads * perThread
            + " pushes used "
            + stack.nodesAllocated()
            + " nodes; nothing lost or doubled");
  }
}
