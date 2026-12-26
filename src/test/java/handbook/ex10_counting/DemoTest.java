package handbook.ex10_counting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Runs the demo's scenarios once; {@code main} exits non-zero only when this returns false. */
class DemoTest {
  @Test
  void demoRunsAndItsChecksPass() {
    assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(60), Demo::run));
  }

  @Test
  void interruptedScenarioFailsCleanlyAndKeepsTheFlag() {
    Thread.currentThread().interrupt();
    try {
      assertThrows(AssertionError.class, Demo::notLinearizable);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted(); // clear the flag for later tests
    }
  }

  @Test
  void helperThreadFailureIsCapturedSoTheCauseIsNamed() {
    Throwable[] failure = new Throwable[1];
    Demo.followUpCalls(null, new long[2], failure).run();
    assertTrue(failure[0] instanceof NullPointerException);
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
