package handbook.ex22_epoch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.StallTest;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** The helper's own failure paths: a broken schedule must fail loudly, never hang. */
class ScheduleTest {
  private static final Duration LIMIT = Duration.ofSeconds(30);

  private static AssertionError failure(Executable body) {
    return assertTimeoutPreemptively(
        LIMIT,
        () -> {
          AssertionError e = assertThrows(AssertionError.class, body);
          return e;
        });
  }

  @Test
  void daemonRecordsWhatItsBodyThrows() {
    assertTimeoutPreemptively(
        LIMIT,
        (Executable)
            () -> {
              var failure = new AtomicReference<Throwable>();
              Thread t =
                  Schedule.daemon(
                      "thrower",
                      () -> {
                        throw new AssertionError("inside");
                      },
                      failure);
              assertTrue(t.isDaemon());
              t.start();
              Schedule.join(t, "thrower");
              assertInstanceOf(AssertionError.class, failure.get());
            });
  }

  @Test
  void joinFailsWhenTheThreadStaysAlive() {
    var release = new CountDownLatch(1);
    Thread t =
        Schedule.daemon(
            "stuck",
            () -> {
              try {
                release.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            },
            new AtomicReference<>());
    t.start();
    try {
      AssertionError e = failure(() -> Schedule.join(t, "stuck", Duration.ofMillis(50)));
      assertTrue(e.getMessage().contains("stuck"), e.getMessage());
    } finally {
      release.countDown();
    }
  }

  @Test
  void joinAndAwaitFrozenReportAnInterruptAndKeepTheFlag() {
    // The whole body runs on the timeout's own thread, so interrupting "self" cannot touch JUnit.
    assertTimeoutPreemptively(
        LIMIT,
        (Executable)
            () -> {
              var release = new CountDownLatch(1);
              Thread t =
                  Schedule.daemon(
                      "alive",
                      () -> {
                        try {
                          release.await();
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                      },
                      new AtomicReference<>());
              t.start();
              var gate = new StallTest.Gate("never", 1);
              try {
                Thread.currentThread().interrupt();
                AssertionError e = assertThrows(AssertionError.class, () -> Schedule.join(t, "x"));
                assertEquals("interrupted", e.getMessage());
                assertTrue(Thread.interrupted(), "the flag must be kept (and is cleared here)");
              } finally {
                release.countDown();
              }
              Thread.currentThread().interrupt();
              AssertionError e =
                  assertThrows(AssertionError.class, () -> Schedule.awaitFrozen(gate));
              assertEquals("interrupted", e.getMessage());
              assertTrue(Thread.interrupted(), "the interrupt flag must be kept (and is cleared)");
              assertFalse(Thread.currentThread().isInterrupted());
            });
  }

  @Test
  void failureInRivalIsReported() {
    EpochStack.DomainFactory failingRetire =
        (threads, batch, limit, recycler, hook) ->
            new EpochDomain<>(threads, batch, limit, recycler, hook) {
              @Override
              public void retire(int me, EpochStack.Node node) {
                throw new IllegalStateException("retire failed");
              }
            };
    AssertionError e = failure(() -> Schedule.run(failingRetire, line -> {}));
    assertTrue(e.getMessage().contains("rival failed"), e.getMessage());
  }

  @Test
  void failureInHookIsReportedAndReaderNeverStarts() {
    EpochStack.DomainFactory failingAdvance =
        (threads, batch, limit, recycler, hook) ->
            new EpochDomain<>(threads, batch, limit, recycler, hook) {
              @Override
              public long tryAdvance(int me) {
                throw new IllegalStateException("advance failed");
              }
            };
    AssertionError e = failure(() -> Schedule.run(failingAdvance, line -> {}));
    assertTrue(e.getMessage().contains("hook failed"), e.getMessage());
  }
}
