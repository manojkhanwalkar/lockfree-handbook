package handbook.ex05_consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Tests the three consensus objects through the {@link Consensus} interface. Every wait has a
 * timeout (Workers, StallTest or assertTimeoutPreemptively), so a progress regression fails a named
 * assertion instead of hanging the build.
 */
class ConsensusTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(20);

  /** One implementation under test: its name, its thread count and how to build it with a hook. */
  record Impl(String name, int threads, BiFunction<Integer, Hook, Consensus<Integer>> make) {
    Consensus<Integer> create(Hook hook) {
      return make.apply(threads, hook);
    }

    @Override
    public String toString() {
      return name;
    }
  }

  static Stream<Impl> impls() {
    return Stream.of(
        new Impl("QueueConsensus", 2, (n, h) -> new QueueConsensus<>(h)),
        new Impl("SwapConsensus", 2, (n, h) -> new SwapConsensus<>(h)),
        new Impl("CasConsensus-4", 4, CasConsensus::new));
  }

  // ---- sequential behaviour ----------------------------------------------------------------

  @ParameterizedTest
  @MethodSource("impls")
  void firstCallerWinsAndLaterCallersAdoptItsValue(Impl impl) {
    Consensus<Integer> c = impl.create(Hook.NONE);
    assertEquals(impl.threads(), c.threads());
    // Run in the order 1, 0, 2, 3...: thread 1 decides first, so everyone must return 11.
    assertEquals(11, c.decide(1, 11));
    assertEquals(11, c.decide(0, 10));
    for (int id = 2; id < impl.threads(); id++) {
      assertEquals(11, c.decide(id, 10 + id));
    }
  }

  @ParameterizedTest
  @MethodSource("impls")
  void soloCallerDecidesItsOwnProposal(Impl impl) {
    // Wait-free also means a thread running alone is never held up: it simply wins.
    assertEquals(5, impl.create(Hook.NONE).decide(0, 5));
  }

  @ParameterizedTest
  @MethodSource("impls")
  void rejectsNullBadIdsAndSecondCalls(Impl impl) {
    Consensus<Integer> c = impl.create(Hook.NONE);
    assertThrows(NullPointerException.class, () -> c.decide(0, null));
    assertThrows(IllegalArgumentException.class, () -> c.decide(-1, 1));
    assertThrows(IllegalArgumentException.class, () -> c.decide(impl.threads(), 1));
    // A rejected call must not have used up the id: id 0 can still decide.
    assertEquals(1, c.decide(0, 1));
    assertThrows(IllegalStateException.class, () -> c.decide(0, 2));
    // The failed second call must not have changed the outcome.
    assertEquals(1, c.decide(1, 3));
  }

  @Test
  void casConsensusRejectsZeroThreadsAndWorksForOne() {
    assertThrows(IllegalArgumentException.class, () -> new CasConsensus<Integer>(0));
    var one = new CasConsensus<String>(1);
    assertEquals("x", one.decide(0, "x"));
  }

  @Test
  void casConsensusScalesPastTwoThreads() {
    // The two-thread classes cannot do this; the CAS one can, which is the point of example 5.
    var c = new CasConsensus<Integer>(64);
    assertEquals(40, c.decide(40, 40));
    for (int id = 0; id < 64; id++) {
      if (id != 40) {
        assertEquals(40, c.decide(id, id));
      }
    }
  }

  // ---- concurrent agreement and validity -----------------------------------------------------

  /**
   * Many fresh objects raced by all threads together. The proposals are random (seeded), every
   * thread waits a random short time before it decides so that the schedules differ between seeds,
   * and each round must show agreement and validity. A spin barrier per round makes the decisive
   * steps overlap. A late publish is a source-level interleaving bug (the slots are atomic), so
   * this test can catch it on any hardware, but only by chance; {@link
   * #winnerHasPublishedWhenItReachesEachHookPoint} catches it deterministically, and the stall
   * tests only when a hook falls inside the window.
   */
  @ParameterizedTest
  @MethodSource("impls")
  void allThreadsAgreeOnSomeProposal(Impl impl) {
    int rounds = 3_000;
    int n = impl.threads();
    var objects = new Consensus<?>[rounds];
    var proposals = new int[rounds][n];
    Random shuffle = Config.random("proposals-" + impl.name());
    for (int r = 0; r < rounds; r++) {
      objects[r] = impl.create(Hook.NONE);
      for (int id = 0; id < n; id++) {
        proposals[r][id] = shuffle.nextInt(1_000_000) * 8 + id; // distinct within a round
      }
    }
    var arrived = new AtomicIntegerArray(rounds);
    var decisions = new AtomicReferenceArray<Integer>(rounds * n);
    assertTimeoutPreemptively(
        TIMEOUT,
        () ->
            Workers.run(
                n,
                Duration.ofSeconds(15),
                id -> {
                  Random jitter = Config.random("jitter-" + impl.name() + id);
                  for (int r = 0; r < rounds; r++) {
                    arrived.incrementAndGet(r);
                    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                    int spins = 0;
                    while (arrived.get(r) < n) {
                      // A named failure instead of a hang if a thread never arrives.
                      assertTrue(System.nanoTime() < deadline, "round barrier timed out");
                      if (++spins % 64 == 0) {
                        // Sleep briefly now and then so that on one core (taskset -c 0) the
                        // threads we wait for get to run instead of us burning our time slice.
                        Thread.sleep(0, 20_000);
                      } else {
                        Thread.onSpinWait();
                      }
                    }
                    for (int spin = jitter.nextInt(64); spin > 0; spin--) {
                      Thread.onSpinWait();
                    }
                    @SuppressWarnings("unchecked")
                    var c = (Consensus<Integer>) objects[r];
                    decisions.set(r * n + id, c.decide(id, proposals[r][id]));
                  }
                }));
    for (int r = 0; r < rounds; r++) {
      int first = decisions.get(r * n);
      boolean valid = false;
      for (int id = 0; id < n; id++) {
        assertEquals(first, decisions.get(r * n + id), impl.name() + " round " + r + ": agreement");
        valid |= proposals[r][id] == first;
      }
      assertTrue(valid, impl.name() + " round " + r + ": decision " + first + " is no proposal");
    }
  }

  /** The one-shot consensus object as a sequential specification: the first decide wins. */
  private static final LinChecker.Model<List<Integer>> MODEL =
      new LinChecker.Model<>() {
        @Override
        public List<Integer> init() {
          return List.of();
        }

        @Override
        public Optional<List<Integer>> step(List<Integer> decided, Object op, Object result) {
          int proposal = (Integer) op;
          if (decided.isEmpty()) {
            // Nothing decided yet: this call is first, so it must get its own proposal back.
            return result.equals(proposal) ? Optional.of(List.of(proposal)) : Optional.empty();
          }
          return result.equals(decided.get(0)) ? Optional.of(decided) : Optional.empty();
        }
      };

  /**
   * 2,000 histories per implementation, each checked for linearizability against {@link #MODEL}. A
   * history is one concurrent decide per thread, recorded with call and return times.
   */
  @ParameterizedTest
  @MethodSource("impls")
  void historiesAreLinearizable(Impl impl) {
    int n = impl.threads();
    assertTimeoutPreemptively(
        Duration.ofSeconds(60),
        () -> {
          for (int h = 0; h < 2_000; h++) {
            Consensus<Integer> c = impl.create(Hook.NONE);
            var history = new handbook.common.History(n);
            Workers.run(
                n,
                Duration.ofSeconds(10),
                id -> history.record(id, 100 + id, () -> c.decide(id, 100 + id)));
            assertTrue(
                LinChecker.isLinearizable(history.calls(), MODEL),
                impl.name() + ": history " + h + " is not linearizable: " + history.calls());
          }
        });
  }

  // ---- stall tests ---------------------------------------------------------------------------

  /**
   * Freezes one thread right after it publishes (before the decisive step) and requires the others
   * to decide. After the release the frozen thread must agree with them. This is the test that
   * would fail with a lock held across the hook (see the blocking mutant in the PR notes).
   */
  @ParameterizedTest
  @MethodSource("impls")
  void othersDecideWhileOneThreadIsFrozenBeforeTheDecisiveStep(Impl impl) {
    assertOthersDecide(impl, "consensus.afterPublish", 1);
  }

  /**
   * Freezes one thread right after the decisive step. It is then the winner (it ran alone first),
   * and the others must still decide, adopting its proposal from its slot.
   */
  @ParameterizedTest
  @MethodSource("impls")
  void othersDecideWhileTheWinnerIsFrozenAfterTheDecisiveStep(Impl impl) {
    assertOthersDecide(impl, "consensus.afterDecide", 1);
  }

  /**
   * Publish-before-decide, deterministically: at each hook point the caller's own slot must already
   * hold its proposal. A version that publishes after the race (even before the second hook) fails
   * here without any luck in the schedule.
   */
  @Test
  void winnerHasPublishedWhenItReachesEachHookPoint() {
    var holder = new java.util.concurrent.atomic.AtomicReference<CasConsensus<Integer>>();
    var problems = new java.util.concurrent.CopyOnWriteArrayList<String>();
    var c =
        new CasConsensus<Integer>(
            3,
            point -> {
              // Single-threaded here: the caller is the id being decided, tracked below.
              if (holder.get().published(current.get()) == null) {
                problems.add(point + " reached with thread " + current.get() + " unpublished");
              }
            });
    holder.set(c);
    for (int id = 0; id < 3; id++) {
      current.set(id);
      c.decide(id, 10 + id);
    }
    assertEquals(List.of(), problems);
  }

  private final AtomicInteger current = new AtomicInteger();

  /** All but one thread frozen before the decisive step: the one thread still finishes. */
  @Test
  void loneThreadDecidesWhileAllOthersAreFrozen() {
    var gate = new StallTest.Gate("consensus.afterPublish", 3);
    var c = new CasConsensus<Integer>(4, gate);
    var results = new AtomicReferenceArray<Integer>(4);
    boolean finished =
        StallTest.othersFinish(
            gate,
            3,
            id -> results.set(id, c.decide(id, 100 + id)),
            1,
            id -> results.set(id, c.decide(id, 100 + id)),
            Duration.ofSeconds(20),
            Duration.ofSeconds(10));
    assertTrue(finished, "the lone thread must decide while three others are frozen");
    // The lone thread (id 3) ran the decisive step first, so every thread ends with 103.
    for (int id = 0; id < 4; id++) {
      assertEquals(103, results.get(id), "thread " + id + " after the release");
    }
  }

  private void assertOthersDecide(Impl impl, String point, int victims) {
    var gate = new StallTest.Gate(point, victims);
    Consensus<Integer> c = impl.create(gate);
    int n = impl.threads();
    var results = new AtomicReferenceArray<Integer>(n);
    boolean finished =
        StallTest.othersFinish(
            gate,
            victims,
            id -> results.set(id, c.decide(id, 100 + id)),
            n - victims,
            id -> results.set(id, c.decide(id, 100 + id)),
            Duration.ofSeconds(20),
            Duration.ofSeconds(10));
    assertTrue(finished, impl.name() + ": others blocked by a thread frozen at " + point);
    // After the release every thread, frozen or not, has decided, on the same proposal.
    Integer agreed = results.get(0);
    assertNotNull(agreed, "victim never decided after the release");
    assertTrue(agreed >= 100 && agreed < 100 + n, "decision " + agreed + " is not a proposal");
    for (int id = 0; id < n; id++) {
      assertEquals(agreed, results.get(id), impl.name() + " thread " + id + " agreement");
    }
    if (point.equals("consensus.afterDecide")) {
      // The victim (id 0) ran alone first and did the decisive step, so it must be the winner.
      assertEquals(100, agreed, impl.name() + ": the frozen winner's proposal must win");
    }
  }

  // ---- hooks ---------------------------------------------------------------------------------

  /**
   * Each call reaches each hook point exactly once and in order. This checks that the hooks fire,
   * so the stall tests above freeze at the intended places. It does NOT prove that the methods have
   * no loop (a loop between two hook points would be invisible to it); loop-freedom is visible in
   * the source, and the stall tests only refute blocking.
   */
  @ParameterizedTest
  @MethodSource("impls")
  void eachCallReachesBothHookPointsOnceInOrder(Impl impl) {
    var points = new java.util.concurrent.CopyOnWriteArrayList<String>();
    Consensus<Integer> c = impl.create(points::add);
    c.decide(0, 1);
    assertEquals(List.of("consensus.afterPublish", "consensus.afterDecide"), points);
    c.decide(1, 2);
    assertEquals(4, points.size());
  }

  @Test
  void failedSecondCallStopsBeforeTheDecisiveStep() {
    var count = new AtomicInteger();
    var c = new CasConsensus<Integer>(2, point -> count.incrementAndGet());
    c.decide(0, 1);
    int before = count.get();
    assertThrows(IllegalStateException.class, () -> c.decide(0, 2));
    assertEquals(before, count.get(), "a rejected call must not reach any hook point");
  }

  @Test
  void nullHookIsRejectedAtConstruction() {
    // Found later, inside decide, it would leave the caller's proposal published but undecided.
    assertThrows(NullPointerException.class, () -> new CasConsensus<Integer>(2, null));
    assertThrows(NullPointerException.class, () -> new QueueConsensus<Integer>(null));
    assertThrows(NullPointerException.class, () -> new SwapConsensus<Integer>(null));
  }
}
