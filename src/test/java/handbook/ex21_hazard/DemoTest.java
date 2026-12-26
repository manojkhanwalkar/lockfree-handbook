package handbook.ex21_hazard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DemoTest {
  /** A failed check makes run() return false, not exit. */
  @Test
  void demoRunsAndItsChecksPass() {
    assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(30), Demo::run));
  }

  /** The demo ends the process only on failure, so returning is a pass. */
  @Test
  void mainReturnsWhenEveryCheckPasses() {
    assertTimeoutPreemptively(Duration.ofSeconds(30), () -> Demo.main(new String[0]));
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
