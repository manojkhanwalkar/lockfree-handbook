package handbook.ex20_scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Workers;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TerminationDetectorTest {
  @Test
  void startsDoneAndIsNotDoneWhileOneUnitIsCounted() {
    var detector = new TerminationDetector();
    assertTrue(detector.isDone(), "nothing counted yet");
    detector.beforeVisible();
    assertFalse(detector.isDone(), "one unit is outstanding");
    assertEquals(1, detector.outstanding());
  }

  @Test
  void onlyTheReleaseThatReachesZeroReportsIt() {
    var detector = new TerminationDetector();
    detector.beforeVisible();
    detector.beforeVisible();
    assertFalse(detector.afterFinished(), "one unit is still outstanding");
    assertTrue(detector.afterFinished(), "the last release reaches zero");
    assertTrue(detector.isDone());
  }

  @Test
  void releasingMoreThanWasCountedFailsAndLeavesZero() {
    var detector = new TerminationDetector();
    assertThrows(IllegalStateException.class, detector::afterFinished);
    assertEquals(0, detector.outstanding(), "the failed release must not leave the count negative");
  }

  @Test
  void exactlyOneThreadSeesZeroUnderContention() {
    var detector = new TerminationDetector();
    int threads = Config.threads();
    int rounds = 20_000;
    for (int i = 0; i < threads; i++) {
      detector.beforeVisible();
    }
    var zeros = new AtomicInteger();
    Workers.run(
        threads,
        Duration.ofSeconds(30),
        id -> {
          // Each thread holds one counted unit; it counts and releases extra units around it, so
          // the count never reaches zero until every thread releases its own unit at the end.
          for (int i = 0; i < rounds; i++) {
            detector.beforeVisible();
            if (detector.afterFinished()) {
              zeros.incrementAndGet();
            }
          }
          if (detector.afterFinished()) {
            zeros.incrementAndGet();
          }
        });
    assertEquals(1, zeros.get(), "exactly the last release reports zero");
    assertTrue(detector.isDone());
  }
}
