package handbook.ex21_hazard;

import handbook.common.StallTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The scripted use-after-free schedule, shared by the demo and the tests. Thread 1 pushes 1 to 6 (6
 * on top). A victim (thread 0) calls {@code peek}, reads the top node and is frozen just before it
 * would publish that node in its hazard slot. The rival (thread 1) pops four values; the fourth
 * retire makes its retired list reach the threshold of 4, so its scan finds no hazard slot set and
 * recycles all four nodes, the victim's node included, overwriting their values with the poison
 * marker. Then the victim resumes.
 *
 * <p>With a correct domain the victim re-reads the top, sees that it moved and retries, returning
 * 2. Without the re-read it uses the recycled node and returns the poison marker.
 */
final class Schedule {
  private static final Duration WAIT = Duration.ofSeconds(5);

  private Schedule() {}

  /**
   * What the schedule produced.
   *
   * @param victimResult what the victim's peek (or pop) returned
   * @param rivalPops the values the rival popped, in order
   * @param recycled how many nodes the rival's scan recycled
   * @param publishes how many times {@code hazard.beforePublish} was reached by all threads
   */
  record Outcome(Long victimResult, List<Long> rivalPops, long recycled, int publishes) {}

  /**
   * Runs the schedule.
   *
   * @param factory builds the domain: correct or broken
   * @param victimPops true to make the victim call {@code pop} instead of {@code peek}
   * @param log receives one line per step
   * @return the outcome
   * @throws AssertionError if the victim never freezes, or the rival or victim does not finish
   *     within five seconds, or either one throws
   */
  static Outcome run(HazardStack.DomainFactory factory, boolean victimPops, Consumer<String> log) {
    var gate = new StallTest.Gate("hazard.beforePublish", 1);
    var stack = new HazardStack(2, gate, factory);
    for (long v = 1; v <= 6; v++) {
      stack.push(1, v);
    }
    log.accept("stack, top first: 6 5 4 3 2 1");
    AtomicReference<Long> result = new AtomicReference<>();
    AtomicReference<Throwable> victimFailure = new AtomicReference<>();
    AtomicReference<Throwable> rivalFailure = new AtomicReference<>();
    List<Long> rivalPops = new ArrayList<>();
    Thread victim =
        daemon(
            "victim", () -> result.set(victimPops ? stack.pop(0) : stack.peek(0)), victimFailure);
    Thread rival =
        daemon(
            "rival",
            () -> {
              for (int i = 0; i < 4; i++) {
                rivalPops.add(stack.pop(1));
              }
            },
            rivalFailure);
    try {
      victim.start();
      if (!awaitFrozen(gate)) {
        throw new AssertionError("the victim never reached hazard.beforePublish");
      }
      log.accept("victim read the top node (value 6) and is frozen before publishing it");
      rival.start();
      join(rival, "rival");
      log.accept(
          "rival popped "
              + rivalPops
              + "; its retired list hit "
              + stack.domain().scanThreshold()
              + ", the scan saw no hazard and recycled "
              + stack.domain().recycledTotal()
              + " nodes");
    } finally {
      gate.release(); // always, so a failure above cannot leave the victim parked
    }
    join(victim, "victim");
    rethrow(rivalFailure, "rival");
    rethrow(victimFailure, "victim");
    log.accept(
        "victim resumed and its " + (victimPops ? "pop" : "peek") + " returned " + result.get());
    return new Outcome(result.get(), rivalPops, stack.domain().recycledTotal(), gate.arrivals());
  }

  /**
   * Makes a daemon thread that records, rather than loses, anything its body throws.
   *
   * @param name the thread's name
   * @param body what the thread runs
   * @param failure receives what {@code body} threw
   * @return the thread, not yet started
   */
  static Thread daemon(String name, Runnable body, AtomicReference<Throwable> failure) {
    Thread thread =
        new Thread(
            () -> {
              try {
                body.run();
              } catch (Throwable t) {
                failure.set(t); // an AssertionError must not vanish with the thread
              }
            },
            name);
    thread.setDaemon(true);
    return thread;
  }

  /**
   * Waits up to five seconds for a thread to freeze at the gate.
   *
   * @param gate the gate to watch
   * @return true if the gate's threads arrived in time
   */
  static boolean awaitFrozen(StallTest.Gate gate) {
    try {
      return gate.awaitFrozen(WAIT);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
  }

  /**
   * Waits up to five seconds for {@code thread}; throws if it is still alive.
   *
   * @param thread the thread to wait for
   * @param name what to call it in the failure message
   */
  static void join(Thread thread, String name) {
    join(thread, name, WAIT);
  }

  /**
   * Waits up to {@code limit} for {@code thread}; throws if it is still alive.
   *
   * @param thread the thread to wait for
   * @param name what to call it in the failure message
   * @param limit the longest to wait
   */
  static void join(Thread thread, String name, Duration limit) {
    try {
      thread.join(limit.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
    if (thread.isAlive()) {
      throw new AssertionError("the " + name + " did not finish within " + limit);
    }
  }

  private static void rethrow(AtomicReference<Throwable> failure, String name) {
    Throwable t = failure.get();
    if (t != null) {
      throw new AssertionError(name + " failed: " + t, t);
    }
  }
}
