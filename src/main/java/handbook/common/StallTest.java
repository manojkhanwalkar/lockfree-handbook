package handbook.common;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Makes a progress guarantee visible by freezing threads at a named {@link Hook} point.
 *
 * <p>Typical use: freeze one thread after it links a node but before it swings {@code tail}, then
 * require the other threads to finish a fixed number of calls within the timeout. A second variant
 * freezes all but one thread. A stall test can <em>refute</em> a progress claim (a lock-based
 * structure times out) but it can never prove one, and it cannot tell wait-free from lock-free;
 * wait-free examples therefore also assert a step bound.
 */
public final class StallTest {
  private StallTest() {}

  /**
   * A hook that freezes up to {@code maxFrozen} threads the first time they reach one named point.
   * Threads arriving after the quota is used up, and every other point, pass straight through.
   */
  public static final class Gate implements Hook {
    private final String point;
    private final int maxFrozen;
    private final AtomicInteger arrived = new AtomicInteger();
    private final CountDownLatch frozen;
    private final CountDownLatch release = new CountDownLatch(1);

    /**
     * Creates a gate.
     *
     * @param point the hook point to freeze at
     * @param maxFrozen how many threads to freeze
     */
    public Gate(String point, int maxFrozen) {
      this.point = point;
      this.maxFrozen = maxFrozen;
      this.frozen = new CountDownLatch(maxFrozen);
    }

    @Override
    public void at(String reached) {
      if (!point.equals(reached)) {
        return;
      }
      // The counter hands each arriving thread a ticket; only the first maxFrozen are frozen.
      if (arrived.incrementAndGet() > maxFrozen) {
        return;
      }
      frozen.countDown();
      try {
        // Blocking here is the whole point: this thread is "stalled at the worst moment".
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    /**
     * Returns how many threads this gate freezes.
     *
     * @return the number given at construction
     */
    public int maxFrozen() {
      return maxFrozen;
    }

    /**
     * Waits until {@code maxFrozen} threads are frozen; returns false on timeout.
     *
     * @param timeout the longest to wait
     * @return true once they are; false on timeout
     * @throws InterruptedException if the waiting thread is interrupted
     */
    public boolean awaitFrozen(Duration timeout) throws InterruptedException {
      return frozen.await(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * Returns how many threads have reached the point so far, frozen or not.
     *
     * @return the count of arrivals; a thread that arrives twice counts twice
     */
    public int arrivals() {
      return arrived.get();
    }

    /** Lets every frozen thread continue. */
    public void release() {
      release.countDown();
    }
  }

  /**
   * Freezes {@code victims} threads running {@code victimBody}, then checks that {@code others}
   * threads each finish {@code otherBody} within the timeout.
   *
   * @param gate the gate the structure under test was built with
   * @param victims how many threads to freeze at the gate
   * @param victimBody what a victim does; it must reach the gate's point
   * @param others how many threads must still finish
   * @param otherBody what each of them does
   * @param timeout how long the others get
   * @return true if the others finished (the structure kept making progress), false if they timed
   *     out. Frozen threads are always released and joined before returning.
   */
  public static boolean othersFinish(
      Gate gate,
      int victims,
      Workers.Body victimBody,
      int others,
      Workers.Body otherBody,
      Duration timeout) {
    return othersFinish(gate, victims, victimBody, others, otherBody, timeout, timeout);
  }

  /**
   * Like {@link #othersFinish(Gate, int, Workers.Body, int, Workers.Body, Duration)} with a
   * separate, usually longer, wait for the victims to reach the gate, so a short {@code timeout}
   * for a blocking structure cannot fail the freeze on a loaded machine.
   *
   * @param gate the gate the victims freeze at
   * @param victims how many threads to freeze; must equal the gate's quota
   * @param victimBody what each victim runs, with ids {@code 0..victims-1}
   * @param others how many threads must still finish
   * @param otherBody what each of them runs, with ids from {@code victims} upwards
   * @param freezeTimeout how long the victims get to reach the hook point
   * @param timeout how long the others get; each released victim gets the longer of the two waits
   * @return as for the shorter overload
   * @throws AssertionError if a victim never reaches the point, fails, or does not finish after its
   *     release, or if one of the others fails
   */
  public static boolean othersFinish(
      Gate gate,
      int victims,
      Workers.Body victimBody,
      int others,
      Workers.Body otherBody,
      Duration freezeTimeout,
      Duration timeout) {
    if (victims != gate.maxFrozen()) {
      throw new IllegalArgumentException(
          "victims (" + victims + ") must equal the gate's quota (" + gate.maxFrozen() + ")");
    }
    Thread[] frozenThreads = new Thread[victims];
    AtomicReference<Throwable> victimFailure = new AtomicReference<>();
    for (int i = 0; i < victims; i++) {
      int id = i;
      frozenThreads[i] =
          new Thread(
              () -> {
                try {
                  victimBody.run(id);
                } catch (Throwable e) {
                  victimFailure.compareAndSet(null, e);
                }
              },
              "victim-" + i);
      frozenThreads[i].setDaemon(true);
      frozenThreads[i].start();
    }
    boolean finished;
    try {
      if (!gate.awaitFrozen(freezeTimeout)) {
        // A victim that died before the gate explains the missing arrival better than a timeout.
        Throwable early = victimFailure.get();
        throw new AssertionError(
            early != null
                ? "a victim failed before reaching the hook point: " + early
                : "victims never reached the hook point",
            early);
      }
      try {
        Workers.run(others, timeout, id -> otherBody.run(victims + id));
        finished = true;
      } catch (Workers.TimeoutError e) {
        finished = false;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    } finally {
      // Always unfreeze, even on failure, so no thread outlives the test.
      gate.release();
      // The longer of the two waits: a short timeout meant for a blocking structure must not make a
      // released victim look stuck on a loaded machine.
      joinAll(frozenThreads, freezeTimeout.compareTo(timeout) > 0 ? freezeTimeout : timeout);
    }
    if (victimFailure.get() != null) {
      throw new AssertionError("victim failed: " + victimFailure.get(), victimFailure.get());
    }
    for (Thread t : frozenThreads) {
      if (t.isAlive()) {
        // Released but still running: the structure lost the thaw, which is a defect of its own.
        throw new AssertionError(t.getName() + " did not finish after it was released");
      }
    }
    return finished;
  }

  /** Joins every thread, still joining all of them if the caller is interrupted meanwhile. */
  private static void joinAll(Thread[] threads, Duration timeout) {
    // Clear a pending interrupt so every victim is still joined, then restore it.
    boolean wasInterrupted = Thread.interrupted();
    for (Thread t : threads) {
      long end = System.nanoTime() + timeout.toNanos();
      long left = timeout.toNanos();
      while (left > 0 && t.isAlive()) {
        try {
          t.join(Duration.ofNanos(left));
        } catch (InterruptedException e) {
          // Keep waiting: a victim we stop waiting for would be reported as stuck.
          wasInterrupted = true;
        }
        left = end - System.nanoTime();
      }
    }
    if (wasInterrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
