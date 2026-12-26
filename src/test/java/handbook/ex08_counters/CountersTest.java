package handbook.ex08_counters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class CountersTest {
  /** A way to build a counter for {@code slots} threads with a given hook. */
  record Version(String name, BiFunction<Integer, Hook, Counter> make, String point) {
    @Override
    public String toString() {
      return name;
    }
  }

  static Stream<Version> versions() {
    return Stream.of(
        new Version("PlainCas", (n, h) -> new PlainCas(h), "increment.beforeCas"),
        new Version("BackoffCas", (n, h) -> new BackoffCas(h), "increment.beforeCas"),
        new Version("FetchAdd", (n, h) -> new FetchAdd(h), "increment.beforeAdd"),
        new Version("Striped", Striped::new, "add.beforeAdd"));
  }

  static Stream<Version> casVersions() {
    return versions().filter(v -> v.point().endsWith("beforeCas"));
  }

  static Stream<Version> waitFreeVersions() {
    return versions().filter(v -> !v.point().endsWith("beforeCas"));
  }

  @ParameterizedTest
  @MethodSource("versions")
  void countsSequentially(Version v) {
    Counter c = v.make().apply(1, Hook.NONE);
    assertEquals(0, c.sum());
    for (int i = 0; i < 100; i++) {
      c.increment(0);
    }
    assertEquals(100, c.sum());
    assertEquals(0, c.failedCas(), "one thread never loses a CAS");
    assertEquals(v.name(), c.name());
  }

  /** Each thread adds a seeded random number of increments; the total must match exactly. */
  @ParameterizedTest
  @MethodSource("versions")
  void totalIsExactOnceThreadsFinish(Version v) {
    int threads = Config.threads();
    Counter c = v.make().apply(threads, Hook.NONE);
    AtomicLong expected = new AtomicLong();
    Workers.run(
        threads,
        Duration.ofSeconds(30),
        id -> {
          int n = 5_000 + Config.random("count" + id).nextInt(20_000);
          expected.addAndGet(n);
          for (int i = 0; i < n; i++) {
            c.increment(id);
          }
        });
    assertEquals(expected.get(), c.sum());
  }

  /** A rival increment between the read and the CAS makes the CAS fail exactly once. */
  @ParameterizedTest
  @MethodSource("casVersions")
  void failedCasRetriesAndCountsTheFailure(Version v) {
    AtomicInteger calls = new AtomicInteger();
    Counter[] self = new Counter[1];
    Hook hook =
        point -> {
          if (calls.incrementAndGet() == 1) {
            self[0].increment(0); // rival: its own hook call is call 2
          }
        };
    self[0] = v.make().apply(1, hook);
    self[0].increment(0);
    assertEquals(3, calls.get(), "outer attempt, rival, outer retry");
    assertEquals(2, self[0].sum(), "both increments counted, none lost");
    assertEquals(1, self[0].failedCas());
  }

  /**
   * The hook fires exactly once per increment: one pass per call through the point before the
   * atomic operation. This does <em>not</em> prove a step bound, because a retry loop placed after
   * the hook would be invisible here. The one-step bound comes from the code having no loop
   * (reviewed by reading); the test only guards against a loop that re-enters the hook.
   */
  @ParameterizedTest
  @MethodSource("waitFreeVersions")
  void waitFreeVersionsTakeExactlyOneStepPerCall(Version v) {
    int threads = Config.threads();
    int perThread = 10_000;
    AtomicLong steps = new AtomicLong();
    Counter c = v.make().apply(threads, point -> steps.incrementAndGet());
    Workers.run(
        threads,
        Duration.ofSeconds(30),
        id -> {
          for (int i = 0; i < perThread; i++) {
            c.increment(id);
          }
        });
    // Read the step count first: Striped.sum() also calls the hook (sum.afterCell, once per cell).
    assertEquals(
        (long) threads * perThread, steps.get(), "one pass through the pre-op hook per increment");
    assertEquals((long) threads * perThread, c.sum());
    assertEquals(0, c.failedCas());
  }

  /** CAS versions retry: steps = increments + failures, which is what makes them only lock-free. */
  @ParameterizedTest
  @MethodSource("casVersions")
  void casVersionsStepsEqualIncrementsPlusFailures(Version v) {
    int threads = Config.threads();
    int perThread = 10_000;
    AtomicLong steps = new AtomicLong();
    Counter c = v.make().apply(threads, point -> steps.incrementAndGet());
    Workers.run(
        threads,
        Duration.ofSeconds(30),
        id -> {
          for (int i = 0; i < perThread; i++) {
            c.increment(id);
          }
        });
    long total = (long) threads * perThread;
    assertEquals(total, c.sum());
    assertEquals(total + c.failedCas(), steps.get());
  }

  /** One thread frozen just before its CAS or add must not stop three others. */
  @ParameterizedTest
  @MethodSource("versions")
  void othersFinishWhileOneThreadIsFrozen(Version v) {
    var gate = new StallTest.Gate(v.point(), 1);
    Counter c = v.make().apply(4, gate);
    boolean ok =
        StallTest.othersFinish(
            gate, 1, id -> c.increment(0), 3, id -> burst(c, id), Duration.ofSeconds(20));
    assertTrue(ok, "others must finish while one thread is frozen");
    // The gate released the victim, so its one increment landed too.
    assertEquals(3_000 + 1, c.sum());
  }

  /** Three of four threads frozen: the last one still finishes. */
  @ParameterizedTest
  @MethodSource("versions")
  void lastThreadFinishesWhileAllOthersAreFrozen(Version v) {
    var gate = new StallTest.Gate(v.point(), 3);
    Counter c = v.make().apply(4, gate);
    boolean ok =
        StallTest.othersFinish(
            gate, 3, id -> c.increment(id), 1, id -> burst(c, id), Duration.ofSeconds(20));
    assertTrue(ok, "the one running thread must finish while three are frozen");
    assertEquals(1_000 + 3, c.sum());
  }

  private static void burst(Counter c, int id) {
    for (int i = 0; i < 1_000; i++) {
      c.increment(id);
    }
  }

  record Inc() {}

  record Sum() {}

  /** Counter model: the state is the total; sum must return it. Increments return nothing. */
  static final LinChecker.Model<Long> MODEL =
      new LinChecker.Model<>() {
        @Override
        public Long init() {
          return 0L;
        }

        @Override
        public Optional<Long> step(Long state, Object op, Object result) {
          if (op instanceof Inc) {
            return Optional.of(state + 1);
          }
          return state.equals(result) ? Optional.of(state) : Optional.empty();
        }
      };

  /**
   * All four versions are linearizable when every delta is +1: even the striped sum lies between
   * the totals at its start and end, and the total moves one unit at a time, so it equals the total
   * at some instant.
   */
  @ParameterizedTest
  @MethodSource("versions")
  void isLinearizable(Version v) {
    LinChecker.stress(
        2_000,
        4,
        5,
        v.name(),
        () -> {
          Counter c = v.make().apply(4, Hook.NONE);
          return op -> {
            if (op instanceof Inc) {
              c.increment((int) (Thread.currentThread().threadId() % 4));
              return null;
            }
            return c.sum();
          };
        },
        r -> r.nextInt(3) < 2 ? new Inc() : new Sum(),
        MODEL);
  }

  @Test
  void nullHooksAreRejected() {
    assertThrows(NullPointerException.class, () -> new PlainCas(null));
    assertThrows(NullPointerException.class, () -> new BackoffCas(null));
    assertThrows(NullPointerException.class, () -> new FetchAdd(null));
    assertNotNull(new Striped(1));
  }
}
