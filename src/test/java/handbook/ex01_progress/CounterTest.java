package handbook.ex01_progress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.BitSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Tests the three counters: exact counts, one forced CAS failure, and the stall tests. */
class CounterTest {
  private static final Duration LONG = Duration.ofSeconds(20);
  private static final Duration SHORT = Duration.ofMillis(400);

  // ---- sequential behaviour ----

  private static void checkSequential(Counter c) {
    assertEquals(0, c.get());
    assertEquals(1, c.increment());
    assertEquals(2, c.increment());
    assertEquals(2, c.get());
  }

  @Test
  void lockCounterCountsOneByOne() {
    checkSequential(new LockCounter());
  }

  @Test
  void casCounterCountsOneByOne() {
    checkSequential(new CasCounter());
  }

  @Test
  void fetchAddCounterCountsOneByOne() {
    checkSequential(new FetchAddCounter());
  }

  @Test
  void nullHooksAreRejectedAtConstruction() {
    assertThrows(NullPointerException.class, () -> new LockCounter(null));
    assertThrows(NullPointerException.class, () -> new CasCounter(null));
    assertThrows(NullPointerException.class, () -> new FetchAddCounter(null));
  }

  // ---- final counts are exact (seeded) ----

  /**
   * Each thread does a seeded random number of increments. If any increment were lost, the final
   * value would be short; if two calls got the same result, a bit would be set twice.
   */
  private static void checkExactCount(Counter c, String label) {
    int threads = Config.threads();
    int[] calls = new int[threads];
    long total = 0;
    for (int i = 0; i < threads; i++) {
      calls[i] = 2_000 + Config.random(label + i).nextInt(3_000);
      total += calls[i];
    }
    long[][] results = new long[threads][];
    Workers.run(
        threads,
        LONG,
        id -> {
          long[] mine = new long[calls[id]];
          for (int i = 0; i < mine.length; i++) {
            mine[i] = c.increment();
          }
          results[id] = mine;
        });
    BitSet seen = new BitSet();
    for (long[] mine : results) {
      for (long r : mine) {
        assertTrue(r >= 1 && r <= total, "result out of range: " + r);
        assertFalse(seen.get((int) r), "two increments returned " + r);
        seen.set((int) r);
      }
    }
    assertEquals(total, c.get(), "final count must equal the number of increments");
    assertEquals(total, seen.cardinality(), "every value 1..total is returned exactly once");
  }

  @Test
  void lockCounterFinalCountIsExact() {
    checkExactCount(new LockCounter(), "lock");
  }

  @Test
  void casCounterFinalCountIsExact() {
    checkExactCount(new CasCounter(), "cas");
  }

  @Test
  void fetchAddCounterFinalCountIsExact() {
    checkExactCount(new FetchAddCounter(), "fai");
  }

  // ---- the CAS retry, forced deterministically ----

  @Test
  void interferenceBeforeTheCasForcesExactlyOneRetryAndLosesNothing() {
    AtomicInteger calls = new AtomicInteger();
    CasCounter[] self = new CasCounter[1];
    // On the first hook call (outer increment, after it read 0) run a whole rival increment.
    Hook hook =
        point -> {
          if (calls.incrementAndGet() == 1) {
            assertEquals(1, self[0].increment(), "the rival increment lands first");
          }
        };
    self[0] = new CasCounter(hook);
    long result = self[0].increment();
    assertEquals(2, result, "the outer increment retries on top of the rival's");
    assertEquals(2, self[0].get(), "no increment is lost");
    assertEquals(1, self[0].failedCasCount(), "exactly one CAS failed");
    assertEquals(3, calls.get(), "outer, rival, outer retry");
  }

  @Test
  void uncontendedCasCounterNeverRetries() {
    CasCounter c = new CasCounter();
    for (int i = 0; i < 100; i++) {
      c.increment();
    }
    assertEquals(0, c.failedCasCount());
  }

  // ---- step bounds ----

  /** Counts every call of the hook point, so tests can count attempts per call. */
  private static final class CountingHook implements Hook {
    final AtomicLong calls = new AtomicLong();

    @Override
    public void at(String point) {
      calls.incrementAndGet();
    }
  }

  @Test
  void fetchAddUsesExactlyOneStepPerCallUnderContention() {
    CountingHook hook = new CountingHook();
    FetchAddCounter c = new FetchAddCounter(hook);
    int threads = Config.threads();
    int perThread = 5_000 + Config.random("fai-steps").nextInt(5_000);
    Workers.run(
        threads,
        LONG,
        id -> {
          for (int i = 0; i < perThread; i++) {
            c.increment();
          }
        });
    // Wait-free step bound: one pass through the pause point per call, never a retry.
    assertEquals((long) threads * perThread, hook.calls.get());
    assertEquals((long) threads * perThread, c.get());
  }

  @Test
  void casAttemptsEqualCallsPlusFailedCasesUnderContention() {
    CountingHook hook = new CountingHook();
    CasCounter c = new CasCounter(hook);
    int threads = Config.threads();
    int perThread = 5_000 + Config.random("cas-steps").nextInt(5_000);
    Workers.run(
        threads,
        LONG,
        id -> {
          for (int i = 0; i < perThread; i++) {
            c.increment();
          }
        });
    // Every attempt either succeeds (one per call) or is a counted retry: nothing else loops.
    assertEquals((long) threads * perThread, c.get());
    assertEquals((long) threads * perThread + c.failedCasCount(), hook.calls.get());
  }

  // ---- stall tests ----

  /** The common scenario: freeze {@code victims} threads at {@code point}, others do 200 calls. */
  private static boolean othersFinish(
      Function<Hook, Counter> make, String point, int victims, int others, Duration timeout) {
    var gate = new StallTest.Gate(point, victims);
    Counter c = make.apply(gate);
    boolean ok =
        StallTest.othersFinish(
            gate,
            victims,
            id -> c.increment(),
            others,
            id -> {
              for (int i = 0; i < 200; i++) {
                c.increment();
              }
            },
            LONG,
            timeout);
    awaitValue(c, victims + others * 200L);
    return ok;
  }

  /** Waits (bounded) for slow calls released from a freeze to finish, then checks the count. */
  private static void awaitValue(Counter c, long expected) {
    long deadline = System.nanoTime() + LONG.toNanos();
    while (c.get() != expected && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(expected, c.get(), "after release every call, frozen or not, took effect");
  }

  @Test
  void lockCounterBlocksOthersWhileOneThreadHoldsTheLock() {
    assertFalse(
        othersFinish(LockCounter::new, "lock.held", 1, 3, SHORT),
        "a frozen lock holder must stop the others: this is what blocking means");
  }

  @Test
  void casCounterOthersFinishWhileOneThreadIsFrozenBeforeItsCas() {
    assertTrue(othersFinish(CasCounter::new, "cas.beforeCas", 1, 3, LONG));
  }

  @Test
  void fetchAddOthersFinishWhileOneThreadIsFrozenBeforeItsAdd() {
    assertTrue(othersFinish(FetchAddCounter::new, "fai.beforeAdd", 1, 3, LONG));
  }

  @Test
  void casCounterLastThreadFinishesWhileAllOthersAreFrozen() {
    assertTrue(othersFinish(CasCounter::new, "cas.beforeCas", 3, 1, LONG));
  }

  @Test
  void fetchAddLastThreadFinishesWhileAllOthersAreFrozen() {
    assertTrue(othersFinish(FetchAddCounter::new, "fai.beforeAdd", 3, 1, LONG));
  }
}
