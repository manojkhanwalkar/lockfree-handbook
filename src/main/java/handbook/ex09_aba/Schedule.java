package handbook.ex09_aba;

import handbook.common.Hook;
import handbook.common.StallTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The scripted ABA schedule, shared by the demo and the tests. The stack holds a, b, c (top first).
 * A victim thread starts a pop and is frozen after reading the top node and the node below it. A
 * rival thread then pops two values and pushes {@code x}, which reuses the first popped node, and
 * the victim is released.
 */
final class Schedule {
  private static final Duration WAIT = Duration.ofSeconds(5);

  private Schedule() {}

  /**
   * What the schedule produced.
   *
   * @param rivalPops the values the rival thread popped, in order
   * @param victimResult what the victim's pop returned
   * @param drained what was left, popped until empty
   * @param hookCalls how many times {@code pop.afterReadNext} was reached up to the victim's return
   * @param nodesAllocated nodes ever allocated; 3 means the push of {@code x} reused one
   */
  record Outcome(
      List<String> rivalPops,
      String victimResult,
      List<String> drained,
      int hookCalls,
      int nodesAllocated) {}

  /**
   * Runs the schedule on a stack built by {@code make}.
   *
   * @param make builds the stack around the hook that freezes the victim
   * @param log receives one line per step
   * @return the outcome
   * @throws AssertionError if the victim never freezes, or the rival or the victim does not finish
   *     within five seconds
   */
  static Outcome run(Function<Hook, PooledStack<String>> make, Consumer<String> log) {
    var gate = new StallTest.Gate("pop.afterReadNext", 1);
    PooledStack<String> stack = make.apply(gate);
    for (String v : List.of("c", "b", "a")) {
      stack.push(v);
    }
    log.accept("start:                 " + stack.describe());
    AtomicReference<String> result = new AtomicReference<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread victim =
        new Thread(
            () -> {
              try {
                result.set(stack.pop());
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "victim");
    victim.setDaemon(true);
    victim.start();
    List<String> rival = new ArrayList<>();
    AtomicReference<Throwable> rivalFailure = new AtomicReference<>();
    // The rival steps run on a helper so that a stack that blocks the rival while the victim is
    // frozen (a lock held across the stall) fails with a named assertion instead of hanging.
    Thread rivalThread =
        new Thread(
            () -> {
              try {
                rival.add(stack.pop());
                log.accept("rival pops " + rival.get(0) + ":          " + stack.describe());
                rival.add(stack.pop());
                log.accept("rival pops " + rival.get(1) + ":          " + stack.describe());
                stack.push("x");
                log.accept("rival pushes x (reuses a): " + stack.describe());
              } catch (Throwable t) {
                rivalFailure.set(t);
              }
            },
            "rival");
    rivalThread.setDaemon(true);
    try {
      if (!awaitFrozen(gate, WAIT)) {
        throw new AssertionError("the victim never reached pop.afterReadNext");
      }
      log.accept("victim read top=a, next=b and is frozen");
      rivalThread.start();
      joinRival(rivalThread);
    } finally {
      gate.release();
    }
    if (rivalFailure.get() != null) {
      throw new AssertionError("rival failed: " + rivalFailure.get(), rivalFailure.get());
    }
    join(victim, WAIT.toMillis());
    if (failure.get() != null) {
      throw new AssertionError("victim failed: " + failure.get(), failure.get());
    }
    log.accept("victim resumes, returns " + result.get() + ": " + stack.describe());
    int hookCalls = gate.arrivals(); // before the drain below adds more
    List<String> drained = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      String v = stack.pop();
      if (v == null) {
        break;
      }
      drained.add(v);
    }
    log.accept("popping the rest gives " + drained);
    return new Outcome(rival, result.get(), drained, hookCalls, stack.nodesAllocated());
  }

  /**
   * Waits up to {@code timeout} for a thread to freeze at the gate.
   *
   * @param gate the gate to watch
   * @param timeout the longest to wait
   * @return true if the gate's threads arrived in time
   */
  static boolean awaitFrozen(StallTest.Gate gate, Duration timeout) {
    try {
      return gate.awaitFrozen(timeout);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
  }

  private static void joinRival(Thread rival) {
    try {
      rival.join(WAIT.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
    if (rival.isAlive()) {
      throw new AssertionError(
          "the rival is blocked while the victim is frozen: the stack holds a lock across the"
              + " stall");
    }
  }

  /**
   * Waits up to {@code millis} for {@code thread} to end; throws if it is still alive.
   *
   * @param thread the thread to wait for
   * @param millis the longest to wait, in milliseconds
   */
  static void join(Thread thread, long millis) {
    try {
      thread.join(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
    if (thread.isAlive()) {
      throw new AssertionError("the victim did not finish after release");
    }
  }
}
