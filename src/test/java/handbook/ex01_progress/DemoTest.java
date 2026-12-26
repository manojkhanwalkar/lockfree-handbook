package handbook.ex01_progress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.ex01_progress.StablePair.Pair;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DemoTest {
  /** The demo checks its own results; a failed check makes run() return false, not exit. */
  @Test
  void demoRunsAndItsChecksPass() {
    assertTrue(Demo.run());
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
  void stuckReadIsReportedAsNullInsteadOfHanging() {
    CountDownLatch never = new CountDownLatch(1);
    StablePair stuck =
        new StablePair(point -> {
          try {
            never.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    assertNull(Demo.readWithin(stuck, Duration.ofMillis(100)));
    never.countDown();
    assertEquals(new Pair(0, 0), Demo.readWithin(new StablePair(), Duration.ofSeconds(10)));
  }
}
