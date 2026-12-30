package handbook.ex24_mcas;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A memory cell that {@link MultiCas} can change together with other cells.
 *
 * <p>Besides the caller's value, the slot may briefly hold an internal object while an operation is
 * in flight (an {@code Install} or a {@code Descriptor}); {@link MultiCas#read} never shows those.
 * Never read a cell any other way: this class has no public getter on purpose.
 *
 * <p>Every cell gets a unique, increasing {@link #id()}. {@code MultiCas} sorts the cells of one
 * call by it, so two operations always meet cells in the same order. See {@code docs/ex24_mcas.md}.
 *
 * @param <T> the type of the value held
 */
public final class Cell<T> {
  /** Source of ids; one atomic increment per cell, so ids are unique across all threads. */
  private static final AtomicLong NEXT_ID = new AtomicLong();

  /** Unique, never reused. Written once in the constructor, so any thread may read it. */
  private final long id = NEXT_ID.getAndIncrement();

  /**
   * The slot: a plain value, or an internal {@code Install} or {@code Descriptor}. Every thread may
   * read and CAS it; it is atomic because that is the only place an operation becomes visible.
   */
  final AtomicReference<Object> slot;

  /**
   * Creates a cell.
   *
   * @param initial the first value; {@code null} is allowed
   */
  public Cell(T initial) {
    this.slot = new AtomicReference<>(initial);
  }

  /**
   * Returns this cell's unique id, the sort key for {@link MultiCas#compareAndSet}.
   *
   * @return the id
   */
  public long id() {
    return id;
  }

  /**
   * True if the slot holds a caller's value, not a descriptor left behind; used by tests.
   *
   * @return false while a {@code Descriptor} or an {@code Install} sits in the slot
   */
  boolean holdsPlainValue() {
    Object seen = slot.get();
    return !(seen instanceof Descriptor) && !(seen instanceof Install);
  }

  @Override
  public String toString() {
    return "Cell#" + id;
  }
}
