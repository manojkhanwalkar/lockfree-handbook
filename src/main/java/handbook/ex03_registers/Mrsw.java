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
   * Stores a value; only one thread may ever call this. Wait-free in the implementations here.
   * Linearization: writes take effect in the order of their stamps; each implementation says at
   * which step.
   *
   * @param value the new value
   */
  void write(T value);

  /**
   * Reads the latest value; each slot must be used by one thread only. Wait-free in the
   * implementations here. Linearization: a read is ordered directly after the write whose value it
   * returns. That need not be the instant of the cell read that found the value: see {@link
   * MrswRegister}.
   *
   * @param reader this reader's slot
   * @return the value
   */
  T read(int reader);
}
