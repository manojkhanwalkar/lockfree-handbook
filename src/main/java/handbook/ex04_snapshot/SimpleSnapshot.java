package handbook.ex04_snapshot;

import handbook.common.Hook;
import handbook.common.structures.AtomicSnapshot.Scan;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The simple snapshot: {@code update} is one write, {@code scan} collects all slots until two
 * consecutive collects are identical. Obstruction-free: a scan finishes if it eventually runs
 * alone, but writers that change a slot between every two collects keep it retrying forever.
 * Compare with {@code AtomicSnapshot}, which adds a helping step to make the scan wait-free.
 *
 * <pre>
 *   collect #1: stamps [4, 9]    collect #2: stamps [4, 9]   -> identical, return the values
 *   collect #1: stamps [4, 9]    collect #2: stamps [5, 9]   -> changed, collect again
 * </pre>
 *
 * <p>Each slot has one writer. Guide: {@code docs/ex04_snapshot.md}. AMP chapter 4.
 *
 * @param <T> the value type; values are never {@code null}
 */
public final class SimpleSnapshot<T> {

  /** An immutable slot content: one volatile write publishes the stamp and the value together. */
  private record Cell<T>(long stamp, T value) {}

  /**
   * One cell per slot. Written only by that slot's writer, read by every scanner; the array's
   * volatile accessors make each write visible. Not padded: this class is the teaching baseline.
   */
  private final AtomicReferenceArray<Cell<T>> slots;

  /** Pause point {@code snap.afterCollect}. Final and non-volatile, like every hook. */
  private final Hook hook;

  /**
   * Creates a snapshot of {@code n} slots, all holding {@code initial}.
   *
   * @param n the number of slots, at least 1
   * @param initial the initial value of every slot, not null
   * @param hook calls {@code snap.afterCollect} after each collect
   */
  public SimpleSnapshot(int n, T initial, Hook hook) {
    if (n < 1) {
      throw new IllegalArgumentException("n must be at least 1: " + n);
    }
    Objects.requireNonNull(initial, "initial");
    this.hook = Objects.requireNonNull(hook, "hook");
    this.slots = new AtomicReferenceArray<>(n);
    for (int i = 0; i < n; i++) {
      slots.set(i, new Cell<>(0, initial));
    }
  }

  /**
   * Creates a snapshot of {@code n} slots holding {@code initial}, with no pause points.
   *
   * @param n the number of slots, at least 1
   * @param initial the initial value of every slot, not null
   */
  public SimpleSnapshot(int n, T initial) {
    this(n, initial, Hook.NONE);
  }

  /**
   * Sets slot {@code me}. Only one thread may use a given {@code me} at a time.
   *
   * <p>Progress: wait-free: one read and one volatile write, no loop, and nothing depends on other
   * threads. Linearization point: the volatile write.
   *
   * @param me the slot, {@code 0 <= me < size}
   * @param value the new value, not null
   */
  public void update(int me, T value) {
    Objects.requireNonNull(value, "value");
    // Single writer: nobody else changes slot me, so reading its stamp then writing needs no CAS.
    Cell<T> old = slots.get(me);
    // LINEARIZATION POINT: the volatile write below.
    slots.set(me, new Cell<>(old.stamp() + 1, value));
  }

  /**
   * Returns every slot's value as of one instant.
   *
   * <p>Progress: obstruction-free, and not wait-free: a scan is only certain to finish once the
   * writers leave it a quiet moment. If they change some slot between every two collects, it never
   * returns. (Each failed round means that some update took effect, so the system as a whole keeps
   * moving; it is the scan that has no promise.) Linearization point: any instant between the two
   * identical collects.
   *
   * @return the snapshot and how many collects it took
   */
  public Scan<T> scanCounted() {
    int n = slots.length();
    Cell<T>[] previous = collect(n);
    int collects = 1;
    hook.at("snap.afterCollect");
    while (true) {
      Cell<T>[] current = collect(n);
      collects++;
      hook.at("snap.afterCollect");
      boolean clean = true;
      for (int i = 0; i < n && clean; i++) {
        // Stamps only grow, so equal stamps mean slot i was not written between the two reads.
        clean = previous[i].stamp() == current[i].stamp();
      }
      if (clean) {
        // No slot changed between the collects. LINEARIZATION POINT: any instant between them.
        return new Scan<>(valuesOf(current), collects);
      }
      // A slot changed: this is the only retry, and the reason the scan is merely obstruction-free.
      // It ends only when a whole collect passes with no write.
      previous = current;
      Thread.onSpinWait();
    }
  }

  /**
   * Returns the snapshot only; progress and linearization point as for {@link #scanCounted()}.
   *
   * @return one value per slot, in slot order
   */
  public List<T> scan() {
    return scanCounted().values();
  }

  /** Reads every slot once, in order. Each read is volatile. */
  @SuppressWarnings("unchecked")
  private Cell<T>[] collect(int n) {
    Cell<T>[] cells = (Cell<T>[]) new Cell<?>[n];
    for (int i = 0; i < n; i++) {
      cells[i] = slots.get(i);
    }
    return cells;
  }

  @SuppressWarnings("unchecked")
  private List<T> valuesOf(Cell<T>[] cells) {
    Object[] values = new Object[cells.length];
    for (int i = 0; i < cells.length; i++) {
      values[i] = cells[i].value();
    }
    return (List<T>) List.of(values);
  }
}
