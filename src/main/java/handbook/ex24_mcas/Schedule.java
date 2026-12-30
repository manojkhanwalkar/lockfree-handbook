package handbook.ex24_mcas;

import handbook.common.Hook;
import handbook.common.StallTest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Scripted schedules, shared by the demo and the tests. Each one freezes a named thread at a hook
 * point, lets other threads run, and reports what happened, so the same schedule can run on the
 * correct {@link MultiCas} and on a broken variant.
 */
final class Schedule {
  private static final Duration WAIT = Duration.ofSeconds(5);

  /** A small stack, so the broken variant's endless helping overflows it quickly. */
  private static final long SMALL_STACK = 256 * 1024;

  private Schedule() {}

  /** Builds a multi-word CAS around a hook: the correct one or a broken variant. */
  interface Factory extends Function<Hook, MultiCas> {}

  /**
   * What the helping schedule produced.
   *
   * @param rivalSaw what the rival's {@code read} of the first cell returned while the victim was
   *     frozen
   * @param rivalSecond what the rival's own operation on the second cell returned
   * @param victimResult what the frozen call returned once it resumed
   * @param first the first cell's final value
   * @param second the second cell's final value
   * @param installs how many times a descriptor was placed (hook {@code mcas.afterInstall})
   */
  record Helping(
      Object rivalSaw,
      boolean rivalSecond,
      boolean victimResult,
      Object first,
      Object second,
      int installs) {}

  /**
   * The victim changes A and B together and is frozen right after placing its descriptor in A. The
   * rival reads A: it meets the descriptor, installs B, decides, and swaps the descriptors out. The
   * victim is still frozen. Then the rival changes B again, and the victim resumes.
   *
   * @param log receives one line per step
   * @return what each side saw and the final values
   */
  static Helping helping(Consumer<String> log) {
    var a0 = new Tag("a0");
    var a1 = new Tag("a1");
    var b0 = new Tag("b0");
    var b1 = new Tag("b1");
    var b2 = new Tag("b2");
    var cellA = new Cell<Object>(a0);
    var cellB = new Cell<Object>(b0);
    var gate = new StallTest.Gate("mcas.afterInstall", 1);
    var installs = new AtomicInteger();
    Hook hook =
        point -> {
          if ("mcas.afterInstall".equals(point)) {
            installs.incrementAndGet();
          }
          if ("victim".equals(Thread.currentThread().getName())) {
            gate.at(point);
          }
        };
    var mcas = new MultiCas(hook);
    var victimResult = new AtomicReference<Boolean>();
    var rivalSaw = new AtomicReference<Object>();
    var rivalSecond = new AtomicReference<Boolean>();
    var victimFailure = new AtomicReference<Throwable>();
    var rivalFailure = new AtomicReference<Throwable>();
    Thread victim =
        daemon(
            "victim",
            () ->
                victimResult.set(
                    mcas.compareAndSet(
                        List.of(new Update<>(cellA, a0, a1), new Update<>(cellB, b0, b1)))),
            victimFailure,
            0);
    Thread rival =
        daemon(
            "rival",
            () -> {
              rivalSaw.set(mcas.read(cellA));
              rivalSecond.set(mcas.compareAndSet(List.of(new Update<>(cellB, b1, b2))));
            },
            rivalFailure,
            0);
    try {
      victim.start();
      awaitFrozen(gate, "the victim never placed its descriptor");
      log.accept("victim: change A a0->a1 and B b0->b1; frozen with its descriptor in A");
      rival.start();
      join(rival, "rival");
      log.accept(
          "rival: read(A) returned "
              + rivalSaw.get()
              + " (it helped: installed B, decided, cleaned up); then B b1->b2 returned "
              + rivalSecond.get());
    } finally {
      gate.release(); // always, so a failure above cannot leave the victim parked
    }
    join(victim, "victim");
    rethrow(rivalFailure, "rival");
    rethrow(victimFailure, "victim");
    log.accept("victim resumed: its call returned " + victimResult.get());
    return new Helping(
        rivalSaw.get(),
        rivalSecond.get(),
        victimResult.get(),
        mcas.read(cellA),
        mcas.read(cellB),
        installs.get());
  }

