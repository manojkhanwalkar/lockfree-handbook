package handbook.ex03_registers;

/**
 * Layer 0: a register with exactly one reader thread and one writer thread, backed by one {@code
 * volatile} field. Ownership is checked: a second writer or a second reader is an error.
 *
 * <p>This is the only place the example leans on the JVM for atomicity. The idea of the whole
 * example is that the layers above need nothing stronger than this cell. (In real code the volatile
 * field would already be a multi-reader multi-writer atomic register, so you would stop here; see
 * {@code docs/ex03_registers.md}.)
 *
 * @param <V> the value type; values should be immutable so a reader never sees a half-built one
 */
final class SrswCell<V> {
  /**
   * Written only by the one writer thread, read only by the one reader thread. Volatile so the
   * write is visible to the reader at once and a published immutable value is seen fully built.
   */
  private volatile V value;

  private final Owner writer;
  private final Owner reader;

  /**
   * Creates the cell.
   *
   * @param initial the value a read returns before the first write
   * @param checkOwners true to reject a second writer or reader thread
   */
  SrswCell(V initial, boolean checkOwners) {
    this.value = initial;
    this.writer = new Owner("cell writer", checkOwners);
    this.reader = new Owner("cell reader", checkOwners);
  }

  /**
   * Returns the current value. Wait-free: one volatile read. Atomic: the read of the volatile field
   * is the linearization point. It holds because a volatile read returns the latest volatile write
   * in the synchronization order, so no read can return an older value than an earlier read did.
   *
   * @return the latest value written, or the initial one
   * @throws IllegalStateException if ownership is checked and another thread is the reader
   */
  V read() {
    reader.check();
    // LINEARIZATION POINT: the volatile read.
    return value;
  }

  /**
   * Stores a value. Wait-free: one volatile write. Atomic: the write is its own linearization
   * point, and with a single writer there is no competing write to order against.
   *
   * @param newValue the value to store
   * @throws IllegalStateException if ownership is checked and another thread is the writer
   */
  void write(V newValue) {
    writer.check();
    // LINEARIZATION POINT: the volatile write.
    value = newValue;
  }
}
