package handbook.common.structures;

import handbook.common.Hook;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * A wait-free atomic snapshot of {@code n} single-writer slots: {@code update} changes your own
 * slot, {@code scan} returns all slots as they were at one instant. Wait-free.
 *
 * <p>Taught by example 4 ({@code docs/ex04_snapshot.md}); reused by example 25.
 *
 * <p>The idea: every slot holds an immutable {@link Entry} of a stamp (a per-slot write counter),
 * the value, and the snapshot its writer took just before writing. A scan collects all slots again
 * and again. Two consecutive collects with identical stamps prove nothing changed between them, so
 * that collect is a valid snapshot. If instead one writer is seen to change <em>twice</em> during
 * the scan, that writer's second update started and finished inside the scan, so the snapshot
 * embedded in its latest record was taken entirely inside the scan too: borrow it.
 *
 * <pre>
 *   slot 0: Entry(stamp 4, value A, snap [..])   writer 0 only
 *   slot 1: Entry(stamp 9, value B, snap [..])   writer 1 only
 *   scan : collect [4, 9] collect [4, 9]  -> identical, return [A, B]
 *   scan : collect [4, 9] collect [5, 9] collect [6, 9] -> slot 0 moved twice:
 *          return the snap embedded in Entry(stamp 6, ...)
 * </pre>
 *
 * <p>Each slot has one writer, so a slot is written by plain read-then-volatile-write with no CAS.
 * Slots are spread {@value #STRIDE} array cells apart so that two writers never share a cache line
 * (false sharing); this is a performance choice only and no test can prove it.
 *
 * @param <T> the value type; values are never {@code null}
 */
public final class AtomicSnapshot<T> {

  /**
   * Distance between two slots in the backing array: 16 cells of 4 bytes (compressed references)
   * are 64 bytes, a typical cache line. The array base is not line-aligned, so this keeps two slots
   * at least a line apart without promising exact alignment.
   */
  public static final int STRIDE = 16;

  /** Largest slot count whose padded array length {@code (n + 1) * STRIDE} fits an int. */
  private static final int MAX_SLOTS = Integer.MAX_VALUE / STRIDE - 1;

  /**
   * An immutable slot content. Immutable so that one volatile reference write publishes all three
   * fields together; a reader can never see a new stamp with an old value.
   *
   * @param stamp how many updates this slot has had; strictly increases with each update
   * @param value the slot's value
   * @param snap the snapshot its writer scanned just before this update (immutable)
   */
  private record Entry<T>(long stamp, T value, List<T> snap) {}

  /**
   * The outcome of a scan.
   *
   * @param values the snapshot, one value per slot (immutable)
   * @param collects how many collects the scan made, for the step-bound checks
   * @param <T> the value type
   */
  public record Scan<T>(List<T> values, int collects) {}

  /**
   * Slot {@code i} lives at index {@code (i + 1) * STRIDE}; the first {@code STRIDE} cells stay
   * unused so that slot 0 does not share a cache line with the array header. Written only by the
   * writer of slot {@code i} (volatile write through the array); read by every scanner (volatile
   * read).
   */
  private final AtomicReferenceArray<Entry<T>> slots;

  /** The number of slots. */
  private final int slotCount;

  /** Pause points {@code snap.afterCollect} and {@code snap.beforeWrite}. Final, non-volatile. */
  private final Hook hook;

  /**
   * Creates a snapshot of {@code n} slots, all holding {@code initial}, with no pause points.
   *
   * @param n the number of slots, at least 1 and small enough that the padded array fits an int
   * @param initial the initial value of every slot
   */
  public AtomicSnapshot(int n, T initial) {
    this(n, initial, Hook.NONE);
  }

  /**
   * Creates a snapshot that calls {@code hook} at {@code snap.afterCollect} (after each collect of
   * a scan, before the comparison) and {@code snap.beforeWrite} (in {@code update}, after the
   * embedded scan and before the write).
   *
   * @param n the number of slots, at least 1
   * @param initial the initial value of every slot
   * @param hook the pause points, usually a stall-test gate or an adversary
   */
  public AtomicSnapshot(int n, T initial, Hook hook) {
    if (n < 1) {
      throw new IllegalArgumentException("n must be at least 1: " + n);
    }
    if (n > MAX_SLOTS) {
      throw new IllegalArgumentException("n must be at most " + MAX_SLOTS + ": " + n);
    }
    Objects.requireNonNull(initial, "initial");
    this.slotCount = n;
    this.hook = Objects.requireNonNull(hook, "hook");
    this.slots = new AtomicReferenceArray<>((n + 1) * STRIDE);
    List<T> all = Collections.nCopies(n, initial);
    for (int i = 0; i < n; i++) {
      slots.set(cellIndex(i), new Entry<>(0, initial, all));
    }
  }

  /**
   * Returns the array index of a slot's cell; neighbouring slots are {@link #STRIDE} apart and the
   * first slot is {@code STRIDE} cells in. Exposed so a test can check the padding.
   *
   * @param slot the slot number, at least 0
   * @return the index into the backing array
   */
  public static int cellIndex(int slot) {
    return (slot + 1) * STRIDE;
  }

  /**
   * Returns the number of slots.
   *
   * <p>Progress: wait-free (a constant). Linearization point: none; the value never changes.
   *
   * @return the number of slots given at construction
   */
  public int size() {
    return slotCount;
  }

  /**
   * Sets slot {@code me} to {@code value}. Only one thread may use a given {@code me} at a time
   * (the slot's single writer); different slots may be updated concurrently.
   *
   * <p>Progress: wait-free. It does one scan, which is bounded (see {@link #scan()}; the caller's
   * own slot cannot change during its scan, so at most {@code n - 1} others can interfere and the
   * scan makes at most {@code n + 1} collects), then one read and one volatile write. Linearization
   * point: the volatile write of the new record. The embedded scan is not the linearization point;
   * it only supplies the snapshot that helps concurrent scanners (see {@link #scan()}).
   *
   * @param me the slot to write, {@code 0 <= me < size()}
   * @param value the new value, not null
   */
  public void update(int me, T value) {
    Objects.checkIndex(me, slotCount);
    Objects.requireNonNull(value, "value");
    // Step 1: scan first. HELPING: a scanner that sees this slot move twice borrows this snapshot,
    // which is only safe because it was taken after the slot's previous update finished, so it
    // lies inside any scan that saw both of this slot's changes.
    List<T> snap = scanCounted().values();
    // Test pause point: a thread frozen here has finished helping and not yet written. Everyone
    // else must still finish.
    hook.at("snap.beforeWrite");
    // Step 2: single writer, so reading our own slot cannot race with another write. No CAS needed:
    // nobody else can change the slot between this read and the write.
    Entry<T> old = slots.get(cellIndex(me));
    // LINEARIZATION POINT: the volatile write below makes the new value (and stamp) visible.
    slots.set(cellIndex(me), new Entry<>(old.stamp() + 1, value, snap));
  }

  /**
   * Returns every slot's value as of one instant.
   *
   * <p>Progress: wait-free. Each pair of consecutive collects either shows identical stamps, which
   * ends the scan, or shows at least one slot that changed. A slot seen changing a second time ends
   * the scan too, so at most {@code n} rounds can fail (each failure marks a new slot as "moved
   * once"), and the {@code (n + 1)}th round must end it: at most {@code n + 2} collects, the first
   * plus {@code n + 1} re-collects. (When called from {@link #update} the caller's own slot cannot
   * move, so the bound there is {@code n + 1} collects.) Linearization point: for a clean double
   * collect, any instant between the last read of the earlier collect and the first read of the
   * later one, when every slot held the returned value. For a borrowed snapshot, the linearization
   * point of the scan that produced it, which lies inside this scan's interval.
   *
   * @return an immutable list of the slot values, index = slot
   */
  public List<T> scan() {
    return scanCounted().values();
  }

  /**
   * Like {@link #scan()} but also reports how many collects were made.
   *
   * <p>Progress, linearization point and why: as for {@link #scan()}; counting is a local variable,
   * no shared state is touched.
   *
   * @return the snapshot and the number of collects it took
   */
  public Scan<T> scanCounted() {
    // moved[i] is true once slot i has been seen to change during this scan. Local, so private to
    // this scan: no other thread can disturb it.
    boolean[] moved = new boolean[slotCount];
    // Two arrays are reused turn about so a scan allocates no garbage per collect.
    Entry<T>[] previous = newArray();
    Entry<T>[] current = newArray();
    collect(previous);
    int collects = 1;
    hook.at("snap.afterCollect");
    while (true) {
      collect(current);
      collects++;
      hook.at("snap.afterCollect");
      boolean clean = true;
      for (int i = 0; i < slotCount; i++) {
        // Equal stamps mean slot i was not written between its two reads (stamps only grow, so no
        // ABA: a changed slot can never show the old stamp again).
        if (previous[i].stamp() != current[i].stamp()) {
          clean = false;
          if (moved[i]) {
            // HELPING: slot i changed a second time during this scan. Its writer started that
            // second update after our scan began (it had to finish the first one, which we
            // observed after our first collect), so the snapshot embedded in its latest record was
            // taken inside our scan. Pitfall avoided: seeing a slot change ONCE is not enough,
            // because its embedded scan may have started before ours.
            return new Scan<>(current[i].snap(), collects);
          }
          moved[i] = true;
        }
      }
      if (clean) {
        // Every slot had the same stamp in both collects: nothing was written between the two
        // reads of each slot. LINEARIZATION POINT: any instant between the two collects.
        return new Scan<>(valuesOf(current), collects);
      }
      // Something moved but nobody moved twice yet. Make the newer collect the baseline and try
      // again. The loop is bounded: each failed round marks one more slot as moved, and a slot
      // marked twice ends the scan, so at most n failed rounds happen.
      Entry<T>[] swap = previous;
      previous = current;
      current = swap;
      Thread.onSpinWait();
    }
  }

  /** Reads every slot once, in index order, into {@code into}. Each read is volatile. */
  private void collect(Entry<T>[] into) {
    for (int i = 0; i < slotCount; i++) {
      into[i] = slots.get(cellIndex(i));
    }
  }

  /** Copies the values of a clean collect into an immutable list. */
  @SuppressWarnings("unchecked")
  private List<T> valuesOf(Entry<T>[] collect) {
    Object[] values = new Object[slotCount];
    for (int i = 0; i < slotCount; i++) {
      values[i] = collect[i].value();
    }
    return (List<T>) List.of(values);
  }

  /** Creates an array of records; generic array creation needs the unchecked cast. */
  @SuppressWarnings("unchecked")
  private Entry<T>[] newArray() {
    return (Entry<T>[]) new Entry<?>[slotCount];
  }
}