  /**
   * What the slow-helper schedule produced.
   *
   * @param victimResult what the victim's call returned
   * @param first the first cell's final value
   * @param second the second cell's final value
   * @param secondExpected the value the second cell should end with
   */
  record Stale(boolean victimResult, Object first, Object second, Object secondExpected) {}

  /**
   * The slow helper. The victim changes A and B together and is frozen after it has placed {@code
   * A} and read {@code b0} in B, just before it places in B. The rival finishes the victim's
   * operation (it succeeds), then changes B back to the very same {@code b0} reference. Then the
   * victim resumes with a stale reading ("B still holds b0").
   *
   * <p>With the conditional install the stale placement is undone and B stays {@code b0}. Without
   * it the finished operation's descriptor lands in B and B ends as {@code b1}: the rival's write
   * is lost.
   *
   * @param factory the variant to run
   * @param log receives one line per step
   * @return the victim's result and the final values
   */
  static Stale slowHelper(Factory factory, Consumer<String> log) {
    var a0 = new Tag("a0");
    var a1 = new Tag("a1");
    var b0 = new Tag("b0");
    var b1 = new Tag("b1");
    var cellA = new Cell<Object>(a0);
    var cellB = new Cell<Object>(b0);
    var gate = new StallTest.Gate("mcas.beforePlace.1", 1);
    MultiCas mcas =
        factory.apply(point -> {
          if ("victim".equals(Thread.currentThread().getName())) {
            gate.at(point);
          }
        });
    var victimResult = new AtomicReference<Boolean>();
    var victimFailure = new AtomicReference<Throwable>();
    var rivalFailure = new AtomicReference<Throwable>();
    Thread victim =
        daemon(
            "victim",
            () ->
                victimResult.set(
                    mcas.compareAndSet(
                        List.of(new Update<>(cellA, a0, a1), new Update<>(cellB, b0, b1)))),
            victimFailure,
            0);
    Thread rival =
        daemon(
            "rival",
            () -> {
              mcas.read(cellA); // meets the victim's descriptor and finishes the operation
              if (!mcas.compareAndSet(List.of(new Update<>(cellB, b1, b0)))) {
                throw new AssertionError("the rival's own change of B should succeed");
              }
            },
            rivalFailure,
            0);
    try {
      victim.start();
      awaitFrozen(gate, "the victim never reached its second placement");
      log.accept("victim: change A a0->a1 and B b0->b1; holds A, has read b0 in B, then freezes");
      rival.start();
      join(rival, "rival");
      log.accept("rival: finished the victim's operation (A=a1, B=b1), then wrote B back to b0");
    } finally {
      gate.release();
    }
    join(victim, "victim");
    rethrow(rivalFailure, "rival");
    rethrow(victimFailure, "victim");
    Object first = mcas.read(cellA);
    Object second = mcas.read(cellB);
    log.accept("victim resumed with its stale reading; final A=" + first + ", B=" + second);
    return new Stale(victimResult.get(), first, second, b0);
  }

  /**
   * What the crossed-order schedule produced.
   *
   * @param secondFailure what the second call threw, or null
   * @param secondResult what it returned if it finished
   * @param firstResult what the frozen first call returned after it resumed (null if it threw)
   */
  record Crossed(Throwable secondFailure, Boolean secondResult, Boolean firstResult) {}

