package handbook.ex12_elimination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Hook;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/** The test helpers' own failure paths, which no other test reaches deterministically. */
class ForcedCollisionTest {
  @Test
  void awaitWaitingGivesUpAtTheDeadline() {
    var collision = new ForcedCollision<Integer>(0, Hook.NONE);
    assertFalse(collision.awaitWaiting(1, Duration.ofMillis(20)));
    collision.at("exchange.waiting");
    assertTrue(collision.awaitWaiting(1, Duration.ofSeconds(1)));
  }

  @Test
  void unknownPointsAreForwardedAndIgnored() {
    var seen = new java.util.ArrayList<String>();
    var collision = new ForcedCollision<Integer>(0, seen::add);
    collision.at("other");
    assertEquals(java.util.List.of("other"), seen);
  }

  @Test
  void taskRethrowsTheBodysFailure() {
    var task = new ForcedCollision.Task("boom", () -> fail());
    var error = assertThrows(AssertionError.class, () -> task.await(Duration.ofSeconds(5)));
    assertTrue(error.getMessage().contains("boom"), error.getMessage());
  }

  @Test
  void taskStillRunningIsReported() {
    var gate = new CountDownLatch(1);
    var task =
        new ForcedCollision.Task(
            "slow",
            () -> {
              try {
                gate.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    var error = assertThrows(AssertionError.class, () -> task.await(Duration.ofMillis(20)));
    assertTrue(error.getMessage().contains("still running"), error.getMessage());
    gate.countDown();
    task.await(Duration.ofSeconds(5));
  }

  @Test
  void interruptedAwaitIsReportedAndKeepsTheFlag() {
    var gate = new CountDownLatch(1);
    var task = new ForcedCollision.Task("waits", () -> sleepUntil(gate));
    Thread.currentThread().interrupt();
    try {
      var error = assertThrows(AssertionError.class, () -> task.await(Duration.ofSeconds(5)));
      assertTrue(error.getMessage().contains("interrupted"), error.getMessage());
      assertTrue(Thread.interrupted(), "the interrupt flag must be restored");
    } finally {
      gate.countDown();
    }
    task.await(Duration.ofSeconds(5));
  }

  private static void sleepUntil(CountDownLatch gate) {
    try {
      gate.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void fail() {
    throw new AssertionError("inner failure");
  }
}
