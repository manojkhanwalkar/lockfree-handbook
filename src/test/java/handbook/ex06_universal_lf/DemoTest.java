package handbook.ex06_universal_lf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DemoTest {
  /** The demo checks its own results; a failed check makes run() return false, not exit. */
  @Test
  void demoRunsAndItsChecksPass() {
    assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(30), Demo::run));
  }

  @Test
  void failedCheckIsReportedAsFalseNotAnExit() {
    assertFalse(Demo.guarded(() -> Demo.check(false, "boom")));
    assertTrue(Demo.guarded(() -> Demo.check(true, "fine")));
    assertThrows(AssertionError.class, () -> Demo.check(false, "boom"));
  }

  @Test
  void finishExitsWithOneOnlyOnFailure() {
    AtomicInteger status = new AtomicInteger(-1);
    Demo.finish(true, status::set);
    assertEquals(-1, status.get());
    Demo.finish(false, status::set);
    assertEquals(1, status.get());
  }

  @Test
  void interruptedWaitsBecomeAssertionFailuresAndKeepTheFlag() {
    var gate = new handbook.common.StallTest.Gate("x", 1);
    Thread.currentThread().interrupt();
    try {
      assertThrows(AssertionError.class, () -> Demo.awaitFrozen(gate));
      assertTrue(Thread.interrupted(), "the interrupt flag is restored");
      // A live thread, so that join really waits (and so notices the interrupt).
      var hold = new java.util.concurrent.CountDownLatch(1);
      Thread live =
          new Thread(() -> {
            try {
              hold.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          });
      live.setDaemon(true);
      live.start();
      try {
        Thread.currentThread().interrupt();
        assertThrows(AssertionError.class, () -> Demo.finished(live));
      } finally {
        hold.countDown();
      }
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void finishedReportsAnEndedThread() throws Exception {
    Thread t = new Thread(() -> {});
    t.start();
    assertTrue(Demo.finished(t));
  }
}
