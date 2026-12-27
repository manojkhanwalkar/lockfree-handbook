package handbook.ex21_hazard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Hook;
import handbook.common.StallTest;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The schedule's own error paths: each failure must be a named assertion, never a hang. */
class ScheduleTest {
  /** A domain whose protect throws for one thread id and otherwise defers to the real one. */
  private static final class Throwing extends HazardDomain<HazardStack.Node> {
    private final int victim;

    Throwing(int victim, int threads, HazardDomain.Recycler<HazardStack.Node> r, Hook hook) {
      super(threads, 1, r, hook);
      this.victim = victim;
    }

    @Override
    public HazardStack.Node protect(int me, int slot, AtomicReference<HazardStack.Node> source) {
      if (me == victim) {
        throw new AssertionError("boom in thread " + me);
      }
      return super.protect(me, slot, source);
    }
  }

  @Test
  void failingRivalIsReportedByName() {
    // protect throws for thread 1, the rival (the prefill only pushes, which never protects).
    // The victim stays frozen at the gate until the finally block releases it.
    var error =
        assertThrows(
            AssertionError.class,
            () ->
                Schedule.run(
                    (threads, slots, recycler, hook) -> new Throwing(1, threads, recycler, hook),
                    false,
                    line -> {}));
    assertTrue(error.getMessage().startsWith("rival failed"), error.getMessage());
  }

  @Test
  void victimThatNeverReachesTheGateIsReportedByName() {
    // protect throws for thread 0, so the victim dies before the pause point and never freezes.
    var error =
        assertThrows(
            AssertionError.class,
            () ->
                Schedule.run(
                    (threads, slots, recycler, hook) -> new Throwing(0, threads, recycler, hook),
                    false,
                    line -> {}));
    assertTrue(error.getMessage().contains("never reached"), error.getMessage());
  }

  @Test
  void daemonRecordsWhatTheBodyThrows() throws InterruptedException {
    var failure = new AtomicReference<Throwable>();
    Thread t =
        Schedule.daemon(
            "x",
            () -> {
              throw new AssertionError("inside");
            },
            failure);
    t.start();
    t.join(5_000);
    assertTrue(t.isDaemon());
    assertTrue(failure.get() instanceof AssertionError);
    assertEquals("inside", failure.get().getMessage());
  }

  @Test
  void joinNamesThreadThatDoesNotFinish() {
    var block = new CountDownLatch(1);
    Thread t =
        Schedule.daemon(
            "stuck",
            () -> {
              try {
                block.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            },
            new AtomicReference<>());
    try {
      t.start();
      var error =
          assertThrows(
              AssertionError.class, () -> Schedule.join(t, "stuck", Duration.ofMillis(50)));
      assertTrue(error.getMessage().contains("stuck did not finish"), error.getMessage());
    } finally {
      block.countDown(); // always release, so the helper ends
    }
  }

  @Test
  void interruptedWaitsBecomeNamedFailuresAndKeepTheFlag() {
    var gate = new StallTest.Gate("p", 1);
    Thread.currentThread().interrupt();
    var first = assertThrows(AssertionError.class, () -> Schedule.awaitFrozen(gate));
    assertTrue(Thread.interrupted(), "the interrupt flag should be restored");
    assertEquals("interrupted", first.getMessage());
    // A live thread, so that join really waits (join returns at once for a finished thread).
    var block = new CountDownLatch(1);
    Thread other =
        Schedule.daemon(
            "other",
            () -> {
              try {
                block.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            },
            new AtomicReference<>());
    try {
      other.start();
      Thread.currentThread().interrupt();
      var second = assertThrows(AssertionError.class, () -> Schedule.join(other, "other"));
      assertTrue(Thread.interrupted(), "the interrupt flag should be restored");
      assertEquals("interrupted", second.getMessage());
      assertSame(first.getClass(), second.getClass());
    } finally {
      block.countDown();
    }
  }
}
