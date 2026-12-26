package handbook.ex04_snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.structures.AtomicSnapshot;
import handbook.common.structures.AtomicSnapshot.Scan;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * Single-threaded and hook-driven tests of the wait-free snapshot. An "adversary" runs inside the
 * hook on the scanning thread and writes slots between collects, which makes the interleavings
 * exact and repeatable. These tests cannot detect a missing {@code volatile} or a too-weak memory
 * ordering on x86 (the hardware already orders these accesses); the concurrent tests only make such
 * a bug more likely to show.
 */
class AtomicSnapshotTest {
  private static final Duration LIMIT = Duration.ofSeconds(10);

  /**
   * Rounds the "endless" adversary lasts. Finite on purpose: if helping broke, the scan would end
   * after this many rounds and fail the exact collect count, instead of spinning until FOREVER
   * rounds.
   */
  private static final int FOREVER = 10_000;

  /** A snapshot plus the sequence of states its adversary produced, oldest first. */
  private static final class Rig {
    final AtomicSnapshot<Integer> snapshot;
    final List<List<Integer>> states = new ArrayList<>();
    final AtomicInteger rounds = new AtomicInteger();
    private final int[] model;
    private final AtomicBoolean inside = new AtomicBoolean();
    private AtomicSnapshot<Integer> self;

    /**
     * After each collect, while fewer than {@code limit} rounds have run, the adversary writes slot
     * {@code pick(round)} with the round number. Calls made from inside the adversary's own update
     * are ignored, otherwise its embedded scan would trigger the adversary again.
     */
    Rig(int n, int limit, IntUnaryOperator pick) {
      model = new int[n];
      states.add(current());
      snapshot =
          new AtomicSnapshot<>(
              n,
              0,
              point -> {
                if (!point.equals("snap.afterCollect") || !inside.compareAndSet(false, true)) {
                  return;
                }
                try {
                  int round = rounds.incrementAndGet();
                  if (round <= limit) {
                    int slot = pick.applyAsInt(round);
                    self.update(slot, round);
                    model[slot] = round;
                    states.add(current());
                  }
                } finally {
                  inside.set(false);
                }
              });
      self = snapshot;
    }

    private List<Integer> current() {
      List<Integer> copy = new ArrayList<>();
      for (int v : model) {
        copy.add(v);
      }
      return List.copyOf(copy);
    }
  }

  @Test
  void freshSnapshotHoldsTheInitialValueEverywhere() {
    AtomicSnapshot<String> s = new AtomicSnapshot<>(3, "x");
    assertEquals(List.of("x", "x", "x"), s.scan());
    assertEquals(3, s.size());
  }

  @Test
  void updatesAreVisibleToTheNextScan() {
    AtomicSnapshot<Integer> s = new AtomicSnapshot<>(3, 0);
    s.update(1, 10);
    assertEquals(List.of(0, 10, 0), s.scan());
    s.update(0, 5);
    s.update(1, 11);
    assertEquals(List.of(5, 11, 0), s.scan());
  }

  @Test
  void quietScanTakesExactlyTwoCollects() {
    AtomicSnapshot<Integer> s = new AtomicSnapshot<>(4, 0);
    assertEquals(2, s.scanCounted().collects());
  }

  @Test
  void scanReturnsAnImmutableList() {
    AtomicSnapshot<Integer> s = new AtomicSnapshot<>(2, 0);
    List<Integer> view = s.scan();
    assertThrows(UnsupportedOperationException.class, () -> view.set(0, 1));
    s.update(0, 1);
    assertEquals(List.of(0, 0), view, "an earlier view never changes");
  }

  @Test
  void constructorAndArgumentsAreValidated() {
    assertThrows(IllegalArgumentException.class, () -> new AtomicSnapshot<>(0, 1));
    assertThrows(NullPointerException.class, () -> new AtomicSnapshot<Integer>(1, null));
    assertThrows(NullPointerException.class, () -> new AtomicSnapshot<>(1, 0, null));
    AtomicSnapshot<Integer> s = new AtomicSnapshot<>(2, 0);
    assertThrows(NullPointerException.class, () -> s.update(0, null));
    assertThrows(IndexOutOfBoundsException.class, () -> s.update(2, 1));
    assertThrows(IndexOutOfBoundsException.class, () -> s.update(-1, 1));
    assertEquals(List.of(0, 0), s.scan(), "rejected calls change nothing");
  }

