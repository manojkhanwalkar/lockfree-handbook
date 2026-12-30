package handbook.ex17_skiplist;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import handbook.common.structures.LockFreeSkipList;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

// A livelock in the structure must fail a test by name instead of hanging the build. The tests run
// in a separate thread so that the timeout also stops a loop that never reaches a blocking call.
@Timeout(value = 12, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LockFreeSkipListTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(20);
  // Shorter than the class timeout, so a stalled structure fails on othersFinish's assertion.
  private static final Duration STALL = Duration.ofSeconds(6);
  private static final Duration SHORT = Duration.ofSeconds(5);

  record Add(int key) {}

  record Remove(int key) {}

  record Contains(int key) {}

  /** Sequential set model: the state is the immutable set of present keys. */
  private static final LinChecker.Model<Set<Integer>> MODEL =
      new LinChecker.Model<>() {
        @Override
        public Set<Integer> init() {
          return Set.of();
        }

        @Override
        public Optional<Set<Integer>> step(Set<Integer> state, Object op, Object result) {
          if (op instanceof Add a) {
            if (!result.equals(!state.contains(a.key()))) {
              return Optional.empty();
            }
            var next = new TreeSet<>(state);
            next.add(a.key());
            return Optional.of(Set.copyOf(next));
          }
          if (op instanceof Remove r) {
            if (!result.equals(state.contains(r.key()))) {
              return Optional.empty();
            }
            var next = new TreeSet<>(state);
            next.remove(r.key());
            return Optional.of(Set.copyOf(next));
          }
          return result.equals(state.contains(((Contains) op).key()))
              ? Optional.of(state)
              : Optional.empty();
        }
      };

  /** Elements whose hash code is always the same; only compareTo tells them apart. */
  private record Colliding(int id) implements Comparable<Colliding> {
    @Override
    public int hashCode() {
      return 1;
    }

    @Override
    public int compareTo(Colliding other) {
      return Integer.compare(id, other.id);
    }
  }

  /** Heights that cycle through {@code tops}, so a test knows the shape it builds. */
  private static IntSupplier heights(int... tops) {
    var index = new AtomicInteger();
    return () -> tops[index.getAndIncrement() % tops.length];
  }

  /**
   * At rest: no marked node at any level, each level sorted and a sub-sequence of the one below.
   */
  private static <T extends Comparable<? super T>> void assertAtRest(LockFreeSkipList<T> set) {
    List<T> below = set.levelKeys(0);
    assertEquals(0, set.markedLinked(0), "level 0 holds a marked node");
    assertEquals(set.toList(), below, "the bottom level is the set");
    for (int i = 1; i < below.size(); i++) {
      assertTrue(below.get(i - 1).compareTo(below.get(i)) < 0, "level 0 not strictly increasing");
    }
    for (int level = 1; level < LockFreeSkipList.MAX_LEVELS; level++) {
      List<T> keys = set.levelKeys(level);
      assertEquals(0, set.markedLinked(level), "level " + level + " holds a marked node");
      int j = 0;
      for (T key : keys) {
        while (j < below.size() && below.get(j).compareTo(key) != 0) {
          j++;
        }
        assertTrue(j < below.size(), "level " + level + " holds " + key + ", missing below it");
        j++;
      }
      below = keys;
    }
  }

  @Test
  void sequentialAddRemoveContains() {
    var set = new LockFreeSkipList<Integer>();
    assertFalse(set.contains(5));
    assertFalse(set.remove(5));
    assertTrue(set.add(5));
    assertFalse(set.add(5), "a second add of the same element reports false");
    assertTrue(set.contains(5));
    assertTrue(set.remove(5));
    assertFalse(set.remove(5), "a second remove reports false");
    assertFalse(set.contains(5));
    assertTrue(set.add(5), "an element can come back after removal");
    assertAtRest(set);
  }

  @Test
  void keepsElementsSortedAndLevelsConsistentAfterEveryStep() {
    var set = new LockFreeSkipList<Integer>(Hook.NONE, heights(2, 0, 3, 1, 0));
    for (int k : new int[] {5, 1, 9, 3, 7, 3, 1, 8, 2, 6}) {
      set.add(k);
      assertAtRest(set);
    }
    assertEquals(List.of(1, 2, 3, 5, 6, 7, 8, 9), set.toList());
    for (int k : new int[] {5, 1, 9, 4}) {
      set.remove(k);
      assertAtRest(set);
    }
    assertEquals(List.of(2, 3, 6, 7, 8), set.toList());
    assertEquals(List.of(2, 3, 6, 7, 8), set.levelKeys(0), "removed nodes are unlinked");
  }

  @Test
  void nodesJoinExactlyTheLevelsTheirHeightSays() {
    // Heights by insertion order: 10 -> top 2, 20 -> top 0, 30 -> top 1.
    var set = new LockFreeSkipList<Integer>(Hook.NONE, heights(2, 0, 1));
    set.add(10);
    set.add(20);
    set.add(30);
    assertEquals(List.of(10, 20, 30), set.levelKeys(0));
    assertEquals(List.of(10, 30), set.levelKeys(1));
    assertEquals(List.of(10), set.levelKeys(2));
    assertEquals(List.of(), set.levelKeys(3));
  }

  @Test
  void heightsAreClamped() {
    var set = new LockFreeSkipList<Integer>(Hook.NONE, heights(99, -4));
    assertTrue(set.add(1));
    assertTrue(set.add(2));
    assertEquals(List.of(1), set.levelKeys(LockFreeSkipList.MAX_LEVELS - 1));
    assertEquals(List.of(1, 2), set.levelKeys(0));
  }

  @Test
  void rejectsNull() {
    var set = new LockFreeSkipList<String>();
    assertThrows(NullPointerException.class, () -> set.add(null));
    assertThrows(NullPointerException.class, () -> set.remove(null));
    assertThrows(NullPointerException.class, () -> set.contains(null));
    assertThrows(NullPointerException.class, () -> set.searchSteps(null));
  }

  @Test
  void collidingHashCodesCannotLoseItems() {
    var set = new LockFreeSkipList<Colliding>();
    for (int i = 0; i < 50; i++) {
      assertTrue(set.add(new Colliding(i)));
    }
    assertFalse(set.add(new Colliding(7)), "compareTo equal means the same element");
    assertTrue(set.remove(new Colliding(7)));
    assertFalse(set.contains(new Colliding(7)));
    assertTrue(set.contains(new Colliding(8)));
    assertEquals(49, set.toList().size());
  }

  @Test
  void linearizable() {
    LinChecker.stress(
        2_000,
        4,
        5,
        "skiplist",
        () -> {
          var set = new LockFreeSkipList<Integer>();
          return op -> {
            if (op instanceof Add a) {
              return set.add(a.key());
            }
            if (op instanceof Remove r) {
              return set.remove(r.key());
            }
            return set.contains(((Contains) op).key());
          };
        },
        r -> {
          int key = r.nextInt(4);
          return switch (r.nextInt(3)) {
            case 0 -> new Add(key);
            case 1 -> new Remove(key);
            default -> new Contains(key);
          };
        },
        MODEL);
  }

  @Test
  void highConflictEightKeysBalanceAndStructure() {
    balanceRun(8, 40_000, "hot");
  }

  @Test
  void thousandKeysBalanceAndStructure() {
    balanceRun(1_000, 40_000, "wide");
  }

  /** Random operations; per key adds minus removes must be 0 or 1 and match the final set. */
  private static void balanceRun(int keys, int opsPerThread, String label) {
    var set = new LockFreeSkipList<Integer>();
    var balance = new AtomicIntegerArray(keys);
    Workers.run(
        Math.max(4, Config.threads()),
        TIMEOUT,
        id -> {
          var random = Config.random(label + id);
          for (int i = 0; i < opsPerThread; i++) {
            int key = random.nextInt(keys);
            switch (random.nextInt(3)) {
              case 0 -> {
                if (set.add(key)) {
                  balance.incrementAndGet(key);
                }
              }
              case 1 -> {
                if (set.remove(key)) {
                  balance.decrementAndGet(key);
                }
              }
              default -> set.contains(key);
            }
          }
        });
    List<Integer> present = set.toList();
    for (int key = 0; key < keys; key++) {
      int net = balance.get(key);
      assertTrue(net == 0 || net == 1, "key " + key + " net " + net + " is not 0 or 1");
      assertEquals(net == 1, present.contains(key), "key " + key);
      assertEquals(net == 1, set.contains(key), "key " + key);
    }
    assertAtRest(set);
  }

  @Test
  void containsNeverWritesSoMarkedNodeStaysLinked() throws Exception {
    var gate = new StallTest.Gate("skip.afterBottomMark", 1);
    var set = new LockFreeSkipList<Integer>(gate, heights(0, 2, 1));
    for (int k = 1; k <= 3; k++) {
      set.add(k);
    }
    var victim = daemon(() -> set.remove(2));
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      assertFalse(set.contains(2), "a marked node is already removed");
      assertTrue(set.contains(3), "contains walks past the marked node to later keys");
      assertEquals(List.of(1, 3), set.toList());
      assertEquals(List.of(1, 2, 3), set.levelKeys(0), "contains must not unlink: it never writes");
      assertEquals(1, set.markedLinked(0));
    } finally {
      gate.release();
    }
    assertTrue(victim.join(), "the frozen remove still succeeded");
    assertAtRest(set);
  }

  @Test
  void anotherCallUnlinksTheFrozenRemoversNodeAtEveryLevel() throws Exception {
    var gate = new StallTest.Gate("skip.afterBottomMark", 1);
    // Node 2 is the tallest: it is linked at levels 0 to 3.
    var set = new LockFreeSkipList<Integer>(gate, heights(0, 3, 0, 0));
    for (int k = 1; k <= 3; k++) {
      set.add(k);
    }
    var victim = daemon(() -> set.remove(2));
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      assertEquals(List.of(2), set.levelKeys(3), "marked but still linked at the top");
      assertTimeoutPreemptively(SHORT, () -> set.add(4));
      assertAtRest(set);
      assertEquals(List.of(), set.levelKeys(3), "the passing add unlinked it at every level");
      assertTrue(assertTimeoutPreemptively(SHORT, () -> set.add(2)), "2 can be added again");
    } finally {
      gate.release();
    }
    assertTrue(victim.join(), "the frozen remove still succeeded");
    assertTrue(set.contains(2), "the victim's late unlink must not remove the re-added 2");
    assertEquals(List.of(1, 2, 3, 4), set.toList());
    assertAtRest(set);
  }

  @Test
  void twoRemoversOfTheSameKeyCannotBothSucceedAfterTheMark() throws Exception {
    var gate = new StallTest.Gate("skip.afterBottomMark", 1);
    var set = new LockFreeSkipList<Integer>(gate, heights(2));
    set.add(1);
    var victim = daemon(() -> set.remove(1));
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      assertFalse(
          assertTimeoutPreemptively(SHORT, () -> set.remove(1)),
          "the key is already marked, so the second remove must report false");
    } finally {
      gate.release();
    }
    assertTrue(victim.join(), "the first remover marked the bottom, so it reports true");
    assertFalse(set.contains(1));
    assertAtRest(set);
  }

  @Test
  void removerThatLostTheBottomMarkRaceReportsFalse() throws Exception {
    // Both removers pass find and mark the upper levels; A freezes with the bottom mark read as
    // clear, B removes the key completely, A's bottom CAS must fail and A must report false.
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("skip.beforeBottomMark", 1);
    var set = new LockFreeSkipList<Integer>(armedHook(armed, gate), heights(3));
    set.add(5);
    armed.set(true);
    var loser = daemon(() -> set.remove(5));
    boolean winner;
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      winner = assertTimeoutPreemptively(SHORT, () -> set.remove(5));
    } finally {
      gate.release();
    }
    assertTrue(winner, "the remover that marked the bottom reports true");
    assertFalse(loser.join(), "two removers of one element must not both report true");
    assertFalse(set.contains(5));
    assertAtRest(set);
  }

  @Test
  void adderRetriesWhenItsBottomWindowGoesStale() throws Exception {
    var arrivals = new AtomicInteger();
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("skip.beforeBottomLink", 1);
    Hook counting =
        point -> {
          if (armed.get()) {
            if (point.equals("skip.beforeBottomLink")) {
              arrivals.incrementAndGet();
            }
            gate.at(point);
          }
        };
    var set = new LockFreeSkipList<Integer>(counting, heights(0));
    set.add(10);
    armed.set(true);
    var victim = daemon(() -> set.add(20));
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      // Linking 15 after 10 changes 10.next[0], so the frozen CAS (which expects null) must fail.
      assertTrue(assertTimeoutPreemptively(SHORT, () -> set.add(15)));
    } finally {
      gate.release();
    }
    assertTrue(victim.join(), "the retried add must succeed");
    assertEquals(List.of(10, 15, 20), set.toList());
    // victim: frozen attempt plus retry; the 15 insert: one attempt.
    assertEquals(3, arrivals.get(), "the stale CAS must fail and the add must retry");
    assertAtRest(set);
  }

  @Test
  void bottomLevelAloneDecidesMembership() throws Exception {
    // An adder freezes right after its bottom link: the item is already in the set although no
    // upper level knows it yet.
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("skip.afterBottomLink", 1);
    var set = new LockFreeSkipList<Integer>(armedHook(armed, gate), heights(3));
    set.add(1);
    set.add(9);
    armed.set(true);
    var adder = daemon(() -> set.add(5));
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      assertTrue(set.contains(5), "linked at the bottom: the element is in the set");
      assertFalse(assertTimeoutPreemptively(SHORT, () -> set.add(5)), "a second add sees it");
      assertEquals(List.of(1, 5, 9), set.toList());
      assertEquals(List.of(1, 9), set.levelKeys(1), "no upper level has it yet");
    } finally {
      gate.release();
    }
    assertTrue(adder.join(), "the frozen add still reports true");
    assertEquals(List.of(1, 5, 9), set.levelKeys(3), "the upper levels were linked afterwards");
    assertAtRest(set);
  }

  @Test
  void upperLinkRetargetsItsOwnPointerAtTheNewNeighbour() throws Exception {
    // add(5) froze after its bottom link, with "nothing after me" as its view of level 1. add(7)
    // then links at level 1. When 5 resumes its stale CAS fails, find shows 7 as the neighbour,
    // and 5 must aim its own pointer at 7; otherwise linking 5 in front would drop 7 from level 1.
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("skip.afterBottomLink", 1);
    var set = new LockFreeSkipList<Integer>(armedHook(armed, gate), heights(1));
    armed.set(true);
    var adder = daemon(() -> set.add(5));
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      assertTrue(assertTimeoutPreemptively(SHORT, () -> set.add(7)));
      assertEquals(List.of(7), set.levelKeys(1));
    } finally {
      gate.release();
    }
    assertTrue(adder.join());
    assertEquals(List.of(5, 7), set.levelKeys(1), "7 must stay linked at level 1");
    assertEquals(List.of(5, 7), set.levelKeys(0));
    assertAtRest(set);
  }

  @Test
  void removeWhileAdderIsStillBuildingStopsTheBuild() throws Exception {
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("skip.afterBottomLink", 1);
    var set = new LockFreeSkipList<Integer>(armedHook(armed, gate), heights(3));
    set.add(1);
    set.add(9);
    armed.set(true);
    var adder = daemon(() -> set.add(5));
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      assertTrue(assertTimeoutPreemptively(SHORT, () -> set.remove(5)));
    } finally {
      gate.release();
    }
    assertTrue(adder.join(), "the add took effect before the remove, so it reports true");
    assertFalse(set.contains(5));
    assertEquals(List.of(1, 9), set.levelKeys(1), "the build stopped: the node is nowhere above");
    assertAtRest(set);
  }

  @Test
  void upperLinkThatLandsAfterTheMarkIsCleanedUp() throws Exception {
    // The adder checked that its pointer at level 1 was unmarked, then froze. The remover marks
    // the node at every level and finishes. The adder's link CAS at level 1 still succeeds (its
    // pred is unchanged), so a marked node is linked above; the cleanup find must cut it out.
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("skip.beforeUpperLink", 1);
    var set = new LockFreeSkipList<Integer>(armedHook(armed, gate), heights(3));
    set.add(1);
    set.add(9);
    armed.set(true);
    var adder = daemon(() -> set.add(5));
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      assertTrue(assertTimeoutPreemptively(SHORT, () -> set.remove(5)));
    } finally {
      gate.release();
    }
    assertTrue(adder.join(), "the add took effect before the remove, so it reports true");
    assertEquals(0, set.markedLinked(1), "a marked node was left linked at level 1");
    assertEquals(List.of(1, 9), set.levelKeys(1));
    assertFalse(set.contains(5));
    assertAtRest(set);
  }

  @Test
  void othersFinishWhileRemoverFrozenAfterBottomMark() {
    var gate = new StallTest.Gate("skip.afterBottomMark", 1);
    var set = new LockFreeSkipList<Integer>(gate);
    for (int k = 0; k < 8; k++) {
      set.add(k);
    }
    boolean ok = StallTest.othersFinish(gate, 1, id -> set.remove(3), 3, churn(set), STALL);
    assertTrue(ok, "others must finish while one remover is frozen after its bottom mark");
  }

  @Test
  void othersFinishWhileAdderFrozenBeforeBottomLink() {
    var gate = new StallTest.Gate("skip.beforeBottomLink", 1);
    var set = new LockFreeSkipList<Integer>(gate);
    boolean ok = StallTest.othersFinish(gate, 1, id -> set.add(3), 3, churn(set), STALL);
    assertTrue(ok, "others must finish while one adder is frozen before its bottom link");
  }

  @Test
  void othersFinishWhileAdderFrozenAfterBottomLink() {
    var gate = new StallTest.Gate("skip.afterBottomLink", 1);
    var set = new LockFreeSkipList<Integer>(gate, heights(3));
    boolean ok = StallTest.othersFinish(gate, 1, id -> set.add(3), 3, churn(set), STALL);
    assertTrue(ok, "others must finish while one adder is frozen between its levels");
  }

  /** Every other thread works on the same keys the victim touches. */
  private static Workers.Body churn(LockFreeSkipList<Integer> set) {
    return id -> {
      for (int i = 0; i < 2_000; i++) {
        int key = i % 8;
        set.add(key);
        set.contains(key);
        set.remove(key);
      }
    };
  }

  @Test
  void containsFalseWhenNodeWasReplacedByAnEqualOneBeforeTheMarkRead() throws Exception {
    // contains holds the old node 5; then 5 is removed and added again (a new node). The call
    // returns false: it linearizes when the old node was marked, not at the later mark read.
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("skip.beforeMarkRead", 1);
    var set = new LockFreeSkipList<Integer>(armedHook(armed, gate), heights(1));
    set.add(5);
    armed.set(true);
    var reader = daemon(() -> set.contains(5));
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      armed.set(false);
      assertTrue(set.remove(5));
      assertTrue(set.add(5));
      assertTrue(set.contains(5), "5 is present again while the reader is still frozen");
    } finally {
      gate.release();
    }
    assertFalse(reader.join(), "the reader saw the old, marked node");
  }

  @Test
  void bottomLevelIteratorIsSortedSkipsMarkedNodesAndNeverWrites() throws Exception {
    var gate = new StallTest.Gate("skip.afterBottomMark", 1);
    var set = new LockFreeSkipList<Integer>(gate, heights(1, 0));
    for (int k : new int[] {4, 2, 3, 1}) {
      set.add(k);
    }
    var victim = daemon(() -> set.remove(2));
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      Iterator<Integer> it = set.bottomLevel();
      List<Integer> seen = new ArrayList<>();
      while (it.hasNext()) {
        seen.add(it.next());
      }
      assertEquals(List.of(1, 3, 4), seen, "the marked 2 is skipped");
      assertFalse(it.hasNext());
      assertThrows(NoSuchElementException.class, it::next);
      assertEquals(List.of(1, 2, 3, 4), set.levelKeys(0), "iterating must not unlink");
    } finally {
      gate.release();
    }
    assertTrue(victim.join());
    assertEquals(List.of(1, 3, 4), set.toList());
  }

  @Test
  void deleteMinBuiltOnTheBottomLevelRemovesEveryKeyOnceInOrderPerThread() {
    int n = 4_000;
    var set = new LockFreeSkipList<Integer>();
    List<Integer> order = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      order.add(i);
    }
    Collections.shuffle(order, Config.random("deleteMin-setup"));
    for (int key : order) {
      set.add(key);
    }
    int threads = Math.max(4, Config.threads());
    List<List<Integer>> taken = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      taken.add(new ArrayList<>());
    }
    Workers.run(
        threads,
        TIMEOUT,
        id -> {
          while (true) {
            Integer won = null;
            for (Iterator<Integer> it = set.bottomLevel(); it.hasNext() && won == null; ) {
              int key = it.next();
              if (set.remove(key)) {
                won = key;
              }
            }
            if (won == null) {
              return; // a full pass won nothing: the set is empty
            }
            taken.get(id).add(won);
          }
        });
    Set<Integer> all = new HashSet<>();
    for (List<Integer> mine : taken) {
      for (int i = 0; i < mine.size(); i++) {
        assertTrue(all.add(mine.get(i)), "key " + mine.get(i) + " removed twice");
        if (i > 0) {
          assertTrue(mine.get(i - 1) < mine.get(i), "one thread's deleteMin must increase");
        }
      }
    }
    assertEquals(n, all.size(), "every key removed exactly once");
    assertEquals(List.of(), set.toList());
    assertAtRest(set);
  }

  @Test
  void searchesVisitFarFewerNodesThanListWalkWould() {
    int n = 1_024;
    Random random = Config.random("steps");
    var set =
        new LockFreeSkipList<Integer>(
            Hook.NONE,
            () -> Math.min(15, Integer.numberOfTrailingZeros(random.nextInt() | 1 << 15)));
    for (int i = 0; i < n; i++) {
      set.add(i);
    }
    long total = 0;
    for (int i = 0; i < n; i++) {
      total += set.searchSteps(i);
    }
    double average = (double) total / n;
    // A plain list averages n / 2 = 512 steps; a skip list about 2 * log2(n) = 20.
    assertTrue(average < 64, "average steps " + average + " is not logarithmic");
    assertTrue(average > 1, "average steps " + average + " is suspiciously small");
  }

  @Test
  void randomHeightsAreGeometric() {
    var set = new LockFreeSkipList<Integer>();
    for (int i = 0; i < 4_096; i++) {
      set.add(i);
    }
    int level1 = set.levelKeys(1).size();
    int level2 = set.levelKeys(2).size();
    // Expected 2048 and 1024; the bounds are about 8 standard deviations wide.
    assertTrue(level1 > 1_700 && level1 < 2_400, "level 1 has " + level1);
    assertTrue(level2 > 750 && level2 < 1_300, "level 2 has " + level2);
    assertAtRest(set);
  }

  private static Hook armedHook(AtomicBoolean armed, StallTest.Gate gate) {
    return point -> {
      if (armed.get()) {
        gate.at(point);
      }
    };
  }

  /** A helper thread that keeps its result or failure so the test can assert on it. */
  private static final class Task<T> {
    private final AtomicReference<Object> outcome = new AtomicReference<>();
    private final Thread thread;

    Task(Supplier<T> body) {
      thread =
          new Thread(() -> {
            try {
              outcome.set(new Result(body.get()));
            } catch (Throwable t) {
              outcome.set(t);
            }
          });
      thread.setDaemon(true);
      thread.start();
    }

    /** Waits for the thread, rethrows its failure, and returns its result. */
    @SuppressWarnings("unchecked")
    T join() throws InterruptedException {
      thread.join(5_000);
      assertFalse(thread.isAlive(), "helper thread did not finish");
      Object o = outcome.get();
      if (o instanceof Throwable t) {
        throw new AssertionError("helper thread failed", t);
      }
      return (T) ((Result) o).value();
    }

    private record Result(Object value) {}
  }

  private static Task<Boolean> daemon(BooleanSupplier body) {
    return new Task<>(body::getAsBoolean);
  }

  @Test
  void nullHookIsRejectedAtConstruction() {
    assertThrows(NullPointerException.class, () -> new LockFreeSkipList<Integer>(null));
  }
}
