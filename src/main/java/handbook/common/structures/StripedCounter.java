package handbook.common.structures;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * A wait-free striped counter: every registered thread owns one cell and adds to it with a single
 * fetch-and-add, so threads never contend with each other. Taught by example 8 ({@code
 * docs/ex08_counters.md}); reused by example 25.
 *
 * <p>The cells live in one {@link AtomicLongArray}, but only every {@link #STRIDE}th element is
 * used. Sixteen {@code long}s are 128 bytes, so two threads' cells never share a 64-byte cache
 * line; without that gap, two threads writing neighbouring cells would still fight over one line
 * ("false sharing").
 *
 * <pre>
 *   index:   0 . . . . . . . . . . . . . . . 16 . . . . . . . . . . . . . . 32 ...
 *   cell:   [slot 0 ..... 15 unused longs ..][slot 1 ..... 15 unused longs ..][slot 2 ...
 * </pre>
 *
 * <p>{@link #sum()} is <em>not</em> an atomic snapshot while adds are running: it reads the cells
 * one after another, so it can mix values from different moments (see {@link #sum()}).
 */
public final class StripedCounter {
  /** Distance between two used cells, in {@code long}s (128 bytes, two cache lines). */
  public static final int STRIDE = 16;

  /**
   * One element per stride. Cell {@code i} is written only by {@code getAndAdd} from the thread
   * that owns slot {@code i}, but the array is atomic so that {@link #sum()} may read it from any
   * thread with volatile semantics.
   */
  private final AtomicLongArray cells;

  private final int slots;

  /**
   * Pause points for stall tests ({@code add.beforeAdd}, {@code sum.afterCell}). Final and
   * non-volatile on purpose, so the hook adds no memory ordering that could hide a bug.
   */
  private final Hook hook;

  /**
   * Creates a counter at zero with no pause points.
   *
   * @param slots how many threads (slot ids {@code 0..slots-1}) may add
   */
  public StripedCounter(int slots) {
    this(slots, Hook.NONE);
  }

  /**
   * Creates a counter at zero that calls {@code hook} at {@code add.beforeAdd} and {@code
   * sum.afterCell}.
   *
   * @param slots how many threads (slot ids {@code 0..slots-1}) may add
   * @param hook the pause points, usually a stall-test gate
   * @throws IllegalArgumentException if {@code slots} is not positive
   */
  public StripedCounter(int slots, Hook hook) {
    if (slots <= 0) {
      throw new IllegalArgumentException("slots must be positive");
    }
    this.slots = slots;
    this.cells = new AtomicLongArray(slots * STRIDE);
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Returns the array index of a slot's cell; the indexes of neighbouring slots are {@link #STRIDE}
   * apart.
   *
   * @param slot a slot id
   * @return the index into the backing array
   */
  public static int cellIndex(int slot) {
    return slot * STRIDE;
  }

  /**
   * Adds {@code delta} to the caller's own cell.
   *
   * <p>Progress: wait-free where the hardware provides fetch-and-add. It is one {@code getAndAdd}
   * with no loop and no dependence on any other thread, so its step count is bounded by one.
   * Linearization point: that {@code getAndAdd}.
   *
   * @param slot the caller's slot id, from {@code Slots.register()}
   * @param delta the amount to add (may be negative)
   * @throws IndexOutOfBoundsException if {@code slot} is outside {@code 0..slots-1}
   */
  public void add(int slot, long delta) {
    Objects.checkIndex(slot, slots);
    // Test hook: a stall test may freeze us here; no other thread waits for us.
    hook.at("add.beforeAdd");
    // LINEARIZATION POINT: one atomic add on a cell nobody else writes to (when slots are unique).
    // It cannot fail and cannot be undone by others, so there is no retry.
    cells.getAndAdd(cellIndex(slot), delta);
  }

  /**
   * Adds the cells together.
   *
   * <p>Progress: wait-free, a loop of exactly {@code slots} volatile reads. Linearization point:
   * none in general, because this is <em>not</em> an atomic snapshot. If no add overlaps the call,
   * the result is exact. If adds overlap, the cells are read at different moments, so the result
   * may be a total that the counter never held; when every delta is positive the result still lies
   * between the totals at the start and at the end of the call. Example 4 builds a real snapshot.
   *
   * @return the sum of all cells
   */
  public long sum() {
    long total = 0;
    for (int slot = 0; slot < slots; slot++) {
      // Each read is atomic by itself, but the cells are read one after another. An add to a cell
      // we already passed, or to one we have not reached, changes only part of the picture.
      total += cells.get(cellIndex(slot));
      // Test hook: lets a test change the counter between two cell reads, deterministically.
      hook.at("sum.afterCell");
    }
    return total;
  }

  /**
   * Returns the number of slots.
   *
   * @return the slot count given at construction
   */
  public int slots() {
    return slots;
  }
}
