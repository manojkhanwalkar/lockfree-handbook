package handbook.ex12_elimination;

import handbook.common.Hook;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A {@link Hook} that makes a collision happen on purpose, for the demo and the tests. When a
 * thread has called {@link #arm()}, its next {@code push.beforeCas} or {@code pop.beforeCas} first
 * pushes a rival value, which moves the top, so that thread's CAS must fail and it must visit the
 * array. It also counts threads that start waiting there, so a test can start the partner only once
 * someone is waiting.
 *
 * @param <T> the element type
 */
final class ForcedCollision<T> implements Hook {
  private final T rival;
  private final Hook next;
  private final AtomicReference<EliminationStack<T>> stack = new AtomicReference<>();
  private final ThreadLocal<Boolean> armed = ThreadLocal.withInitial(() -> false);
  private final AtomicInteger waiting = new AtomicInteger();

  /**
   * Creates the hook.
   *
   * @param rival the value pushed to move the top
   * @param next another hook called after this one (use {@link Hook#NONE} for none)
   */
  ForcedCollision(T rival, Hook next) {
    this.rival = rival;
    this.next = next;
  }

  /**
   * Binds the stack that the rival value is pushed to.
   *
   * @param target the stack under test; set it before any thread calls {@link #arm()}
   */
  void bind(EliminationStack<T> target) {
    stack.set(target);
  }

  /** Makes the calling thread's next top CAS fail once. */
  void arm() {
    armed.set(true);
  }

  /**
   * Waits until {@code count} threads have started waiting in the array.
   *
   * @param count the number of waits to see, counted since this hook was created
   * @param timeout the longest to wait
   * @return false if the timeout passed first
   */
  boolean awaitWaiting(int count, Duration timeout) {
    long end = System.nanoTime() + timeout.toNanos();
    while (waiting.get() < count) {
      if (System.nanoTime() - end >= 0) {
        return false;
      }
      Thread.onSpinWait(); // a poll with a deadline, never an unbounded wait
    }
    return true;
  }

  @Override
  public void at(String point) {
    switch (point) {
      case "push.beforeCas", "pop.beforeCas" -> {
        if (armed.get()) {
          armed.set(false); // the rival's own hook call must not interfere again
          stack.get().push(rival);
        }
      }
      case "exchange.waiting" -> waiting.incrementAndGet();
      default -> {}
    }
    next.at(point);
  }

  /** A helper thread that records any failure, so a test can rethrow it on the test thread. */
  static final class Task {
    private final Thread thread;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    /**
     * Starts a daemon thread that runs {@code body}.
     *
     * @param name the thread's name, used in failure messages
     * @param body what the thread runs
     */
    Task(String name, Runnable body) {
      thread =
          new Thread(
              () -> {
                try {
                  body.run();
                } catch (Throwable t) {
                  failure.set(t); // includes AssertionError, which crosses threads this way
                }
              },
              name);
      thread.setDaemon(true);
      thread.start();
    }

    /**
     * Waits up to {@code timeout}; fails if the thread is still alive or it threw.
     *
     * @param timeout the longest to wait
     */
    void await(Duration timeout) {
      try {
        thread.join(timeout.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted", e);
      }
      if (thread.isAlive()) {
        throw new AssertionError("thread " + thread.getName() + " still running");
      }
      Throwable t = failure.get();
      if (t != null) {
        throw new AssertionError("thread " + thread.getName() + " failed: " + t, t);
      }
    }
  }
}
