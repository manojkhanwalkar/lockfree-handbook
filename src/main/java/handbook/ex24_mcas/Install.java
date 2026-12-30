package handbook.ex24_mcas;

/**
 * The small, tentative marker the "conditional install" step puts in a cell: "descriptor {@code d}
 * wants this cell, if {@code d} is still undecided".
 *
 * <p>A fresh object is made for <em>every</em> placement attempt, and it is compared by identity.
 * The cell still logically holds {@link #expected} while an {@code Install} sits in it. Whoever
 * finds one (the creator, a reader, a rival) completes it: it becomes the descriptor if the status
 * is still undecided, and goes back to {@code expected} if not. See {@code docs/ex24_mcas.md}.
 */
final class Install {
  /** The operation that wants the cell. */
  final Descriptor descriptor;

  /** The cell this placement is for. */
  final Cell<?> cell;

  /** What the cell held, and goes back to if the operation is already decided. */
  final Object expected;

  /**
   * Creates one placement attempt.
   *
   * @param descriptor the operation that wants the cell
   * @param cell the cell to claim
   * @param expected the reference the cell must hold
   */
  Install(Descriptor descriptor, Cell<?> cell, Object expected) {
    this.descriptor = descriptor;
    this.cell = cell;
    this.expected = expected;
  }
}
