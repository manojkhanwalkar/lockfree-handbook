package handbook.ex03_registers;

/**
 * A register with one writer thread and several reader threads, each reader identified by a slot
 * {@code 0..readers-1}.
 *
 * @param <T> the value type
 */
public interface Mrsw<T> {
  /**
   * Stores a value; only one thread may ever call this.
   *
   * @param value the new value
   */
  void write(T value);

  /**
   * Reads the latest value; each slot must be used by one thread only.
   *
   * @param reader this reader's slot
   * @return the value
   */
  T read(int reader);
}
