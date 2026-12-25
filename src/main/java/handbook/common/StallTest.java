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

    /** Waits until {@code maxFrozen} threads are frozen; returns false on timeout. */
    public boolean awaitFrozen(Duration timeout) throws InterruptedException {
      return frozen.await(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    /** Returns how many threads have reached the point so far, frozen or not. */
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
      if (!gate.awaitFrozen(timeout)) {
        throw new AssertionError("victims never reached the hook point");
      }
      try {
        Workers.run(others, timeout, id -> otherBody.run(victims + id));
        finished = true;
      } catch (AssertionError e) {
        if (e.getMessage() == null || !e.getMessage().startsWith("timed out")) {
          throw e;
        }
        finished = false;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    } finally {
      // Always unfreeze, even on failure, so no thread outlives the test.
      gate.release();
      joinAll(frozenThreads, timeout);
    }
    if (victimFailure.get() != null) {
      throw new AssertionError("victim failed: " + victimFailure.get(), victimFailure.get());
    }
    return finished;
  }

  private static void joinAll(Thread[] threads, Duration timeout) {
    for (Thread t : threads) {
      try {
        t.join(timeout);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