  /**
   * The adversary writes the slots in turn, one write after every collect, for FOREVER rounds. A
   * pure scanner (not one of the writers) needs exactly {@code n + 2} collects: n collects that
   * each show one more slot moved once, then the next shows a second move. Exactly, not just at
   * most: this is the worst case, so it pins the bound from both sides.
   */
  @Test
  void pureScanTakesExactlyTwoPlusSlotsCollectsAgainstRotatingAdversary() {
    for (int count = 1; count <= 8; count++) {
      int n = count;
      Rig rig = new Rig(n, FOREVER, round -> (round - 1) % n);
      Scan<Integer> scan = assertTimeoutPreemptively(LIMIT, rig.snapshot::scanCounted);
      assertEquals(n + 2, scan.collects(), "n = " + n);
    }
  }

  /**
   * The same adversary against the embedded scan of {@code update(me, ...)}: the caller's own slot
   * never moves during its scan, so the adversary rotates over the other slots only and the bound
   * is {@code n + 1}.
   */
  @Test
  void updateScanTakesExactlyOnePlusSlotsCollectsAgainstRotatingAdversary() {
    for (int count = 2; count <= 8; count++) {
      int n = count;
      int me = n - 1;
      AtomicSnapshot<Integer>[] box = newBox();
      AtomicInteger rounds = new AtomicInteger();
      AtomicBoolean inside = new AtomicBoolean();
      AtomicInteger hooks = new AtomicInteger();
      box[0] =
          new AtomicSnapshot<>(
              n,
              0,
              point -> {
                if (point.equals("snap.afterCollect") && inside.compareAndSet(false, true)) {
                  try {
                    hooks.incrementAndGet();
                    int round = rounds.incrementAndGet();
                    box[0].update((round - 1) % (n - 1), round);
                  } finally {
                    inside.set(false);
                  }
                }
              });
      assertTimeoutPreemptively(LIMIT, () -> box[0].update(me, 99));
      assertEquals(n + 1, hooks.get(), "n = " + n + ": one hook call per collect");
    }
  }

  /** Same as above for n = 1: nobody else exists, so the embedded scan is two quiet collects. */
  @Test
  void singleSlotUpdateScansTwice() {
    AtomicInteger collects = new AtomicInteger();
    AtomicSnapshot<Integer> s =
        new AtomicSnapshot<>(
            1,
            0,
            point -> {
              if (point.equals("snap.afterCollect")) {
                collects.incrementAndGet();
              }
            });
    s.update(0, 1);
    assertEquals(2, collects.get());
    assertEquals(List.of(1), s.scan());
  }

  /**
   * The adversary stops after a few rounds: the scan ends with a clean double collect, and what it
   * returns is the state after the last write.
   */
  @Test
  void scanEndsWithCleanCollectOnceTheWritesStop() {
    Rig rig = new Rig(3, 2, round -> round - 1);
    Scan<Integer> scan = rig.snapshot.scanCounted();
    // Collect 1, write; collect 2, write; collect 3 and collect 4 are identical.
    assertEquals(4, scan.collects());
    assertEquals(List.of(1, 2, 0), scan.values());
  }

  /**
   * A borrowed snapshot must be a state that really existed while the scan ran. The adversary's
   * writes are sequential, so the list of its states is the list of all states; the scan's result
   * must be one of them.
   */
  @Test
  void borrowedSnapshotWasTheStateAtSomeInstant() {
    for (int count = 1; count <= 6; count++) {
      int n = count;
      Rig rig = new Rig(n, FOREVER, round -> (round - 1) % n);
      Scan<Integer> scan = assertTimeoutPreemptively(LIMIT, rig.snapshot::scanCounted);
      assertTrue(
          rig.states.contains(scan.values()),
          "n = " + n + ": " + scan.values() + " is not one of " + rig.states);
    }
  }

  /** Slots are a cache line apart and slot 0 does not sit at the array's start. */
  @Test
  void slotsArePaddedAndStayInBounds() {
    assertEquals(16, AtomicSnapshot.STRIDE);
    assertTrue(AtomicSnapshot.cellIndex(0) >= AtomicSnapshot.STRIDE);
    for (int slot = 0; slot < 8; slot++) {
      assertEquals(
          AtomicSnapshot.STRIDE,
          AtomicSnapshot.cellIndex(slot + 1) - AtomicSnapshot.cellIndex(slot));
    }
    int n = 5;
    AtomicSnapshot<Integer> s = new AtomicSnapshot<>(n, 0);
    for (int slot = 0; slot < n; slot++) {
      s.update(slot, slot + 1);
    }
    assertEquals(List.of(1, 2, 3, 4, 5), s.scan());
    assertTrue(AtomicSnapshot.cellIndex(n - 1) < (n + 1) * AtomicSnapshot.STRIDE);
  }

