package handbook.ex24_mcas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.StallTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The scripted schedules on the correct class and on each broken variant. */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScheduleTest {
  private static final Duration LIMIT = Duration.ofSeconds(60);

  @Test
  void rivalFinishesTheFrozenCallsOperation() {
    List<String> log = new ArrayList<>();
    var h = assertTimeoutPreemptively(LIMIT, () -> Schedule.helping(log::add));
    assertEquals("a1", h.rivalSaw().toString());
    assertTrue(h.rivalSecond());
    assertTrue(h.victimResult());
    assertEquals("a1", h.first().toString());
    assertEquals("b2", h.second().toString());
    assertEquals(3, h.installs(), "victim A, rival B, rival's own placement");
    assertEquals(3, log.size());
  }

  @Test
  void slowHelperCannotReinstallFinishedOperation() {
    var s = assertTimeoutPreemptively(LIMIT, () -> Schedule.slowHelper(MultiCas::new, x -> {}));
    assertTrue(s.victimResult());
    assertEquals("a1", s.first().toString());
    assertEquals(s.secondExpected(), s.second(), "B must keep the rival's write back to b0");
  }

  @Test
  void withoutTheConditionalInstallTheFinishedOperationOverwritesNewerData() {
    var s =
        assertTimeoutPreemptively(
            LIMIT, () -> Schedule.slowHelper(UnconditionalMultiCas::new, x -> {}));
    assertEquals("b1", s.second().toString(), "the broken variant resurrects the old b1");
    assertFalse(s.secondExpected().equals(s.second()));
  }

  @Test
  void sortedOrderHelpsToTheEndWhereUnsortedOrderNeverEnds() {
    var sorted = assertTimeoutPreemptively(LIMIT, () -> Schedule.crossed(MultiCas::new, x -> {}));
    assertNull(sorted.secondFailure());
    assertEquals(false, sorted.secondResult(), "the second call fails: A changed");
    assertEquals(true, sorted.firstResult());
  }

  @Test
  void unsortedOrderHelpsForeverUntilTheStackOverflows() {
    var unsorted =
        assertTimeoutPreemptively(LIMIT, () -> Schedule.crossed(UnsortedMultiCas::new, x -> {}));
    assertInstanceOf(StackOverflowError.class, unsorted.secondFailure());
  }

  @Test
  void helpersReportStuckOrFailedThreads() {
    var stop = new CountDownLatch(1);
    var parked = Schedule.daemon("parked", () -> awaitQuietly(stop), new AtomicReference<>(), 0);
    parked.start();
    try {
      var e =
          assertThrows(
              AssertionError.class, () -> Schedule.join(parked, "parked", Duration.ofMillis(50)));
      assertTrue(e.getMessage().contains("did not finish"));
      Thread.currentThread().interrupt();
      assertThrows(AssertionError.class, () -> Schedule.join(parked, "parked"));
      assertTrue(Thread.interrupted(), "the interrupt flag must be kept");
    } finally {
      stop.countDown();
      parked.interrupt();
    }
    var failure = new AtomicReference<Throwable>(new IllegalStateException("boom"));
    assertThrows(AssertionError.class, () -> Schedule.rethrow(failure, "rival"));
    Schedule.rethrow(new AtomicReference<>(), "rival");
  }

  @Test
  void awaitFrozenFailsWhenNobodyFreezes() {
    var gate = new StallTest.Gate("never", 1);
    assertThrows(
        AssertionError.class, () -> Schedule.awaitFrozen(gate, "nobody", Duration.ofMillis(50)));
    Thread.currentThread().interrupt();
    assertThrows(
        AssertionError.class, () -> Schedule.awaitFrozen(gate, "nobody", Duration.ofSeconds(5)));
    assertTrue(Thread.interrupted());
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
