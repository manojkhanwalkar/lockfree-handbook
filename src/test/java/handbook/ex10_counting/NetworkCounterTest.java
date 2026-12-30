package handbook.ex10_counting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import org.junit.jupiter.api.Test;

/** Step property at rest, unique gap-free tickets, the wait-free stall test, and non-linearity. */
class NetworkCounterTest {
  private static final Duration LIMIT = Duration.ofSeconds(20);
  private static final int[] WIDTHS = {2, 4, 8, 16, 32};

  /** Asserts {@code 0 <= out[i] - out[j] <= 1} for all {@code i < j}. */
  private static void assertStep(NetworkCounter c, String label) {
    for (int i = 0; i < c.width(); i++) {
      for (int j = i + 1; j < c.width(); j++) {
        long diff = c.exitCount(i) - c.exitCount(j);
        assertTrue(diff == 0 || diff == 1, label + ": wires " + i + "," + j + " differ by " + diff);
      }
    }
  }

  @Test
  void rejectsWidthsThatAreNotPowersOfTwo() {
    for (int bad : new int[] {-2, 0, 1, 3, 6, 12}) {
      assertThrows(IllegalArgumentException.class, () -> new NetworkCounter(bad), "w=" + bad);
      assertThrows(IllegalArgumentException.class, () -> new Bitonic(bad), "w=" + bad);
      assertThrows(IllegalArgumentException.class, () -> new Merger(bad), "w=" + bad);
    }
  }

  @Test
  void rejectsWiresOutOfRange() {
    NetworkCounter c = new NetworkCounter(4);
    assertThrows(IndexOutOfBoundsException.class, () -> c.next(4));
    assertThrows(IndexOutOfBoundsException.class, () -> c.next(-1));
    assertThrows(IndexOutOfBoundsException.class, () -> c.exitCount(4));
    assertThrows(IndexOutOfBoundsException.class, () -> c.exitCount(-1));
    assertThrows(IndexOutOfBoundsException.class, () -> new Merger(4).traverse(4));
  }

  @Test
  void singleThreadGetsZeroUpwardInOrderFromAnyInputWires() {
    // With one thread the network is always at rest between calls, so tickets are exactly 0,1,2...
    Random random = Config.random("ex10.sequential");
    for (int w : WIDTHS) {
      NetworkCounter c = new NetworkCounter(w);
      for (int i = 0; i < 20 * w + 3; i++) {
        assertEquals(i, c.next(random.nextInt(w)), "width " + w + " call " + i);
        assertStep(c, "width " + w + " after " + (i + 1));
      }
    }
  }

  @Test
  void defaultInputWireWorks() {
    NetworkCounter c = new NetworkCounter(4);
    assertEquals(0, c.next());
    assertEquals(1, c.next());
  }

  @Test
  void concurrentTicketsAreUniqueAndGapFreeAndStepHolds() {
    int threads = Math.max(4, Config.threads());
    for (int w : WIDTHS) {
      NetworkCounter c = new NetworkCounter(w);
      int per = 5_003; // not a multiple of the width, so the step has a ragged edge
      int total = threads * per;
      AtomicLongArray seen = new AtomicLongArray(total);
      long seed = Config.seed();
      assertTimeoutPreemptively(
          LIMIT,
          () ->
              Workers.run(
                  threads,
                  LIMIT,
                  id -> {
                    Random random = Config.random(seed * 31, id);
                    for (int i = 0; i < per; i++) {
                      long t = c.next(random.nextInt(w));
                      assertTrue(t >= 0 && t < total, "ticket out of range: " + t);
                      seen.incrementAndGet((int) t);
                    }
                  }));
      for (int t = 0; t < total; t++) {
        assertEquals(1, seen.get(t), "width " + w + " ticket " + t + " (seed " + seed + ")");
      }
      assertStep(c, "width " + w);
    }
  }

