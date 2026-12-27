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
  final Descriptor descriptor;
  final Cell<?> cell;
  final Object expected;

  Install(Descriptor descriptor, Cell<?> cell, Object expected) {
    this.descriptor = descriptor;
    this.cell = cell;
    this.expected = expected;
  }
}
