package handbook.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WorkersTest {
  @Test
  void runsEveryWorkerOnceAndReportsElapsedTime() {
    AtomicInteger sum = new AtomicInteger();
    Duration took = Workers.run(4, Duration.ofSeconds(10), sum::addAndGet);
    assertEquals(0 + 1 + 2 + 3, sum.get());
    assertTrue(took.toNanos() >= 0);
  }

  @Test
  void rethrowsTheFirstFailure() {
    AssertionError e =
        assertThrows(
            AssertionError.class,
            () ->
                Workers.run(
                    3,
                    Duration.ofSeconds(10),
                    id -> {
                      if (id == 1) {
                        throw new IllegalStateException("boom");
                      }
                    }));
    assertTrue(e.getMessage().contains("boom"));
  }

  @Test
  void timesOutAndDumpsStacksWhenWorkerIsStuck() {
    CountDownLatch never = new CountDownLatch(1);
    AssertionError e =
        assertThrows(
            AssertionError.class,
            () -> Workers.run(2, Duration.ofMillis(200), id -> never.await()));
    assertTrue(e.getMessage().startsWith("timed out"));
    never.countDown();
  }

  @Test
  void neverReportsFalseTimeoutForQuickWorkers() {
    // Regression: waiting with Thread.join occasionally returned early (about 1 run in 3,000),
    // which
    // looked like a timeout. Workers now waits on a completion latch.
    for (int i = 0; i < 5_000; i++) {
      Workers.run(4, Duration.ofSeconds(30), id -> {});
    }
  }

  @Test
  void interruptedCallerFailsFastAndKeepsTheInterruptFlag() {
    Thread.currentThread().interrupt();
    try {
      assertThrows(AssertionError.class, () -> Workers.run(1, Duration.ofSeconds(5), id -> {}));
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted(); // clear the flag so later tests are unaffected
    }
  }

  @Test
  void failureIsReportedEvenWhenTheOtherWorkersThenHang() {
    CountDownLatch never = new CountDownLatch(1);
    AssertionError e =
        assertThrows(
            AssertionError.class,
            () ->
                Workers.run(
                    2,
                    Duration.ofMillis(500),
                    id -> {
                      if (id == 0) {
                        throw new IllegalStateException("root cause");
                      }
                      never.await(); // waits for the worker that failed
                    }));
    never.countDown();
    assertFalse(e instanceof Workers.TimeoutError, "the failure was reported as a mere timeout");
    assertTrue(e.getMessage().contains("root cause"), e.getMessage());
  }
}
