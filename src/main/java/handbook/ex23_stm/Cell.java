package handbook.ex23_stm;

/**
 * A mutable number, the value type the tests and the demo keep in a {@link TxObject}. It is mutable
 * on purpose: a transaction mutates its private copy, and the copy function makes one.
 */
final class Cell {
  /** The number; a transaction changes only its private copy. */
  long value;

  /**
   * Creates a cell.
   *
   * @param value the starting number
   */
  Cell(long value) {
    this.value = value;
  }

  /**
   * The copy function for {@link TxObject}.
   *
   * @param other the cell to copy
   * @return a new cell with the same value
   */
  static Cell copy(Cell other) {
    return new Cell(other.value);
  }
}
