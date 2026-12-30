package handbook.ex04_snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.History;
import handbook.common.History.Call;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import handbook.common.structures.AtomicSnapshot;
import handbook.common.structures.AtomicSnapshot.Scan;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Real threads. These tests make bugs likely, not certain: on x86 a missing {@code volatile} on the
 * slots would mostly be hidden by the hardware's strong ordering, so they cannot prove the memory
 * ordering is right (the algorithm uses volatile semantics only, per the spec).
 */
class SnapshotConcurrentTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(30);

  private record Update(int slot, int value) {}

  private record ScanOp() {}

  /** Sequential specification: n slots; update sets one, scan returns all. */
  private static LinChecker.Model<List<Integer>> model(int n) {
    return new LinChecker.Model<>() {
      @Override
      public List<Integer> init() {
        return Collections.nCopies(n, 0);
      }

      @Override
      public Optional<List<Integer>> step(List<Integer> state, Object op, Object result) {
        if (op instanceof Update u) {
          if (result != null) {
            return Optional.empty();
          }
          List<Integer> next = new ArrayList<>(state);
          next.set(u.slot(), u.value());
          return Optional.of(List.copyOf(next));
        }
        return state.equals(result) ? Optional.of(state) : Optional.empty();
      }
    };
  }

  /** The checker must reject a pair of scans that disagree about which update came first. */
  @Test
  void snapshotModelRejectsTwoScansThatDisagreeAboutOrder() {
    // Updates of slot 0 and slot 1 overlap both scans. Scan A sees only the first update, scan B
    // sees only the second: no single order of the two updates explains both.
    List<Call> history =
        List.of(
            new Call(0, new Update(0, 1), null, 1, 10),
            new Call(1, new Update(1, 1), null, 2, 11),
            new Call(2, new ScanOp(), List.of(1, 0), 3, 4),
            new Call(2, new ScanOp(), List.of(0, 1), 5, 6));
    assertFalse(LinChecker.isLinearizable(history, model(2)));
    // The same shape with agreeing scans is fine.
    List<Call> legal =
        List.of(
            new Call(0, new Update(0, 1), null, 1, 10),
            new Call(1, new Update(1, 1), null, 2, 11),
            new Call(2, new ScanOp(), List.of(1, 0), 3, 4),
            new Call(2, new ScanOp(), List.of(1, 1), 5, 6));
    assertTrue(LinChecker.isLinearizable(legal, model(2)));
  }

  /** A scan that returns a never-existing state is rejected too. */
  @Test
  void snapshotModelRejectsStateThatNeverExisted() {
    List<Call> history =
        List.of(
            new Call(0, new Update(0, 1), null, 1, 2),
            new Call(1, new Update(1, 1), null, 3, 4),
            new Call(2, new ScanOp(), List.of(0, 1), 5, 6));
    assertFalse(LinChecker.isLinearizable(history, model(2)));
  }

  /**
   * Each of 3 threads owns one slot and picks randomly between updating it (with a value no one has
   * used) and scanning; 5 calls each. {@code LinChecker.stress} cannot be used, because it lets
   * every thread issue every operation and a slot has a single writer, so histories are recorded by
   * hand with {@link History}.
   */
  @Test
  void atomicSnapshotHistoriesAreLinearizable() {
    checkHistories(
        2_000, (n, hook) -> new Adapter(new AtomicSnapshot<>(n, 0, hook)), "AtomicSnapshot");
  }

  @Test
  void simpleSnapshotHistoriesAreLinearizable() {
    checkHistories(2_000, (n, hook) -> new Adapter(new SimpleSnapshot<>(n, 0)), "SimpleSnapshot");
  }

  /** Lets one test body drive either structure. */
  private record Adapter(Function<int[], Object> op) {
    Adapter(AtomicSnapshot<Integer> s) {
      this(a -> {
        if (a[0] < 0) {
          return s.scan();
        }
        s.update(a[0], a[1]);
        return null;
      });
    }

    Adapter(SimpleSnapshot<Integer> s) {
      this(a -> {
        if (a[0] < 0) {
          return s.scan();
        }
        s.update(a[0], a[1]);
        return null;
      });
    }
  }

  private interface Factory {
    Adapter make(int n, handbook.common.Hook hook);
  }

  private static void checkHistories(int runs, Factory factory, String label) {
    int n = 3;
    LinChecker.Model<List<Integer>> model = model(n);
    for (int run = 0; run < runs; run++) {
      long seed = Config.seed() + run;
      Adapter s = factory.make(n, handbook.common.Hook.NONE);
      History history = new History(n);
      Workers.run(
          n,
          TIMEOUT,
          id -> {
            Random random = Config.random(seed * 31, id);
            for (int i = 0; i < 5; i++) {
              if (random.nextBoolean()) {
                // Unique per (thread, call), so every update is distinguishable in the history.
                int value = id * 10 + i + 1;
                history.record(
                    id, new Update(id, value), () -> s.op().apply(new int[] {id, value}));
              } else {
                history.record(id, new ScanOp(), () -> s.op().apply(new int[] {-1, 0}));
              }
            }
          });
      assertTrue(
          LinChecker.isLinearizable(history.calls(), model),
          label + " run " + run + " (seed " + seed + ") not linearizable: " + history.calls());
    }
  }

  /**
   * Writers publish rising counters, and several scanners keep scanning. Because every slot only
   * grows, any two true snapshots are comparable: one is at least as new as the other in every
   * slot. A pair that is not comparable disagrees about which of two updates came first, which is
   * exactly what an atomic snapshot forbids. Each scanner's own sequence must also never go back.
   * Also checks the {@code n + 2} collect bound on every scan.
   */
  @Test
  void allReturnedSnapshotsCanBeOrdered() {
    int writers = 3;
    int scanners = 2;
    int updates = 5_000;
    AtomicSnapshot<Integer> s = new AtomicSnapshot<>(writers, 0);
    AtomicInteger writersLeft = new AtomicInteger(writers);
    List<List<List<Integer>>> seen = new ArrayList<>();
    for (int i = 0; i < scanners; i++) {
      seen.add(new ArrayList<>());
    }
    int[] maxCollects = new int[scanners];
    Workers.run(
        writers + scanners,
        TIMEOUT,
        id -> {
          if (id < writers) {
            try {
              for (int v = 1; v <= updates; v++) {
                s.update(id, v);
              }
            } finally {
              writersLeft.decrementAndGet();
            }
            return;
          }
          int me = id - writers;
          boolean more = true;
          while (more) {
            more = writersLeft.get() > 0;
            Scan<Integer> scan = s.scanCounted();
            maxCollects[me] = Math.max(maxCollects[me], scan.collects());
            seen.get(me).add(scan.values());
          }
        });
    List<List<Integer>> all = new ArrayList<>();
    for (List<List<Integer>> mine : seen) {
      for (int i = 1; i < mine.size(); i++) {
        assertTrue(atLeast(mine.get(i), mine.get(i - 1)), "a scanner went back in time");
      }
      all.addAll(mine);
    }
    // Sorted by the sum of their components, comparable snapshots form one chain, so checking each
    // neighbour is as strict as checking every pair. (Two different ones with equal sums are never
    // comparable, and their neighbour check fails.)
    List<List<Integer>> chain = new ArrayList<>(new java.util.LinkedHashSet<>(all));
    chain.sort(java.util.Comparator.comparingInt(v -> v.stream().mapToInt(x -> x).sum()));
    for (int i = 1; i < chain.size(); i++) {
      List<Integer> older = chain.get(i - 1);
      List<Integer> newer = chain.get(i);
      assertTrue(atLeast(newer, older), "incomparable snapshots " + older + " and " + newer);
    }
    for (int m : maxCollects) {
      assertTrue(m <= writers + 2, "scan took " + m + " collects, bound is " + (writers + 2));
    }
    assertEquals(Collections.nCopies(writers, updates), s.scan());
  }

  private static boolean atLeast(List<Integer> newer, List<Integer> older) {
    for (int i = 0; i < newer.size(); i++) {
      if (newer.get(i) < older.get(i)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Freeze one updater after its embedded scan, before its write. Others keep updating and
   * scanning. A frozen thread holds no lock, so they all finish. This cannot tell wait-free from
   * lock-free (the collect-bound tests do that), and it cannot prove the absence of a loop: it
   * refutes any hidden wait on the frozen writer.
   */
  @Test
  void othersFinishWhileOneWriterIsFrozenBeforeItsWrite() {
    int victims = 1;
    int others = 3;
    var gate = new StallTest.Gate("snap.beforeWrite", victims);
    AtomicSnapshot<Integer> s = new AtomicSnapshot<>(victims + others, 0, gate);
    boolean finished =
        StallTest.othersFinish(
            gate,
            victims,
            id -> s.update(0, 1),
            others,
            id -> {
              for (int i = 1; i <= 2_000; i++) {
                s.update(id, i);
                s.scan();
              }
            },
            Duration.ofSeconds(15),
            Duration.ofSeconds(15));
    assertTrue(finished, "updates and scans must finish while a writer is frozen");
    assertEquals(List.of(1, 2_000, 2_000, 2_000), s.scan());
  }

  /** Three of four writers frozen before their writes: the one left still finishes. */
  @Test
  void lastWriterFinishesWhileAllOthersAreFrozen() {
    int victims = 3;
    var gate = new StallTest.Gate("snap.beforeWrite", victims);
    AtomicSnapshot<Integer> s = new AtomicSnapshot<>(4, 0, gate);
    boolean finished =
        StallTest.othersFinish(
            gate,
            victims,
            id -> s.update(id, 1),
            1,
            id -> {
              for (int i = 1; i <= 2_000; i++) {
                s.update(id, i);
                s.scan();
              }
            },
            Duration.ofSeconds(15),
            Duration.ofSeconds(15));
    assertTrue(finished);
    assertEquals(List.of(1, 1, 1, 2_000), s.scan());
  }

  /** A scanner frozen between two collects holds nothing either. */
  @Test
  void othersFinishWhileScannerIsFrozenBetweenCollects() {
    var gate = new StallTest.Gate("snap.afterCollect", 1);
    AtomicSnapshot<Integer> s = new AtomicSnapshot<>(3, 0, gate);
    boolean finished =
        StallTest.othersFinish(
            gate,
            1,
            id -> s.scan(),
            2,
            id -> {
              for (int i = 1; i <= 2_000; i++) {
                s.update(id, i);
              }
            },
            Duration.ofSeconds(15),
            Duration.ofSeconds(15));
    assertTrue(finished);
  }

  /** Wait-freedom is about steps: a scan's collects stay within the bound under real contention. */
  @Test
  void collectsStayWithinTheBoundUnderRealContention() {
    int writers = 4;
    AtomicSnapshot<Integer> s = new AtomicSnapshot<>(writers, 0);
    AtomicInteger worst = new AtomicInteger();
    assertTimeoutPreemptively(
        TIMEOUT,
        () ->
            Workers.run(
                writers,
                TIMEOUT,
                id -> {
                  for (int i = 1; i <= 5_000; i++) {
                    s.update(id, i);
                    // Every thread is a writer here, so each scan competes with n - 1 others plus
                    // itself between updates; the pure-scanner bound n + 2 covers all of that.
                    worst.accumulateAndGet(s.scanCounted().collects(), Math::max);
                  }
                }));
    assertTrue(worst.get() <= writers + 2, "worst scan: " + worst.get() + " collects");
  }
}
