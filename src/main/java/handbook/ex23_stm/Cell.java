package handbook.ex23_stm;

/**
 * A mutable number, the value type the tests and the demo keep in a {@link TxObject}. It is mutable
 * on purpose: a transaction mutates its private copy, and the copy function makes one.
 */
final class Cell {
  long value;

  Cell(long value) {
    this.value = value;
  }

  /** The copy function for {@link TxObject}. */
  static Cell copy(Cell other) {
    return new Cell(other.value);
  }
}
