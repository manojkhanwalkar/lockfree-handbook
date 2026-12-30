package handbook.ex24_mcas;

import handbook.common.Hook;

/**
 * BROKEN ON PURPOSE: puts the descriptor straight into the cell, without the {@code Install} step
 * that checks the status. A helper that read "the cell holds the expected value" long ago can place
 * the descriptor of an operation that has finished. If the cell has meanwhile come back to that
 * expected reference, the stale placement wins and the descriptor later writes the finished
 * operation's new value over newer data.
 */
final class UnconditionalMultiCas extends MultiCas {
  /**
   * Creates the broken variant.
   *
   * @param hook the pause points
   */
  UnconditionalMultiCas(Hook hook) {
    super(hook);
  }

  @Override
  boolean place(Install a) {
    // BROKEN: no status check between the cell and the descriptor.
    return a.cell.slot.compareAndSet(a.expected, a.descriptor);
  }
}
