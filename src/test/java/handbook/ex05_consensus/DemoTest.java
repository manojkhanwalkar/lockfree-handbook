package handbook.ex05_consensus;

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
  void raceUsesAtLeastTwoThreadsEvenWhenOneIsConfigured() {
    String old = System.getProperty("handbook.threads");
    System.setProperty("handbook.threads", "1");
    try {
      assertEquals(2, Demo.raceThreads());
    } finally {
      if (old == null) {
        System.clearProperty("handbook.threads");
      } else {
        System.setProperty("handbook.threads", old);
      }
    }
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
}
