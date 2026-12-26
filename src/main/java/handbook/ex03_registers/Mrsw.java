package handbook.ex03_registers;

/**
 * A register with one writer thread and several reader threads, each reader identified by a slot
 * {@code 0..readers-1}.
 *
 * <p>Semantics: atomic (linearizable); a read returns the latest completed write or a concurrent
 * one, and never a value older than one a previous read already returned. The implementations in
 * this package are wait-free (see {@link MrswRegister}); the interface itself promises only the
 * semantics, and each implementation states its own progress guarantee.
 *
 * @param <T> the value type
 */
public interface Mrsw<T> {
  /**
   * Stores a value; only one thread may ever call this. Linearization point: the write to the
   * register's cell; wait-free in the implementations here.
   *
   * @param value the new value
   */
  void write(T value);

  /**
   * Reads the latest value; each slot must be used by one thread only. Linearizes at the read of
   * the value it returns; wait-free in the implementations here.
   *
   * @param reader this reader's slot
   * @return the value
   */
  T read(int reader);
}
