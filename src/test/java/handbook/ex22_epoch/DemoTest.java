package handbook.ex22_epoch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class DemoTest {
  private static final Duration LIMIT = Duration.ofSeconds(30);

  /** A failed check makes run() return false, not exit. */
  @Test
  void demoRunsAndItsChecksPass() {
    assertTrue(assertTimeoutPreemptively(LIMIT, Demo::run));
  }

  @Test
  void failedCheckIsReportedAsFalseNotAnExit() {
    assertTimeoutPreemptively(
        LIMIT,
        (Executable)
            () -> {
              assertFalse(Demo.guarded(() -> Demo.check(false, "boom")));
              assertTrue(Demo.guarded(() -> Demo.check(true, "fine")));
              assertThrows(AssertionError.class, () -> Demo.check(false, "boom"));
            });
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
  void oneConfiguredThreadStillRunsTheScenarios() {
    String old = System.getProperty("handbook.threads");
    System.setProperty("handbook.threads", "1");
    try {
      assertEquals(2, Demo.demoThreads());
      assertTrue(assertTimeoutPreemptively(LIMIT, () -> Demo.guarded(Demo::frozenReader)));
      assertTrue(assertTimeoutPreemptively(LIMIT, () -> Demo.guarded(Demo::randomLoad)));
    } finally {
      if (old == null) {
        System.clearProperty("handbook.threads");
      } else {
        System.setProperty("handbook.threads", old);
      }
    }
  }
}
