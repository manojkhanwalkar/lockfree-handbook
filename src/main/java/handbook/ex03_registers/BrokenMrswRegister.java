package handbook.ex03_registers;

import handbook.common.Hook;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A deliberately broken {@link MrswRegister}: the writer fills one cell per reader, and a reader
 * returns what is in its own cell, with no copy step. It is regular (a read returns the old value
 * or the new one) but not atomic: reader A can return the new value and then reader B, starting
 * after A returned, still returns the old one. For the demo and its tests only; never use it.
 *
 * @param <T> the value type
 */
public final class BrokenMrswRegister<T> implements Mrsw<T> {
  private final List<SrswCell<Stamped<T>>> cells;
  private final Hook hook;
  private final Owner writerOwner = new Owner("register writer", true);

  /** Writer-only, like in {@link MrswRegister}. */
  private long lastStamp;

  /**
   * Creates the broken register.
   *
   * @param readers how many reader slots exist
   * @param initial the value before the first write
   * @param hook receives {@code mrsw.write.afterCell} after each cell store, like the real one
   */
  public BrokenMrswRegister(int readers, T initial, Hook hook) {
    this.hook = Objects.requireNonNull(hook);
    List<SrswCell<Stamped<T>>> list = new ArrayList<>(readers);
    for (int i = 0; i < readers; i++) {
      list.add(new SrswCell<>(new Stamped<>(0, initial), true));
    }
    this.cells = List.copyOf(list);
  }

  /**
   * Stores a value in each reader's cell in turn. Wait-free ({@code n} stores) but the register is
   * not atomic, so there is no linearization point that makes all reads consistent.
   */
  @Override
  public void write(T value) {
    writerOwner.check();
    Stamped<T> stamped = new Stamped<>(++lastStamp, value);
    for (SrswCell<Stamped<T>> cell : cells) {
      cell.write(stamped);
      hook.at("mrsw.write.afterCell");
    }
  }

  /**
   * Returns the value in this reader's own cell. Wait-free (one read); only regular, because
   * nothing tells this reader what the others have already returned.
   */
  @Override
  public T read(int reader) {
    return cells.get(reader).read().value();
  }
}
