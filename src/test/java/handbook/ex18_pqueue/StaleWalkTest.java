package handbook.ex18_pqueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.History;
import handbook.common.LinChecker;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The non-linearizable history is reproduced every time, and the checker's model is sound. */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StaleWalkTest {
  @Test
  void staleWalkIsNotLinearizable() throws InterruptedException {
    for (int round = 0; round < 25; round++) {
      var outcome = StaleWalk.run();
      assertEquals(List.of(3, 9), outcome.results(), "round " + round);
      assertEquals(List.of(1), outcome.left(), "round " + round);
      assertFalse(outcome.linearizable(), "round " + round);
    }
  }

  /**
   * The same model accepts a sequential history of the same queue, so the model is not the cause.
   */
  @Test
  void modelAcceptsSequentialHistory() {
    var queue = new SkipListPriorityQueue<Integer>();
    var history = new History(1);
    history.record(
        0,
        new StaleWalk.Add(3),
        () -> {
          queue.add(3, 3);
          return null;
        });
    history.record(
        0,
        new StaleWalk.Add(1),
        () -> {
          queue.add(1, 1);
          return null;
        });
    assertEquals(1, history.record(0, new StaleWalk.RemoveMin(), queue::removeMin));
    assertEquals(3, history.record(0, new StaleWalk.RemoveMin(), queue::removeMin));
    assertEquals(null, history.record(0, new StaleWalk.RemoveMin(), queue::removeMin));
    assertTrue(LinChecker.isLinearizable(history.calls(), StaleWalk.MODEL));
  }

  /**
   * The legal sequential history of the stale-walk calls, built the same way (setup add recorded):
   * the model accepts it, so the rejection of the stale walk is the history's fault, not the
   * model's.
   */
  @Test
  void modelAcceptsLegalOrderOfTheStaleWalkCalls() {
    var queue = new SkipListPriorityQueue<Integer>();
    var history = new History(1);
    history.record(
        0,
        new StaleWalk.Add(3),
        () -> {
          queue.add(3, 3);
          return null;
        });
    assertEquals(3, history.record(0, new StaleWalk.RemoveMin(), queue::removeMin));
    history.record(
        0,
        new StaleWalk.Add(1),
        () -> {
          queue.add(1, 1);
          return null;
        });
    assertEquals(1, history.record(0, new StaleWalk.RemoveMin(), queue::removeMin));
    history.record(
        0,
        new StaleWalk.Add(9),
        () -> {
          queue.add(9, 9);
          return null;
        });
    assertTrue(LinChecker.isLinearizable(history.calls(), StaleWalk.MODEL));
    // Without the recorded setup add the same removeMin->3 is rejected: the trap the setup avoids.
    var unrecorded = new History(1);
    unrecorded.record(0, new StaleWalk.RemoveMin(), () -> 3);
    assertFalse(LinChecker.isLinearizable(unrecorded.calls(), StaleWalk.MODEL));
  }

  /** A wrong result is rejected by the model: removeMin returning 3 while 1 is queued. */
  @Test
  void modelRejectsWrongSequentialResult() {
    var history = new History(1);
    history.record(0, new StaleWalk.Add(3), () -> null);
    history.record(0, new StaleWalk.Add(1), () -> null);
    history.record(0, new StaleWalk.RemoveMin(), () -> 3);
    assertFalse(LinChecker.isLinearizable(history.calls(), StaleWalk.MODEL));
    var emptyWrong = new History(1);
    emptyWrong.record(0, new StaleWalk.Add(3), () -> null);
    emptyWrong.record(0, new StaleWalk.RemoveMin(), () -> null);
    assertFalse(LinChecker.isLinearizable(emptyWrong.calls(), StaleWalk.MODEL));
  }
}