  /**
   * Two operations change the same two cells and list them in opposite orders. The first lists A
   * then B and is frozen right after it places A. The second lists B then A.
   *
   * <p>With sorting both install A first: the second meets the first's descriptor in A, helps it to
   * the end, and its own call fails on the changed value. Without sorting the second places B, then
   * needs A, which the first holds; helping the first needs B, which the second holds; and so on
   * without end.
   *
   * @param factory the variant to run
   * @param log receives one line per step
   * @return how both calls ended
   */
  static Crossed crossed(Factory factory, Consumer<String> log) {
    var a0 = new Tag("a0");
    var a1 = new Tag("a1");
    var a2 = new Tag("a2");
    var b0 = new Tag("b0");
    var b1 = new Tag("b1");
    var b2 = new Tag("b2");
    var cellA = new Cell<Object>(a0);
    var cellB = new Cell<Object>(b0);
    var gate = new StallTest.Gate("mcas.afterInstall", 1);
    MultiCas mcas =
        factory.apply(point -> {
          if ("first".equals(Thread.currentThread().getName())) {
            gate.at(point);
          }
        });
    var firstResult = new AtomicReference<Boolean>();
    var secondResult = new AtomicReference<Boolean>();
    var firstFailure = new AtomicReference<Throwable>();
    var secondFailure = new AtomicReference<Throwable>();
    Thread first =
        daemon(
            "first",
            () ->
                firstResult.set(
                    mcas.compareAndSet(
                        List.of(new Update<>(cellA, a0, a1), new Update<>(cellB, b0, b1)))),
            firstFailure,
            SMALL_STACK);
    Thread second =
        daemon(
            "second",
            () ->
                secondResult.set(
                    mcas.compareAndSet(
                        List.of(new Update<>(cellB, b0, b2), new Update<>(cellA, a0, a2)))),
            secondFailure,
            SMALL_STACK);
    try {
      first.start();
      awaitFrozen(gate, "the first call never placed a descriptor");
      log.accept("first: A a0->a1 and B b0->b1, listed A then B; frozen with its descriptor in A");
      second.start();
      join(second, "second");
    } finally {
      gate.release();
    }
    join(first, "first");
    Throwable secondThrew = secondFailure.get();
    log.accept(
        "second: B b0->b2 and A a0->a2, listed B then A; "
            + (secondThrew == null
                ? "returned " + secondResult.get()
                : "died with " + secondThrew.getClass().getSimpleName()));
    return new Crossed(secondThrew, secondResult.get(), firstResult.get());
  }

  /**
   * Makes a daemon thread that records, rather than loses, anything its body throws.
   *
   * @param name the thread's name
   * @param body what the thread runs
   * @param failure receives what {@code body} threw
   * @param stackSize the requested stack size in bytes; 0 means the JVM's default
   * @return the thread, not yet started
   */
  static Thread daemon(
      String name, Runnable body, AtomicReference<Throwable> failure, long stackSize) {
    Thread thread =
        new Thread(
            null,
            () -> {
              try {
                body.run();
              } catch (Throwable t) {
                failure.set(t); // an AssertionError or StackOverflowError must not vanish
              }
            },
            name,
            stackSize);
    thread.setDaemon(true);
    return thread;
  }

  private static void awaitFrozen(StallTest.Gate gate, String message) {
    awaitFrozen(gate, message, WAIT);
  }

  /**
   * Waits up to {@code limit} for a thread to freeze at the gate; throws if none does.
   *
   * @param gate the gate to watch
   * @param message the failure message if none does
   * @param limit the longest to wait
   */
  static void awaitFrozen(StallTest.Gate gate, String message, Duration limit) {
    try {
      if (!gate.awaitFrozen(limit)) {
        throw new AssertionError(message);
      }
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

  /**
   * Fails on the calling thread if a helper thread threw.
   *
   * @param failure what the helper recorded, or empty
   * @param name what to call the helper
   * @throws AssertionError wrapping what it threw
   */
  static void rethrow(AtomicReference<Throwable> failure, String name) {
    Throwable t = failure.get();
    if (t != null) {
      throw new AssertionError(name + " failed: " + t, t);
    }
  }
}
