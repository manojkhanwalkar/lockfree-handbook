package handbook.ex15_listset;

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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

class LockFreeListSetTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(20);

  record Add(int key) {}

  record Remove(int key) {}

  record Contains(int key) {}

  /** Sequential set model: the state is the immutable sorted set of present keys. */
  private static final LinChecker.Model<Set<Integer>> MODEL =
      new LinChecker.Model<>() {
        @Override
        public Set<Integer> init() {
          return Set.of();
        }

        @Override
        public Optional<Set<Integer>> step(Set<Integer> state, Object op, Object result) {
          if (op instanceof Add a) {
            boolean absent = !state.contains(a.key());
            if (!result.equals(absent)) {
              return Optional.empty();
            }
            var next = new TreeSet<>(state);
            next.add(a.key());
            return Optional.of(Set.copyOf(next));
          }
          if (op instanceof Remove r) {
            boolean present = state.contains(r.key());
            if (!result.equals(present)) {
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

  @Test
  void sequentialAddRemoveContains() {
    var set = new LockFreeListSet<Integer>();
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
  void keepsElementsSortedWhateverTheInsertOrder() {
    var set = new LockFreeListSet<Integer>();
    for (int k : new int[] {5, 1, 9, 3, 7, 3, 1}) {
      set.add(k);
    }
    assertEquals(List.of(1, 3, 5, 7, 9), set.toList());
    set.remove(5);
    set.remove(1);
    set.remove(9);
    assertEquals(List.of(3, 7), set.toList());
    assertEquals(2, set.physicalLength(), "single-threaded removes leave no marked nodes");
  }

  @Test
  void rejectsNull() {
    var set = new LockFreeListSet<String>();
    assertThrows(NullPointerException.class, () -> set.add(null));
    assertThrows(NullPointerException.class, () -> set.remove(null));
    assertThrows(NullPointerException.class, () -> set.contains(null));
  }

  @Test
  void collidingHashCodesCannotLoseItems() {
    var set = new LockFreeListSet<Colliding>();
    for (int i = 0; i < 50; i++) {
      assertTrue(set.add(new Colliding(i)));
    }
    assertFalse(set.add(new Colliding(7)), "compareTo equal means the same element");
    for (int i = 0; i < 50; i++) {
      assertTrue(set.contains(new Colliding(i)));
    }
    assertTrue(set.remove(new Colliding(7)));
    assertFalse(set.contains(new Colliding(7)));
    assertTrue(set.contains(new Colliding(8)), "removing one colliding element keeps the others");
    assertEquals(49, set.toList().size());
  }

  @Test
  void linearizable() {
    LinChecker.stress(
        2_000,
        4,
        5,
        "listset",
        () -> {
          var set = new LockFreeListSet<Integer>();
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
  void perKeyBalanceMatchesContainsAndListStaysSorted() {
    int keys = 32;
    var set = new LockFreeListSet<Integer>();
    var balance = new AtomicIntegerArray(keys);
    Workers.run(
        Math.max(4, Config.threads()),
        TIMEOUT,
        id -> {
          var random = Config.random("balance" + id);
          for (int i = 0; i < 20_000; i++) {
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
    for (int i = 1; i < present.size(); i++) {
      assertTrue(present.get(i - 1) < present.get(i), "list must be strictly increasing");
    }
    assertTrue(set.physicalLength() <= keys, "no duplicates may be linked");
  }

  @Test
  void containsNeverWritesSoMarkedNodeStaysLinked() throws Exception {
    var gate = new StallTest.Gate("remove.afterMark", 1);
    var set = new LockFreeListSet<Integer>(gate);
    for (int k = 1; k <= 3; k++) {
      set.add(k);
    }
    Thread victim = daemon(() -> set.remove(2));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      assertFalse(set.contains(2), "a marked node is already removed");
      assertTrue(set.contains(3), "contains walks past the marked node to later keys");
      assertEquals(List.of(1, 3), set.toList());
      assertEquals(3, set.physicalLength(), "contains must not unlink: it never writes");
    } finally {
      gate.release();
    }
    victim.join(5_000);
    assertFalse(victim.isAlive());
  }

  @Test
  void anotherCallUnlinksTheFrozenRemoversNode() throws Exception {
    var gate = new StallTest.Gate("remove.afterMark", 1);
    var set = new LockFreeListSet<Integer>(gate);
    for (int k = 1; k <= 3; k++) {
      set.add(k);
    }
    Thread victim = daemon(() -> set.remove(2));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      assertTimeoutPreemptively(Duration.ofSeconds(5), () -> set.add(4));
      assertEquals(List.of(1, 3, 4), set.toList());
      assertEquals(3, set.physicalLength(), "the marked node is gone, not just hidden");
      // The same key can be added again while the victim is still frozen.
      assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(5), () -> set.add(2)));
      assertEquals(List.of(1, 2, 3, 4), set.toList());
    } finally {
      gate.release();
    }
    victim.join(5_000);
    assertFalse(victim.isAlive());
    assertTrue(set.contains(2), "the victim's late unlink must not remove the re-added 2");
    assertEquals(List.of(1, 2, 3, 4), set.toList());
  }

  @Test
  void twoRemoversOfTheSameKeyCannotBothSucceed() throws Exception {
    var gate = new StallTest.Gate("remove.afterMark", 1);
    var set = new LockFreeListSet<Integer>(gate);
    set.add(1);
    Thread victim = daemon(() -> set.remove(1));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      assertFalse(
          assertTimeoutPreemptively(Duration.ofSeconds(5), () -> set.remove(1)),
          "the key is already marked, so the second remove must report false");
    } finally {
      gate.release();
    }
    victim.join(5_000);
    assertFalse(set.contains(1));
  }

  @Test
  void othersFinishWhileRemoverFrozenAfterMark() {
    var gate = new StallTest.Gate("remove.afterMark", 1);
    var set = new LockFreeListSet<Integer>(gate);
    for (int k = 0; k < 8; k++) {
      set.add(k);
    }
    // The others work on the same keys as the victim, so they all walk past its marked node.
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
  void othersFinishWhileAdderFrozenBeforeCas() {
    var gate = new StallTest.Gate("add.beforeCas", 1);
    var set = new LockFreeListSet<Integer>(gate);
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

  @Test
  void oneThreadFinishesWhileThreeRemoversFrozen() throws Exception {
    var gate = new StallTest.Gate("remove.afterMark", 3);
    var set = new LockFreeListSet<Integer>(gate);
    for (int k = 0; k < 6; k++) {
      set.add(k);
    }
    List<Thread> victims = new ArrayList<>();
    for (int k = 1; k <= 3; k++) {
      int key = k;
      victims.add(daemon(() -> set.remove(key)));
    }
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)), "three removers should freeze");
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> {
            assertTrue(set.add(10));
            assertFalse(set.contains(2));
            assertTrue(set.remove(4));
          });
      assertEquals(List.of(0, 5, 10), set.toList());
      assertEquals(3, set.physicalLength(), "all marked nodes were unlinked by the one thread");
    } finally {
      gate.release();
    }
    for (Thread t : victims) {
      t.join(5_000);
      assertFalse(t.isAlive());
    }
  }

  @Test
  void adderFrozenBeforeCasRetriesWhenItsWindowGoesStale() throws Exception {
    var arrivals = new AtomicInteger();
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("add.beforeCas", 1);
    Hook counting =
        point -> {
          if (armed.get()) {
            arrivals.incrementAndGet();
            gate.at(point);
          }
        };
    var set = new LockFreeListSet<Integer>(counting);
    set.add(10);
    armed.set(true);
    Thread victim = daemon(() -> set.add(20));
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      // Linking 15 after 10 changes 10.next, so the frozen CAS (which expects null) must fail.
      assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(5), () -> set.add(15)));
    } finally {
      gate.release();
    }
    victim.join(5_000);
    assertFalse(victim.isAlive());
    assertEquals(List.of(10, 15, 20), set.toList());
    // victim: frozen attempt + retry; the 15 insert: one attempt.
    assertEquals(3, arrivals.get(), "the stale CAS must fail and the add must retry");
  }

  @Test
  void separateFlagLosesAnInsertWhereTheMarkedPointerKeepsIt() throws Exception {
    // Same interleaving on both sets: an adder chooses 5 as predecessor of 7, freezes before its
    // CAS, then 5 is removed completely, then the adder continues.
    // The gates are armed only after the setup add(5), which would otherwise freeze the test.
    var armed = new AtomicBoolean();
    var brokenGate = new StallTest.Gate("add.beforeCas", 1);
    var broken = new BrokenFlagListSet<Integer>(armedHook(armed, brokenGate));
    broken.add(5);
    var realGate = new StallTest.Gate("add.beforeCas", 1);
    var real = new LockFreeListSet<Integer>(armedHook(armed, realGate));
    real.add(5);
    armed.set(true);

    freezeAddRemoveFive(brokenGate, () -> broken.add(7), () -> broken.remove(5));
    freezeAddRemoveFive(realGate, () -> real.add(7), () -> real.remove(5));

    assertFalse(broken.contains(7), "the separate flag lost the insert (add returned true)");
    assertTrue(real.contains(7), "the mark inside the pointer makes the stale CAS fail");
    assertEquals(List.of(7), real.toList());
  }

  @Test
  void brokenSetSequentialBehaviour() {
    var broken = new BrokenFlagListSet<Integer>(Hook.NONE);
    assertTrue(broken.add(2));
    assertTrue(broken.add(1));
    assertFalse(broken.add(2));
    assertTrue(broken.contains(1));
    assertFalse(broken.remove(9));
    assertTrue(broken.remove(1));
    assertFalse(broken.contains(1));
    assertTrue(broken.contains(2));
  }

  /** Runs {@code add} until it freezes before its CAS, runs {@code remove}, then lets it go. */
  private static void freezeAddRemoveFive(StallTest.Gate gate, Runnable add, BooleanSupplier remove)
      throws InterruptedException {
    Thread adder = daemon(add);
    boolean frozen = gate.awaitFrozen(Duration.ofSeconds(5));
    boolean removed = assertTimeoutPreemptively(Duration.ofSeconds(5), remove::getAsBoolean);
    gate.release();
    adder.join(5_000);
    assertTrue(frozen && removed);
    assertFalse(adder.isAlive());
  }

  private static Hook armedHook(AtomicBoolean armed, StallTest.Gate gate) {
    return point -> {
      if (armed.get()) {
        gate.at(point);
      }
    };
  }

  private static Thread daemon(Runnable body) {
    Thread t = new Thread(body);
    t.setDaemon(true);
    t.start();
    return t;
  }
}
