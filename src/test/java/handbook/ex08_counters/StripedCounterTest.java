package handbook.ex08_counters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Hook;
import handbook.common.structures.StripedCounter;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class StripedCounterTest {
  @Test
  void validatesConstructorArguments() {
    assertThrows(IllegalArgumentException.class, () -> new StripedCounter(0));
    assertThrows(NullPointerException.class, () -> new StripedCounter(1, null));
    assertEquals(3, new StripedCounter(3).slots());
  }

  @Test
  void addsAccumulatePerSlotAndSumAddsThemUp() {
    StripedCounter c = new StripedCounter(3);
    c.add(0, 5);
    c.add(1, 7);
    c.add(2, -2);
    c.add(1, 1);
    assertEquals(11, c.sum());
  }

  @Test
  void rejectsSlotsOutsideTheRange() {
    StripedCounter c = new StripedCounter(2);
    assertThrows(IndexOutOfBoundsException.class, () -> c.add(2, 1));
    assertThrows(IndexOutOfBoundsException.class, () -> c.add(-1, 1));
  }

  /** Neighbouring slots must be at least 16 longs (128 bytes) apart, or they share a cache line. */
  @Test
  void cellsAreSpacedSixteenLongsApart() {
    assertEquals(16, StripedCounter.STRIDE);
    for (int slot = 0; slot < 8; slot++) {
      assertEquals((slot + 1) * 16, StripedCounter.cellIndex(slot));
      assertEquals(16, StripedCounter.cellIndex(slot + 1) - StripedCounter.cellIndex(slot));
    }
  }

  /** Slot 0 must not sit at the array's start, where the headers every add reads would share it. */
  @Test
  void firstCellHasLeadingPaddingAndAllCellsStayInBounds() {
    assertTrue(StripedCounter.cellIndex(0) >= StripedCounter.STRIDE);
    int slots = 5;
    // Array length is (slots + 1) * STRIDE; the last cell must be a valid index, with its own
    // stride of room after it. Writing to every slot proves none is out of bounds.
    StripedCounter c = new StripedCounter(slots);
    for (int slot = 0; slot < slots; slot++) {
      c.add(slot, 1);
    }
    assertEquals(slots, c.sum());
    assertTrue(StripedCounter.cellIndex(slots - 1) < (slots + 1) * StripedCounter.STRIDE);
  }

  @Test
  void rejectsSlotCountsWhoseArrayLengthOverflows() {
    assertThrows(IllegalArgumentException.class, () -> new StripedCounter(1 << 28));
    assertThrows(IllegalArgumentException.class, () -> new StripedCounter(Integer.MAX_VALUE));
    assertThrows(
        IllegalArgumentException.class,
        () -> new StripedCounter(Integer.MAX_VALUE / StripedCounter.STRIDE));
  }

  /**
   * The pitfall: a unit moves from cell 1 to cell 0 between sum()'s two reads, so sum() reports 0
   * though the total was 1 before and after (briefly 2 between the adds) and never 0. A quiet sum
   * before and after is exact.
   */
  @Test
  void sumIsNotAnAtomicSnapshotWhileAddsRun() {
    AtomicBoolean armed = new AtomicBoolean();
    StripedCounter[] self = new StripedCounter[1];
    Hook hook =
        point -> {
          if (point.equals("sum.afterCell") && armed.compareAndSet(true, false)) {
            self[0].add(0, 1);
            self[0].add(1, -1);
          }
        };
    self[0] = new StripedCounter(2, hook);
    self[0].add(1, 1);
    assertEquals(1, self[0].sum(), "quiet sum is exact");
    armed.set(true);
    assertEquals(0, self[0].sum(), "torn read: cell 0 read before the move, cell 1 after");
    assertEquals(1, self[0].sum(), "quiet again, exact again");
  }
}
