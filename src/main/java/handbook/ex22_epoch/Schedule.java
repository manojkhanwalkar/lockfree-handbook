package handbook.ex22_epoch;

import handbook.common.Hook;
import handbook.common.StallTest;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The scripted use-after-free schedule for the tagging pitfall, shared by the demo and the tests.
 * Three thread ids: reader 0, rival 1 and a helper id 2 that only advances the epoch.
 *
 * <ol>
 *   <li>The rival pushes 7 and starts {@code pop}: it pins at epoch 0 and reads the top node.
 *   <li>Before its CAS (hook {@code stack.beforePopCas}) the epoch advances to 1 (the rival is
 *       pinned at 0, which was the current epoch, so nothing stops it) and the reader starts {@code
 *       peek}: it pins at epoch 1, reads the same node and freezes at {@code epoch.whilePinned}.
 *   <li>The rival pops the node and retires it. A correct domain tags it with a fresh read of the
 *       epoch, 1. The broken one tags it with the rival's pinned epoch, 0.
 *   <li>The epoch advances to 2 (every pinned thread, only the reader, is at 1) and the rival's
 *       list is collected. Tag 1 needs epoch 3; tag 0 needs only 2, so the broken domain recycles
 *       the node, writing the poison marker, while the reader is still pinned.
 *   <li>The reader resumes and reads the node's value: 7 with the correct domain, the poison marker
 *       with the broken one.
 * </ol>
 */
final class Schedule {
  private static final Duration WAIT = Duration.ofSeconds(5);
  private static final long VALUE = 7;

  private Schedule() {}

  /**
   * What the schedule produced.
   *
   * @param victimResult what the reader's peek returned
   * @param epochWhileFrozen the global epoch while the reader was frozen and pinned, after the
   *     advance
   * @param recycledWhilePinned nodes recycled while the reader was still pinned
   * @param recycledAfter nodes recycled after the reader unpinned and the epoch advanced again
   */
  record Outcome(
      Long victimResult, long epochWhileFrozen, long recycledWhilePinned, long recycledAfter) {}

  /**
   * Runs the schedule.
   *
   * @param factory builds the domain: correct or broken
   * @param log receives one line per step
   * @return the outcome
   * @throws AssertionError if the reader never freezes, a thread does not finish within five
   *     seconds, or one of them throws
   */
  static Outcome run(EpochStack.DomainFactory factory, Consumer<String> log) {
    var gate = new StallTest.Gate("epoch.whilePinned", 1);
    AtomicReference<Thread> reader = new AtomicReference<>();
    AtomicReference<Thread> rival = new AtomicReference<>();
    AtomicBoolean scripted = new AtomicBoolean();
    AtomicReference<Throwable> hookFailure = new AtomicReference<>();
    var stackRef = new AtomicReference<EpochStack>();
    Hook hook =
        point -> {
          Thread me = Thread.currentThread();
          if (point.equals("epoch.whilePinned") && me == reader.get()) {
            gate.at(point); // only the reader freezes; the rival passes this point
          } else if (point.equals("stack.beforePopCas")
              && me == rival.get()
              && scripted.compareAndSet(false, true)) {
            try {
              long e = stackRef.get().domain().tryAdvance(2);
              log.accept(
                  "rival is pinned at epoch 0, read the node, and the epoch advanced to " + e);
              reader.get().start();
              if (!awaitFrozen(gate)) {
                throw new AssertionError("the reader never reached epoch.whilePinned");
              }
              log.accept("reader pinned at epoch " + e + ", read the same node, and is frozen");
            } catch (Throwable t) {
              hookFailure.set(t);
            }
          }
        };
    var stack = new EpochStack(3, 1_000, 1_000, hook, factory);
    stackRef.set(stack);
    stack.push(1, VALUE);
    AtomicReference<Long> result = new AtomicReference<>();
    AtomicReference<Throwable> readerFailure = new AtomicReference<>();
    AtomicReference<Throwable> rivalFailure = new AtomicReference<>();
    reader.set(daemon("reader", () -> result.set(stack.peek(0)), readerFailure));
    rival.set(daemon("rival", () -> stack.pop(1), rivalFailure));
    long epoch;
    long recycledWhilePinned;
    try {
      rival.get().start();
      join(rival.get(), "rival");
      rethrow(hookFailure, "hook");
      rethrow(rivalFailure, "rival");
      log.accept("rival popped the node and retired it; the reader is still pinned");
      epoch = stack.domain().tryAdvance(2);
      stack.domain().collect(1);
      recycledWhilePinned = stack.domain().recycledTotal();
      log.accept(
          "epoch advanced to "
              + epoch
              + " (the reader is at 1) and the rival collected: "
              + recycledWhilePinned
              + " node(s) recycled while the reader is pinned");
    } finally {
      gate.release(); // always, so a failure above cannot leave the reader parked
    }
    if (reader.get().getState() != Thread.State.NEW) {
      join(reader.get(), "reader");
    }
    rethrow(readerFailure, "reader");
    stack.domain().tryAdvance(2); // the reader has unpinned: the epoch can move on
    stack.domain().collect(1);
    log.accept("reader resumed and its peek returned " + result.get());
    return new Outcome(result.get(), epoch, recycledWhilePinned, stack.domain().recycledTotal());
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
