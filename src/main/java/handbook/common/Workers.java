package handbook.common;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs N threads together, with a timeout.
 *
 * <p>All threads wait at a starting gate and are released at once, so they really overlap. The
 * first failure thrown by any thread is rethrown to the caller. If the timeout expires, the stack
 * of every worker is printed (the quickest way to see which thread is stuck where) before the call
 * fails. This is test infrastructure and may block.
 */
public final class Workers {
  private Workers() {}

  /**
   * Thrown when the workers did not all finish in time; callers can tell it from a real failure.
   */
  public static final class TimeoutError extends AssertionError {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message says what timed out
     */
    TimeoutError(String message) {
      super(message);
    }
  }

  /** The body each worker runs; may throw. */
  @FunctionalInterface
  public interface Body {
    /**
     * Runs one worker.
     *
     * @param id the worker's index {@code 0..n-1}
     * @throws Exception any failure, which {@link Workers#run} rethrows to the caller
     */
    void run(int id) throws Exception;
  }

  /**
   * Runs {@code n} workers to completion.
   *
   * @param n the number of threads
   * @param timeout the longest to wait for all of them
   * @param body the work each thread does
   * @return how long the run took, from release of the gate to the last thread finishing
   * @throws TimeoutError if the timeout expires and no worker has failed
   * @throws AssertionError if a worker throws, also when the others then never finish
   */
  public static Duration run(int n, Duration timeout, Body body) {
    CountDownLatch ready = new CountDownLatch(n);
    CountDownLatch go = new CountDownLatch(1);
    // Counted down by each worker as its last act, so the caller waits on one latch, not on join.
    CountDownLatch done = new CountDownLatch(n);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    List<Thread> threads = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      int id = i;
      Thread t =
          new Thread(
              () -> {
                ready.countDown();
                try {
                  go.await();
                  body.run(id);
                } catch (Throwable e) {
                  // Keep only the first failure; later ones are usually consequences of it.
                  failure.compareAndSet(null, e);
                } finally {
                  done.countDown();
                }
              },
              "worker-" + i);
      t.setDaemon(true);
      threads.add(t);
      t.start();
    }
    try {
      ready.await();
      long start = System.nanoTime();
      go.countDown();
      if (!done.await(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
        dumpStacks(threads);
        Throwable early = failure.get();
        if (early != null) {
          // One worker failed and the rest hung, most likely because of it: report the cause.
          throw new AssertionError(
              "worker failed: " + early + "; others still ran after " + timeout, early);
        }
        throw new TimeoutError("timed out after " + timeout + "; stacks dumped above");
      }
      Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
      Throwable first = failure.get();
      if (first != null) {
        throw new AssertionError("worker failed: " + first, first);
      }
      return elapsed;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while waiting for workers", e);
    }
  }

  /** Prints the stack of each worker thread to stderr, to show where a timed-out run is stuck. */
  private static void dumpStacks(List<Thread> threads) {
    for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
      if (threads.contains(e.getKey())) {
        System.err.println("--- " + e.getKey().getName() + " (" + e.getKey().getState() + ")");
        for (StackTraceElement frame : e.getValue()) {
          System.err.println("    at " + frame);
        }
      }
    }
  }
}
