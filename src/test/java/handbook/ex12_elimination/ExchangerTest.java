package handbook.ex12_elimination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Hook;
import handbook.common.Workers;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ExchangerTest {
  private static final long LONG_WAIT = Duration.ofSeconds(5).toNanos();

  /** A call that should return at once must do so within this; it fails by name, never hangs. */
  private static final Duration QUICK = Duration.ofSeconds(1);

  /**
   * An exchange on the test thread, cut off after {@code limit} so a spin cannot hang the class.
   */
  private static <V> V exchangeWithin(Duration limit, Exchanger<V> ex, V mine, long nanos) {
    return assertTimeoutPreemptively(limit, () -> ex.exchange(mine, nanos), "exchange did not end");
  }

  /** A fresh object per offer: the exchanger compares offers by identity. */
  private static Object offer(String name) {
    return new String(name);
  }

  @Test
  void rejectsNullHookAndNullOffer() {
    assertThrows(NullPointerException.class, () -> new Exchanger<Object>(null));
    assertThrows(NullPointerException.class, () -> new Exchanger<Object>().exchange(null, 1));
  }

  @Test
  void twoThreadsSwapTheirItemsAndTheSlotResets() throws Exception {
    Semaphore waiting = new Semaphore(0);
    Exchanger<Object> ex =
        new Exchanger<>(point -> {
          if (point.equals("exchange.waiting")) {
            waiting.release();
          }
        });
    Object a = offer("a");
    Object b = offer("b");
    AtomicReference<Object> gotA = new AtomicReference<>();
    var first = new ForcedCollision.Task("first", () -> gotA.set(ex.exchange(a, LONG_WAIT)));
    assertTrue(waiting.tryAcquire(5, TimeUnit.SECONDS), "first thread never started waiting");
    assertEquals(Exchanger.WAITING, ex.state());
    Object gotB =
        exchangeWithin(QUICK, ex, b, LONG_WAIT); // second arrival: swaps and returns at once
    first.await(Duration.ofSeconds(5));
    assertSame(a, gotB, "the second thread gets the first thread's item");
    assertSame(b, gotA.get(), "the first thread gets the second thread's item");
    assertEquals(Exchanger.EMPTY, ex.state(), "the first thread resets the slot");
  }

  @Test
  void loneThreadTimesOutAndSlotIsEmptyAgain() {
    Exchanger<Object> ex = new Exchanger<>();
    assertNull(exchangeWithin(QUICK, ex, offer("x"), 1_000_000));
    assertEquals(Exchanger.EMPTY, ex.state());
  }

  /**
   * The timeout race, forced: the first thread's wait has expired but its withdraw-CAS has not run
   * yet. A partner arrives right there, so the CAS must fail and the first thread must complete the
   * exchange instead of leaving.
   */
  @Test
  void partnerArrivingJustBeforeTheTimeoutCasIsNotLost() {
    Object partnerItem = offer("partner");
    Object thirdItem = offer("third");
    AtomicReference<Object> partnerGot = new AtomicReference<>();
    AtomicReference<Object> thirdGot = new AtomicReference<>(thirdItem);
    AtomicInteger stateInHook = new AtomicInteger(-1);
    AtomicLong thirdNanos = new AtomicLong(Long.MAX_VALUE);
    AtomicReference<Exchanger<Object>> self = new AtomicReference<>();
    Hook hook =
        point -> {
          if (point.equals("exchange.beforeTimeoutCas")) {
            Exchanger<Object> ex = self.get();
            stateInHook.set(ex.state());
            partnerGot.set(exchangeWithin(QUICK, ex, partnerItem, LONG_WAIT)); // WAITING -> BUSY
            long start = System.nanoTime();
            // BUSY: must leave at once, not spin to its (5 s) deadline.
            thirdGot.set(exchangeWithin(QUICK, ex, thirdItem, LONG_WAIT));
            thirdNanos.set(System.nanoTime() - start);
          }
        };
    Exchanger<Object> ex = new Exchanger<>(hook);
    self.set(ex);
    Object mine = offer("mine");
    Object got = exchangeWithin(Duration.ofSeconds(5), ex, mine, 1_000_000);
    assertEquals(Exchanger.WAITING, stateInHook.get());
    assertSame(mine, partnerGot.get(), "the late partner swapped with the first thread");
    assertSame(partnerItem, got, "the first thread must complete the exchange, not time out");
    assertNull(thirdGot.get(), "a third thread leaves a BUSY slot");
    assertTrue(
        thirdNanos.get() < Duration.ofMillis(500).toNanos(),
        "a third thread must leave a BUSY slot without waiting, took " + thirdNanos.get() + " ns");
    assertEquals(Exchanger.EMPTY, ex.state());
  }

  @Test
  void timeoutWinsWhenNoPartnerArrivesBeforeTheCas() {
    AtomicInteger stateInHook = new AtomicInteger(-1);
    AtomicReference<Exchanger<Object>> self = new AtomicReference<>();
    Exchanger<Object> ex =
        new Exchanger<>(point -> {
          if (point.equals("exchange.beforeTimeoutCas")) {
            stateInHook.set(self.get().state());
          }
        });
    self.set(ex);
    assertNull(exchangeWithin(QUICK, ex, offer("x"), 1_000_000));
    assertEquals(Exchanger.WAITING, stateInHook.get());
    assertEquals(Exchanger.EMPTY, ex.state());
  }

  /** Many threads hammer one slot: every swap must be symmetric and no item is received twice. */
  @Test
  void swapsUnderContentionAreSymmetric() {
    int threads = 4;
    int rounds = 5_000;
    Exchanger<int[]> ex = new Exchanger<>();
    // The offer is {thread, round}; it is a fresh array each call, so identity is unique.
    ConcurrentHashMap<String, String> received = new ConcurrentHashMap<>();
    Workers.run(
        threads,
        Duration.ofSeconds(30),
        id -> {
          for (int r = 0; r < rounds; r++) {
            int[] mine = {id, r};
            int[] theirs = ex.exchange(mine, 50_000);
            if (theirs != null) {
              String key = id + ":" + r;
              String from = theirs[0] + ":" + theirs[1];
              assertNull(received.put(key, from), "an exchange was reported twice");
            }
          }
        });
    assertTrue(received.size() > 0, "at least one swap should happen with 4 threads");
    received.forEach((me, from) ->
        assertEquals(me, received.get(from), "swap not symmetric: " + me + " got " + from));
    assertEquals(Exchanger.EMPTY, ex.state());
  }

  /** A negative wait is a caller bug; a huge one still waits. */
  @Test
  void rejectsNegativeTimeoutsAndAcceptsHugeOnes() {
    Exchanger<Object> ex = new Exchanger<>();
    assertThrows(IllegalArgumentException.class, () -> ex.exchange(offer("x"), -1));
    assertThrows(IllegalArgumentException.class, () -> ex.exchange(offer("x"), Long.MIN_VALUE));
    assertEquals(Exchanger.EMPTY, ex.state());
    // Long.MAX_VALUE wraps the deadline sum but must still wait; the partner arrives after 100 ms.
    Object partnerItem = offer("partner");
    var partner =
        new ForcedCollision.Task(
            "partner",
            () -> {
              try {
                Thread.sleep(100);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              ex.exchange(partnerItem, LONG_WAIT);
            });
    Object mine = offer("mine");
    assertSame(partnerItem, exchangeWithin(Duration.ofSeconds(5), ex, mine, Long.MAX_VALUE));
    partner.await(Duration.ofSeconds(5));
  }

  @Test
  void slotIsPaddedOnBothSides() {
    assertTrue(new Exchanger<Object>().padding() >= 32);
  }
}
