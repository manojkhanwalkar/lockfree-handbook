package handbook.ex24_mcas;

import java.util.concurrent.atomic.AtomicReference;

/**
 * One multi-word operation: its entries sorted by cell id, and a status that moves exactly once
 * from {@code UNDECIDED} to {@code SUCCEEDED} or {@code FAILED}.
 *
 * <p>While the status is undecided, every cell the descriptor sits in logically still holds its
 * expected value. Once the status is {@code SUCCEEDED} every cell logically holds its new value,
 * whether or not the descriptor has been swapped out yet; that single status change is what makes
 * the whole operation atomic. See {@code docs/ex24_mcas.md}.
 */
final class Descriptor {
  /** The three states of an operation. */
  enum Status {
    /** Not decided yet; any thread may still help finish it. */
    UNDECIDED,
    /** Every cell logically holds its new value. */
    SUCCEEDED,
    /** The operation changes nothing. */
    FAILED
  }

  /** The entries in installation order (by cell id). Written once; never changed. */
  final Update<?>[] entries;

  /**
   * The outcome. Any thread may CAS it, but only from {@code UNDECIDED}, so it changes at most once
   * and every thread agrees on the result.
   */
  final AtomicReference<Status> status = new AtomicReference<>(Status.UNDECIDED);

  /**
   * Creates an undecided operation.
   *
   * @param entries the changes, already in installation order; the array is not copied
   */
  Descriptor(Update<?>[] entries) {
    this.entries = entries;
  }
}
