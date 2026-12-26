package handbook.ex12_elimination;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.Hook;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

/**
 * Scenario 1 forces one push and one pop to meet in the exchange array, so the value changes hands
 * without touching the top. Scenario 2 runs a mixed load and prints how many operations were
 * eliminated and how many went through the top. Exits non-zero if a check fails.
 */
public final class Demo {
  private static final Duration TIMEOUT = Duration.ofSeconds(8);

  private Demo() {}

  /**
   * Runs the demo and exits non-zero if a check fails.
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
   * Runs both scenarios.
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
    forcedElimination();
    mixedLoad();
    System.out.println("OK");
  }

  /** Scenario 1: a pop waits in the array, a push arrives, the value never touches the top. */
  private static void forcedElimination() {
    System.out.println("== Scenario 1: one push and one pop meet in the array ==");
    var collision = new ForcedCollision<Integer>(-1, Hook.NONE);
    var stack = new EliminationStack<Integer>(1, Duration.ofSeconds(2).toNanos(), collision);
    collision.bind(stack);
    stack.push(1);
    var popped = new AtomicReference<Integer>();
    var popper =
        new ForcedCollision.Task(
            "popper",
            () -> {
              collision.arm(); // its CAS will fail, so it goes to the array and waits
              popped.set(stack.pop());
            });
    check(collision.awaitWaiting(1, Duration.ofSeconds(5)), "the pop never reached the array");
    System.out.println("  pop lost the race for the top and waits in the array");
    var pusher =
        new ForcedCollision.Task(
            "pusher",
            () -> {
              collision.arm();
              stack.push(2);
            });
    popper.await(Duration.ofSeconds(10));
    pusher.await(Duration.ofSeconds(10));
    System.out.println(
        "  push(2) met the pop: pop returned "
            + popped.get()
            + ", eliminated ops "
            + stack.eliminatedOps()
            + ", top ops "
            + stack.topOps());
    check(popped.get() != null && popped.get() == 2, "the pop should have received 2");
    check(stack.eliminatedOps() == 2, "one pair is two eliminated operations");
    int[] order = {stack.pop(), stack.pop(), stack.pop()};
    check(order[0] == -1 && order[1] == -1 && order[2] == 1, "2 must never be on the top");
    check(stack.pop() == null, "stack should be empty");
  }

  /** Scenario 2: mixed load; nothing may be lost or doubled. */
  private static void mixedLoad() {
    int threads = Config.threads();
    int perThread = 20_000;
    System.out.println("== Scenario 2: mixed load, " + threads + " threads ==");
    var stack = new EliminationStack<Integer>();
    var conservation = new Conservation<Integer>();
    var popped = new ConcurrentLinkedQueue<Integer>();
    Workers.run(
        threads,
        TIMEOUT,
        id -> {
          var random = Config.random("demo" + id);
          for (int i = 0; i < perThread; i++) {
            int value = id * perThread + i;
            conservation.in(value);
            stack.push(value);
            if (random.nextBoolean()) {
              Integer v = stack.pop();
              if (v != null) {
                conservation.out(v);
                popped.add(v);
              }
            }
          }
        });
    List<Integer> leftover = new ArrayList<>();
    for (Integer v; (v = stack.pop()) != null; ) {
      leftover.add(v);
    }
    conservation.check(leftover);
    System.out.println(
        "  eliminated operations: "
            + stack.eliminatedOps()
            + ", operations through the top: "
            + stack.topOps()
            + " (varies from run to run)");
    System.out.println(
        "  popped during run: " + popped.size() + ", left on stack: " + leftover.size());
  }
}