  @Test
  void rejectsSlotCountsWhoseArrayLengthOverflows() {
    assertThrows(IllegalArgumentException.class, () -> new AtomicSnapshot<>(1 << 28, 0));
    assertThrows(IllegalArgumentException.class, () -> new AtomicSnapshot<>(Integer.MAX_VALUE, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AtomicSnapshot<>(Integer.MAX_VALUE / AtomicSnapshot.STRIDE, 0));
  }

  /**
   * The pitfall. Writer W scans (sees [0, 0]), then is frozen before its write. Slot 1 moves to 7,
   * so [0, 0] is now stale. A scan starts, and after its first collect W writes slot 0 with the
   * stale embedded snapshot [0, 0]. The scan sees slot 0 change <em>once</em>. Borrowing here would
   * return [0, 0], a state that never existed during the scan. The scan must instead carry on and
   * return the clean collect [5, 7].
   *
   * <p>Second half: after the scan's second collect, the scanner itself updates slot 0 again (to 6,
   * from inside the hook, with a guard against its own nested scan), so the third collect sees slot
   * 0 move a <em>second</em> time. The scan may now borrow, and must borrow the snapshot in the
   * LATEST record of slot 0 ([5, 7]), not the one in the first moved record ([0, 0], the stale
   * snapshot W wrote).
   */
  @Test
  void singleChangeIsNotEnoughToBorrowSnapshot() throws Exception {
    CountDownLatch frozen = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean armed = new AtomicBoolean();
    AtomicInteger hooks = new AtomicInteger();
    AtomicBoolean nested = new AtomicBoolean();
    AtomicSnapshot<?>[] self = new AtomicSnapshot<?>[1];
    Thread[] writer = new Thread[1];
    // assertTimeoutPreemptively runs the scan on its own thread, so the scanner records itself.
    Thread[] scanner = new Thread[1];
    AtomicSnapshot<Integer> s =
        new AtomicSnapshot<>(
            2,
            0,
            point -> {
              if (point.equals("snap.beforeWrite") && Thread.currentThread() == writer[0]) {
                frozen.countDown();
                awaitOrFail(release, "writer was never released");
              } else if (point.equals("snap.afterCollect")
                  && Thread.currentThread() == scanner[0]
                  && armed.get()
                  && !nested.get()) {
                int call = hooks.incrementAndGet();
                if (call == 1) {
                  // After the first collect: let W write its stale record, and wait for it.
                  release.countDown();
                  joinOrFail(writer[0]);
                } else if (call == 2) {
                  // After the second collect: slot 0 (seen to move once) moves again.
                  nested.set(true);
                  try {
                    @SuppressWarnings("unchecked")
                    AtomicSnapshot<Integer> me = (AtomicSnapshot<Integer>) self[0];
                    me.update(0, 6);
                  } finally {
                    nested.set(false);
                  }
                }
              }
            });
    self[0] = s;
    writer[0] = new Thread(() -> s.update(0, 5), "writer-0");
    writer[0].setDaemon(true);
    try {
      writer[0].start();
      awaitOrFail(frozen, "writer never reached snap.beforeWrite");
      s.update(1, 7);
      armed.set(true);
      Scan<Integer> scan =
          assertTimeoutPreemptively(
              LIMIT,
              () -> {
                scanner[0] = Thread.currentThread();
                return s.scanCounted();
              });
      assertEquals(
          List.of(5, 7),
          scan.values(),
          "borrowed a stale or first-moved snapshot (expected [5, 7])");
      assertEquals(3, scan.collects(), "two changed collects, borrow on the third");
    } finally {
      release.countDown();
    }
  }

  private static void awaitOrFail(CountDownLatch latch, String message) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new AssertionError(message);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(message, e);
    }
  }

  private static void joinOrFail(Thread t) {
    try {
      t.join(10_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
    if (t.isAlive()) {
      throw new AssertionError("thread " + t.getName() + " did not finish");
    }
  }

  @Test
  void hooksAreCalledAtTheDocumentedPoints() {
    List<String> points = new ArrayList<>();
    AtomicSnapshot<Integer> s = new AtomicSnapshot<>(2, 0, points::add);
    s.update(0, 1);
    assertEquals(
        List.of("snap.afterCollect", "snap.afterCollect", "snap.beforeWrite"),
        points,
        "update: a quiet scan (two collects), then the pause before the write");
    points.clear();
    s.scan();
    assertEquals(List.of("snap.afterCollect", "snap.afterCollect"), points);
  }

  @SuppressWarnings("unchecked")
  private static AtomicSnapshot<Integer>[] newBox() {
    return (AtomicSnapshot<Integer>[]) new AtomicSnapshot<?>[1];
  }
}
