package handbook.ex16_hashset;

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
import handbook.common.structures.SplitOrderedSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import org.junit.jupiter.api.Test;

class SplitOrderedSetTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(20);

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

  private static SplitOrderedSet<Integer> identity() {
    return new SplitOrderedSet<>(x -> x);
  }

  private static SplitOrderedSet<Integer> identity(Hook hook) {
    return new SplitOrderedSet<>(x -> x, hook);
  }

  private static SplitOrderedSet<Integer> threeHashes() {
    return new SplitOrderedSet<>(x -> x % 3);
  }

  @Test
  void keyFunctionsMatchTheSpec() {
    assertEquals(1, SplitOrderedSet.itemKey(0), "item keys are odd: reverse(0x80000000) is 1");
    assertEquals(0xFFFFFFFF, SplitOrderedSet.itemKey(-1));
    assertEquals(0, SplitOrderedSet.sentinelKey(0));
    assertEquals(0x80000000, SplitOrderedSet.sentinelKey(1), "reverse(1)");
    assertEquals(0x40000000, SplitOrderedSet.sentinelKey(2));
    assertEquals(0, SplitOrderedSet.parent(1));
    assertEquals(1, SplitOrderedSet.parent(3));
    assertEquals(1, SplitOrderedSet.parent(5));
    assertEquals(5, SplitOrderedSet.parent(13));
    for (int h : new int[] {0, 1, -1, 12345, Integer.MIN_VALUE}) {
      assertEquals(1, SplitOrderedSet.itemKey(h) & 1, "item key odd for hash " + h);
    }
    for (int i = 0; i < SplitOrderedSet.MAX_BUCKETS; i += 37) {
      assertEquals(0, SplitOrderedSet.sentinelKey(i) & 1, "sentinel key even for index " + i);
    }
  }

  @Test
  void sequentialAddRemoveContains() {
    var set = identity();
    assertFalse(set.contains(5));
    assertFalse(set.remove(5));
    assertTrue(set.add(5));
    assertFalse(set.add(5), "a second add of the same element reports false");
    assertTrue(set.contains(5));
    assertTrue(set.remove(5));
    assertFalse(set.remove(5), "a second remove reports false");
    assertFalse(set.contains(5));
    assertTrue(set.add(5), "an element can come back after removal");
  }

  @Test
  void rejectsNull() {
    var set = new SplitOrderedSet<String>(String::length);
    assertThrows(NullPointerException.class, () -> set.add(null));
    assertThrows(NullPointerException.class, () -> set.remove(null));
    assertThrows(NullPointerException.class, () -> set.contains(null));
    assertThrows(NullPointerException.class, () -> new SplitOrderedSet<String>(null));
  }

  @Test
  void negativeAndExtremeHashesWork() {
    // The key compare is unsigned: sentinel 1 has the key 0x80000000, which is negative as an int.
    var set = identity();
    int[] values = {-1, Integer.MIN_VALUE, Integer.MAX_VALUE, 0, 1, -12345};
    for (int v : values) {
      assertTrue(set.add(v), "add " + v);
    }
    for (int v : values) {
      assertTrue(set.contains(v), "contains " + v);
      assertFalse(set.add(v), "second add " + v);
    }
    assertEquals(values.length, set.toList().size());
    assertTrue(set.remove(Integer.MIN_VALUE));
    assertFalse(set.contains(Integer.MIN_VALUE));
  }

  @Test
  void bucketSentinelsAreOrderedAndItemsSitInTheirBucket() {
    var set = identity();
    for (int i = 0; i < 64; i++) {
      assertTrue(set.add(i * 7));
    }
    assertEquals(16, set.tableSize());
    checkListShape(set, x -> x);
  }

  /** The sentinels appear once each in reversed-index order and every item follows its bucket. */
  private static void checkListShape(SplitOrderedSet<Integer> set, ToIntFunction<Integer> hasher) {
    int size = set.tableSize();
    List<String> nodes = set.describe();
    Set<Integer> seen = new HashSet<>();
    long lastKey = -1;
    int current = 0;
    for (String n : nodes) {
      if (n.startsWith("S")) {
        int index = Integer.parseInt(n.substring(1));
        assertTrue(seen.add(index), "sentinel " + index + " appears twice");
        long key = Integer.toUnsignedLong(Integer.reverse(index));
        assertTrue(key > lastKey, "sentinels out of order at " + n);
        lastKey = key;
        current = index;
      } else {
        int hash = hasher.applyAsInt(Integer.parseInt(n));
        int bucket = hash & (size - 1);
        // The item's bucket sentinel, or an ancestor, is the nearest sentinel before it, and no
        // sentinel of a deeper bucket of this item's chain sits between them.
        int ancestor = bucket;
        while (!seen.contains(ancestor)) {
          ancestor = SplitOrderedSet.parent(ancestor);
        }
        assertEquals(
            ancestor,
            current,
            "item " + n + " follows S" + current + " but belongs after S" + ancestor);
      }
    }
  }

  @Test
  void collidingHashesKeepEveryItemOnceAndInInsertionOrder() {
    var set = threeHashes();
    // 9, 3, 6, 12 all hash to 0: one run. Items must stay in the order they were added.
    for (int v : new int[] {9, 3, 6, 12}) {
      assertTrue(set.add(v));
    }
    assertEquals(List.of("S0", "9", "3", "6", "12"), set.describe(), "insertion order in the run");
    assertFalse(set.add(6), "an equal item in the middle of a run is found by equals");
    assertFalse(set.add(12), "an equal item at the end of the run is found too");
    assertFalse(set.add(9), "an equal item at the start of the run is found too");
    assertEquals(4, set.toList().size());
    assertTrue(set.remove(3));
    assertFalse(set.contains(3));
    assertTrue(set.contains(6), "removing one colliding element keeps the others");
    assertTrue(set.add(3), "a removed item re-enters at the end of the run");
    assertEquals(List.of("S0", "9", "6", "12", "3"), set.describe());
  }

  @Test
  void manyCollidingItemsCannotLoseOrDuplicate() {
    var set = threeHashes();
    for (int i = 0; i < 60; i++) {
      assertTrue(set.add(i));
    }
    for (int i = 0; i < 60; i++) {
      assertFalse(set.add(i), "second add " + i);
      assertTrue(set.contains(i), "contains " + i);
    }
    assertEquals(60, set.toList().size());
    assertEquals(60, new HashSet<>(set.toList()).size(), "no duplicates");
  }

  @Test
  void tableDoublesWhenAverageLoadPassesFour() {
    var set = identity();
    for (int i = 0; i < 8; i++) {
      set.add(i);
    }
    assertEquals(2, set.tableSize(), "8 items in 2 buckets is load 4, not more");
    set.add(8);
    assertEquals(4, set.tableSize(), "the 9th item passes load 4");
    for (int i = 9; i < 16; i++) {
      set.add(i);
    }
    assertEquals(4, set.tableSize());
    set.add(16);
    set.add(17);
    assertEquals(8, set.tableSize(), "the 17th item passes load 4 at 4 buckets");
  }

  @Test
  void growthStopsAtTheMaximum() {
    var set = identity();
    int n = 4 * SplitOrderedSet.MAX_BUCKETS + 2_000;
    for (int i = 0; i < n; i++) {
      set.add(i);
    }
    assertEquals(SplitOrderedSet.MAX_BUCKETS, set.tableSize());
    assertEquals(n, set.approximateSize());
    for (int i = 0; i < n; i += 997) {
      assertTrue(set.contains(i), "contains " + i);
    }
  }

  @Test
  void removalsKeepTheCountHonestSoTheTableDoesNotGrow() {
    var set = identity();
    for (int round = 0; round < 6; round++) {
      for (int i = 0; i < 8; i++) {
        assertTrue(set.add(i));
      }
      for (int i = 0; i < 8; i++) {
        assertTrue(set.remove(i));
      }
    }
    assertEquals(0, set.approximateSize());
    assertEquals(2, set.tableSize(), "add and remove cycles must not look like growth");
  }

  @Test
  void resizeMovesNoItem() {
    var set = identity();
    for (int i = 0; i < 8; i++) {
      set.add(i);
    }
    final List<String> before = items(set);
    set.add(100);
    assertEquals(4, set.tableSize());
    List<String> after = items(set);
    after.remove("100");
    assertEquals(before, after, "the items keep their order: nothing moved");
    for (int i = 0; i < 8; i++) {
      assertTrue(set.contains(i));
    }
  }

  private static List<String> items(SplitOrderedSet<Integer> set) {
    var out = new ArrayList<>(set.describe());
    out.removeIf(s -> s.startsWith("S"));
    return out;
  }

  @Test
  void containsAndRemoveDoNotCreateSentinels() {
    var set = identity();
    set.add(2);
    assertEquals(List.of("S0", "2"), set.describe());
    assertFalse(set.contains(1), "bucket 1 does not exist yet");
    assertFalse(set.remove(1));
    assertEquals(List.of("S0", "2"), set.describe(), "only add creates a sentinel");
    set.add(1);
    assertEquals(List.of("S0", "2", "S1", "1"), set.describe());
    assertTrue(set.contains(1));
  }

  @Test
  void addCreatesTheParentSentinelFirst() {
    var set = identity();
    for (int i = 0; i < 9; i++) {
      set.add(i * 4);
    }
    assertEquals(4, set.tableSize());
    // Item 7 is in bucket 3, whose parent is bucket 1: both sentinels must appear.
    set.add(7);
    List<String> nodes = set.describe();
    assertTrue(nodes.contains("S1"), "parent sentinel S1 is created first: " + nodes);
    assertTrue(nodes.contains("S3"), nodes.toString());
    assertTrue(nodes.indexOf("S3") > nodes.indexOf("S1"), "S3 sits after S1 in key order");
    assertEquals(1, nodes.stream().filter("S3"::equals).count());
  }

  @Test
  void racingBucketCreationsAgreeOnOneSentinel() throws Exception {
    var gate = new StallTest.Gate("bucket.beforeLink", 2);
    var set = identity(gate);
    // Items 1 and 3 both live in bucket 1 of 2; neither thread finds the sentinel yet.
    var first = daemon(() -> set.add(1));
    var second = daemon(() -> set.add(3));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)), "both creators should freeze");
    } finally {
      gate.release();
    }
    assertTrue(first.join());
    assertTrue(second.join());
    List<String> nodes = set.describe();
    assertEquals(1, nodes.stream().filter("S1"::equals).count(), "one sentinel only: " + nodes);
    assertTrue(set.contains(1));
    assertTrue(set.contains(3));
    checkListShape(set, x -> x);
  }

  @Test
  void racingAddsOfTheSameCollidingItemInsertOnlyOne() throws Exception {
    var gate = new StallTest.Gate("add.beforeCas", 2);
    var gated = new SplitOrderedSet<Integer>(x -> x % 3, gate);
    var first = daemon(() -> gated.add(9));
    var second = daemon(() -> gated.add(9));
    boolean[] results = new boolean[2];
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)), "both adders should freeze");
    } finally {
      gate.release();
    }
    results[0] = first.join();
    results[1] = second.join();
    assertTrue(results[0] ^ results[1], "exactly one add wins the CAS at the run's end");
    assertEquals(List.of(9), gated.toList());
  }

  @Test
  void perKeyBalanceMatchesContainsAcrossResizes() {
    balance(identity(), x -> x, 4_096, 20_000, "grow");
  }

  @Test
  void perKeyBalanceWithCollisions() {
    balance(threeHashes(), x -> x % 3, 48, 20_000, "collide");
  }

  private static void balance(
      SplitOrderedSet<Integer> set,
      ToIntFunction<Integer> hasher,
      int keys,
      int ops,
      String label) {
    var balance = new AtomicIntegerArray(keys);
    Workers.run(
        Math.max(4, Config.threads()),
        TIMEOUT,
        id -> {
          var random = Config.random(label + id);
          for (int i = 0; i < ops; i++) {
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
    Set<Integer> present = new HashSet<>(set.toList());
    assertEquals(set.toList().size(), present.size(), "no duplicates may be linked");
    for (int key = 0; key < keys; key++) {
      int net = balance.get(key);
      assertTrue(net == 0 || net == 1, "key " + key + " net " + net + " is not 0 or 1");
      assertEquals(net == 1, present.contains(key), "key " + key);
      assertEquals(net == 1, set.contains(key), "key " + key);
    }
    assertEquals(present.size(), set.approximateSize(), "the counter agrees at rest");
    checkListShape(set, hasher);
  }

  @Test
  void concurrentAddsCrossSeveralResizesAndLoseNothing() {
    var set = identity();
    int threads = Math.max(4, Config.threads());
    int perThread = 6_000;
    Workers.run(
        threads,
        TIMEOUT,
        id -> {
          for (int i = 0; i < perThread; i++) {
            if (!set.add(id * perThread + i)) {
              throw new AssertionError("distinct item reported as present: " + id + "," + i);
            }
          }
        });
    int total = threads * perThread;
    assertEquals(total, set.toList().size());
    assertEquals(total, new HashSet<>(set.toList()).size(), "no duplicates");
    assertEquals(total, set.approximateSize());
    assertTrue(set.tableSize() >= 1_024, "table grew to " + set.tableSize());
    checkListShape(set, x -> x);
  }

  @Test
  void readersAlwaysFindStableItemsWhileTheTableGrows() throws Exception {
    var set = identity();
    for (int i = 0; i < 64; i++) {
      set.add(i * 1_000_003);
    }
    var stop = new AtomicBoolean();
    var failure = new AtomicReference<Throwable>();
    Thread reader =
        new Thread(() -> {
          try {
            while (!stop.get()) {
              for (int i = 0; i < 64; i++) {
                if (!set.contains(i * 1_000_003)) {
                  throw new AssertionError("stable item " + i + " vanished during a resize");
                }
              }
            }
          } catch (Throwable t) {
            failure.set(t);
          }
        });
    reader.setDaemon(true);
    reader.start();
    try {
      Workers.run(
          4,
          TIMEOUT,
          id -> {
            for (int i = 0; i < 10_000; i++) {
              set.add(1 + id + 4 * i);
            }
          });
    } finally {
      stop.set(true);
    }
    reader.join(5_000);
    assertFalse(reader.isAlive(), "reader did not stop");
    assertEquals(null, failure.get(), "reader failed");
    assertTrue(set.tableSize() >= 8_192, "table grew to " + set.tableSize());
  }

  @Test
  void containsFalseWhenNodeWasReplacedByAnEqualOneBeforeTheMarkRead() throws Exception {
    // contains holds the old node for 5, then 5 is removed and added again (a new node). The call
    // returns false: it linearizes when the old node was marked, not at the later mark read.
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("contains.beforeMarkRead", 1);
    var set = identity(armedHook(armed, gate));
    set.add(5);
    armed.set(true);
    var reader = daemon(() -> set.contains(5));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      armed.set(false);
      assertTrue(within(() -> set.remove(5)));
      assertTrue(within(() -> set.add(5)));
      assertTrue(within(() -> set.contains(5)), "5 is present again while the reader is frozen");
    } finally {
      gate.release();
    }
    assertFalse(reader.join(), "the reader saw the old, marked node");
  }

  @Test
  void containsPassesMarkedEqualNodeInTheRunAndSeesLaterOnes() throws Exception {
    // Equal-key items 9 then 3 (hash 0), run order [9, 3]. The reader holds 9 and is frozen before
    // reading its mark. 9 is removed and added again: the run is now [3, 9']. The reader sees the
    // old 9 marked, keeps walking through 3 and reaches 9', a later equal node, so it returns true.
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("contains.beforeMarkRead", 1);
    var set = new SplitOrderedSet<Integer>(x -> x % 3, armedHook(armed, gate));
    set.add(9);
    set.add(3);
    armed.set(true);
    var reader = daemon(() -> set.contains(9));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      armed.set(false);
      assertTrue(within(() -> set.remove(9)));
      assertTrue(within(() -> set.add(9)));
    } finally {
      gate.release();
    }
    assertTrue(reader.join(), "the reader must reach the re-added 9 behind 3");
  }

  @Test
  void sentinelIsNotLinkedBehindRemovedPredecessor() throws Exception {
    // add(1) must create sentinel 1 after item 2. It freezes with pred = item 2; 2 is removed
    // (marked); on release the link CAS must fail (expected mark false) and the sentinel must be
    // linked at a live place, or S1 would hang off an unlinked node and vanish from the list.
    var gate = new StallTest.Gate("bucket.beforeLink", 1);
    var set = identity(gate);
    set.add(2);
    var adder = daemon(() -> set.add(1));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      assertTrue(within(() -> set.remove(2)));
    } finally {
      gate.release();
    }
    assertTrue(adder.join());
    assertEquals(List.of("S0", "S1", "1"), set.describe());
  }

  @Test
  void anotherCallUnlinksTheFrozenRemoversNodeAndTheKeyCanComeBack() throws Exception {
    var gate = new StallTest.Gate("remove.afterMark", 1);
    var set = identity(gate);
    for (int k = 0; k < 3; k++) {
      set.add(k);
    }
    var victim = daemon(() -> set.remove(1));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      assertFalse(within(() -> set.contains(1)), "a marked node is already removed");
      assertTrue(within(() -> set.add(1)));
      assertTrue(within(() -> set.contains(1)));
    } finally {
      gate.release();
    }
    assertTrue(victim.join(), "the frozen remove still succeeded");
    assertTrue(set.contains(1), "the victim's late unlink must not remove the re-added 1");
    assertEquals(3, set.toList().size());
  }

  @Test
  void removerThatLostTheMarkRaceReportsFalse() throws Exception {
    // Both removers are past find: A is frozen just before its mark, B removes the key. A's mark
    // CAS must then fail; attemptMark would succeed again and A would report true as well.
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("remove.beforeMark", 1);
    var set = identity(armedHook(armed, gate));
    set.add(5);
    armed.set(true);
    var loser = daemon(() -> set.remove(5));
    boolean winner;
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      winner = within(() -> set.remove(5));
    } finally {
      gate.release();
    }
    assertTrue(winner, "the remover that marked the node reports true");
    assertFalse(loser.join(), "two removers of one element must not both report true");
    assertFalse(set.contains(5));
  }

  @Test
  void twoRemoversOfTheSameKeyCannotBothSucceed() throws Exception {
    var gate = new StallTest.Gate("remove.afterMark", 1);
    var set = identity(gate);
    set.add(1);
    var victim = daemon(() -> set.remove(1));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      assertFalse(
          within(() -> set.remove(1)),
          "the key is already marked, so the second remove must report false");
    } finally {
      gate.release();
    }
    assertTrue(victim.join());
    assertFalse(set.contains(1));
    assertEquals(0, set.approximateSize());
  }

  @Test
  void removeRetriesWhenItsMarkCasFails() throws Exception {
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("remove.beforeMark", 1);
    var set = new SplitOrderedSet<Integer>(x -> x % 3, armedHook(armed, gate));
    set.add(3);
    armed.set(true);
    var remover = daemon(() -> set.remove(3));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      armed.set(false);
      // Linking 6 behind 3 (same run) changes 3.next, so the frozen mark CAS must fail.
      assertTrue(within(() -> set.add(6)));
    } finally {
      gate.release();
    }
    assertTrue(remover.join(), "the failed mark CAS must be retried, not reported as false");
    assertEquals(List.of(6), set.toList());
  }

  @Test
  void adderFrozenBeforeCasRetriesWhenItsWindowGoesStale() throws Exception {
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("add.beforeCas", 1);
    var set = new SplitOrderedSet<Integer>(x -> x % 3, armedHook(armed, gate));
    set.add(3);
    armed.set(true);
    var victim = daemon(() -> set.add(9));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      // 6 joins the same run after 3, so the frozen CAS (which expects the end) must fail.
      assertTrue(within(() -> set.add(6)));
    } finally {
      gate.release();
    }
    assertTrue(victim.join(), "the retried add must succeed");
    assertEquals(3, set.toList().size());
    assertTrue(set.contains(9));
  }

  @Test
  void othersFinishWhileResizerIsFrozenBeforeItsCas() throws Exception {
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("resize.beforeCas", 1);
    var set = identity(armedHook(armed, gate));
    for (int i = 0; i < 8; i++) {
      set.add(i);
    }
    armed.set(true);
    // The 9th item decides to double the table and freezes right before the CAS.
    var victim = daemon(() -> set.add(8));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)), "the resizer should freeze");
      assertEquals(2, set.tableSize(), "nothing is resized while it is frozen");
      armed.set(false);
      // The others add, look up and remove across the same buckets, and cross the threshold
      // themselves; they must finish and grow the table without the frozen thread.
      assertTimeoutPreemptively(
          Duration.ofSeconds(10),
          () -> {
            for (int i = 100; i < 140; i++) {
              set.add(i);
              assertTrue(set.contains(i));
            }
            for (int i = 100; i < 110; i++) {
              assertTrue(set.remove(i));
            }
          });
      assertTrue(set.tableSize() >= 4, "others doubled the table: " + set.tableSize());
      int sizeWhileFrozen = set.tableSize();
      gate.release();
      assertTrue(victim.join());
      assertEquals(sizeWhileFrozen, set.tableSize(), "the frozen CAS expected the old size");
    } finally {
      gate.release();
    }
  }

  @Test
  void othersFinishWhileBucketCreatorIsFrozenBeforeItsLink() {
    var gate = new StallTest.Gate("bucket.beforeLink", 1);
    var set = identity(gate);
    // The victim creates sentinel 1; the others add into bucket 1 too, so they create or find it.
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> set.add(1),
            3,
            id -> {
              for (int i = 0; i < 1_000; i++) {
                int key = 3 + 2 * (id * 1_000 + i);
                set.add(key);
                set.contains(key);
                set.remove(key);
              }
            },
            TIMEOUT);
    assertTrue(ok, "others must finish while one creator is frozen before its sentinel CAS");
  }

  @Test
  void othersFinishWhileRemoverIsFrozenAfterItsMark() {
    var gate = new StallTest.Gate("remove.afterMark", 1);
    var set = identity(gate);
    for (int k = 0; k < 8; k++) {
      set.add(k);
    }
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> set.remove(3),
            3,
            id -> {
              for (int i = 0; i < 2_000; i++) {
                int key = i % 8;
                set.add(key);
                set.contains(key);
                set.remove(key);
              }
            },
            TIMEOUT);
    assertTrue(ok, "others must finish while one remover is frozen after its mark");
  }

  @Test
  void othersFinishWhileAdderIsFrozenBeforeItsCas() {
    var gate = new StallTest.Gate("add.beforeCas", 1);
    var set = identity(gate);
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> set.add(3),
            3,
            id -> {
              for (int i = 0; i < 2_000; i++) {
                int key = i % 8;
                set.add(key);
                set.contains(key);
                set.remove(key);
              }
            },
            TIMEOUT);
    assertTrue(ok, "others must finish while one adder is frozen before its CAS");
  }

  /** Runs {@code body} on the calling side with a 5 s limit, so a blocked call fails the test. */
  private static boolean within(BooleanSupplier body) {
    return assertTimeoutPreemptively(Duration.ofSeconds(5), body::getAsBoolean);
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

  /** Runs the LinChecker stress on a set built by {@code factory}. */
  private static void stress(Supplier<SplitOrderedSet<Integer>> factory, int keys, String label) {
    LinChecker.stress(
        2_000,
        4,
        5,
        label,
        () -> {
          var set = factory.get();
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
          int key = r.nextInt(keys);
          return switch (r.nextInt(3)) {
            case 0 -> new Add(key);
            case 1 -> new Remove(key);
            default -> new Contains(key);
          };
        },
        MODEL);
  }

  @Test
  void historiesAreLinearizableWithCollisions() {
    stress(SplitOrderedSetTest::threeHashes, 6, "hashset-collide");
  }

  @Test
  void historiesAreLinearizableWithDistinctHashes() {
    stress(SplitOrderedSetTest::identity, 4, "hashset-identity");
  }

  @Test
  void nullHookIsRejectedAtConstruction() {
    assertThrows(
        NullPointerException.class, () -> new SplitOrderedSet<Integer>(Object::hashCode, null));
  }
}