  @Test
  void hookRunsOncePerCallAfterTheNetworkAndBeforeTheCounter() {
    AtomicInteger calls = new AtomicInteger();
    NetworkCounter[] holder = new NetworkCounter[1];
    long[] before = new long[1];
    holder[0] =
        new NetworkCounter(
            2,
            point -> {
              assertEquals("network.beforeOutputCounter", point);
              calls.incrementAndGet();
              // Not yet counted: the ticket is taken after the hook.
              before[0] = holder[0].exitCount(0) + holder[0].exitCount(1);
            });
    holder[0].next(0);
    holder[0].next(1);
    assertEquals(2, calls.get());
    assertEquals(1, before[0], "the second call saw exactly one earlier ticket at the hook");
  }

  @Test
  void frozenThreadDoesNotStopOthersAndNoTicketIsLost() throws Exception {
    // Freeze one thread after it crossed the network. The others use every wire (including the
    // frozen thread's) and must finish: nobody waits for the frozen thread.
    int w = 4;
    StallTest.Gate gate = new StallTest.Gate("network.beforeOutputCounter", 1);
    NetworkCounter c = new NetworkCounter(w, gate);
    AtomicLongArray seen = new AtomicLongArray(10_000);
    int others = 3;
    int per = 3_000;
    boolean finished =
        StallTest.othersFinish(
            gate,
            1,
            id -> seen.incrementAndGet((int) c.next(0)),
            others,
            id -> {
              for (int i = 0; i < per; i++) {
                seen.incrementAndGet((int) c.next(i % w));
              }
            },
            Duration.ofSeconds(10));
    assertTrue(finished, "the other threads were blocked by the frozen one");
    // othersFinish released the victim: every ticket 0..n-1 was handed out exactly once.
    int total = others * per + 1;
    for (int t = 0; t < total; t++) {
      assertEquals(1, seen.get(t), "ticket " + t);
    }
    assertStep(c, "after release");
  }

  @Test
  void laterCallCanGetSmallerTicketThanEarlierFinishedCall() throws Exception {
    // Width 2: A takes wire 0 and freezes; B takes wire 1 and returns 1; C then takes wire 0 and
    // returns 0. B returned before C started, so the counter is not linearizable.
    StallTest.Gate gate = new StallTest.Gate("network.beforeOutputCounter", 1);
    NetworkCounter c = new NetworkCounter(2, gate);
    AtomicLongArray a = new AtomicLongArray(1);
    a.set(0, -1);
    Throwable[] failure = new Throwable[1];
    Thread ta =
        new Thread(() -> {
          try {
            a.set(0, c.next(0));
          } catch (Throwable t) {
            failure[0] = t;
          }
        });
    ta.setDaemon(true);
    ta.start();
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(10)), "A never reached the hook");
      // B then C on a helper thread: if the frozen A blocked them, the join times out and fails.
      long[] bc = {-1, -1};
      Throwable[] helperFailure = new Throwable[1];
      Thread helper =
          new Thread(() -> {
            try {
              bc[0] = c.next(1);
              bc[1] = c.next(0);
            } catch (Throwable t) {
              helperFailure[0] = t;
            }
          });
      helper.setDaemon(true);
      helper.start();
      helper.join(10_000);
      assertTrue(!helper.isAlive(), "B and C were blocked by the frozen A");
      assertEquals(null, helperFailure[0]);
      long b = bc[0];
      long later = bc[1];
      assertEquals(1, b);
      assertEquals(0, later);
      assertTrue(later < b, "C should have the smaller ticket although B finished first");
    } finally {
      gate.release();
    }
    ta.join(10_000);
    assertTrue(!ta.isAlive(), "A did not finish after the release");
    assertEquals(null, failure[0]);
    assertEquals(2, a.get(0));
  }

  @Test
  void nullHookIsRejectedAtConstruction() {
    // Found later, inside next, it would lose a token that has already crossed the balancers.
    assertThrows(NullPointerException.class, () -> new NetworkCounter(2, null));
  }
}
