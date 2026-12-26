package handbook.ex03_registers;

import handbook.common.Hook;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Layer 1: a wait-free atomic register with one writer and {@code n} readers, built only from
 * {@link SrswCell}s.
 *
 * <p>The idea: the writer cannot tell all readers at once, so it tells them one by one, and the
 * readers pass the news on to each other. Without the passing-on, reader A could see the new value,
 * finish, and then reader B (who starts afterwards) still sees the old one, which no atomic
 * register may do. The table below is the passing-on machinery.
 *
 * <pre>
 *   table[row][col]  = a cell written by `row`, read by `col`
 *
 *              col 0     col 1     col 2        writer writes the diagonal  table[i][i]
 *   row 0    [ W(0)  ]  [ R0->1 ]  [ R0->2 ]    reader r reads column r  (cells table[*][r])
 *   row 1    [ R1->0 ]  [ W(1)  ]  [ R1->2 ]    then copies the winner into row r
 *   row 2    [ R2->0 ]  [ R2->1 ]  [ W(2)  ]    (cells table[r][*], except the diagonal)
 * </pre>
 *
 * <p>Each cell has one writer (the writer thread on the diagonal, reader {@code row} elsewhere) and
 * one reader (reader {@code col}), as {@link SrswCell} requires. Guide: {@code
 * docs/ex03_registers.md}.
 *
 * @param <T> the value type (immutable values are best)
 */
public final class MrswRegister<T> implements Mrsw<T> {
  private final int readers;

  /** Row-major {@code readers x readers} table; the list is immutable, the cells are not. */
  private final List<SrswCell<Stamped<T>>> table;

  private final Hook hook;
  private final Owner writerOwner;

  /**
   * The last stamp the writer used. Plain field: only the writer thread touches it (enforced by
   * {@link #writerOwner}), so it needs no atomicity.
   */
  private long lastStamp;

  /**
   * Creates a register that every reader sees as holding {@code initial}.
   *
   * @param readers how many reader slots exist
   * @param initial the value before the first write
   */
  public MrswRegister(int readers, T initial) {
    this(readers, initial, Hook.NONE, true);
  }

  /**
   * Creates a register with a hook and optional ownership checks.
   *
   * @param readers how many reader slots exist
   * @param initial the value before the first write
   * @param hook test pause points {@code mrsw.write.afterCell} and {@code mrsw.read.afterCollect}
   * @param checkOwners whether each cell rejects a second writer or reader thread
   */
  public MrswRegister(int readers, T initial, Hook hook, boolean checkOwners) {
    if (readers < 1) {
      throw new IllegalArgumentException("readers must be at least 1");
    }
    this.readers = readers;
    this.hook = Objects.requireNonNull(hook);
    this.writerOwner = new Owner("register writer", checkOwners);
    List<SrswCell<Stamped<T>>> cells = new ArrayList<>(readers * readers);
    for (int i = 0; i < readers * readers; i++) {
      // Stamp 0 everywhere: all cells start equal, so no reader can collect something newer.
      cells.add(new SrswCell<>(new Stamped<>(0, initial), checkOwners));
    }
    this.table = List.copyOf(cells);
  }

  private SrswCell<Stamped<T>> cell(int row, int col) {
    return table.get(row * readers + col);
  }

  /**
   * Stores a value. Wait-free: exactly {@code n} cell writes, no loop that depends on other
   * threads, so it finishes in a bounded number of the writer's own steps however the readers are
   * scheduled. Atomic register semantics: there is no single line that is the linearization point.
   * The witness order puts writes in stamp order and each read right after the write whose stamp it
   * returned (see the guide). It holds because a read that starts after this call returns finds the
   * stamp in its own diagonal cell, which was written before the return.
   *
   * @param value the new value
   */
  @Override
  public void write(T value) {
    // Only one thread may write: the stamp counter below is a plain field.
    writerOwner.check();
    // A new, larger stamp lets readers tell this write from all earlier ones.
    Stamped<T> stamped = new Stamped<>(++lastStamp, value);
    for (int i = 0; i < readers; i++) {
      // Reader i can see the new value from this volatile store on. Readers further down the
      // diagonal still see the old one; the readers' copy step covers that gap.
      cell(i, i).write(stamped);
      hook.at("mrsw.write.afterCell");
    }
  }

  /**
   * Reads the latest value. Wait-free: {@code n} cell reads, the maximum, then {@code n - 1} cell
   * writes; all loops have a fixed bound. Atomic register semantics (see {@link #write}). It holds
   * because of the copy step: before returning stamp s, this reader stores s in its row, so every
   * reader that starts later finds a stamp of at least s in its column and cannot go back in time.
   *
   * @param reader this reader's slot {@code 0..n-1}; one thread per slot
   * @return the value with the highest stamp this reader found
   */
  @Override
  public T read(int reader) {
    if (reader < 0 || reader >= readers) {
      throw new IndexOutOfBoundsException("reader " + reader + " of " + readers);
    }
    // Step 1: collect column `reader`: the writer's diagonal cell and every other reader's copy.
    // Each cell is one volatile read; another thread may change a cell right after we read it,
    // which is fine because stamps only grow and we keep the highest one we saw.
    Stamped<T> best = cell(0, reader).read();
    for (int row = 1; row < readers; row++) {
      Stamped<T> seen = cell(row, reader).read();
      // Strictly greater: equal stamps carry the same value, so keeping either is the same.
      if (seen.stamp() > best.stamp()) {
        best = seen;
      }
    }
    hook.at("mrsw.read.afterCollect");

    // Step 2: copy the winner into our row, for every other reader's benefit. This is the step the
    // broken version leaves out. The diagonal cell is the writer's, so we skip it.
    // Our row cells only ever receive stamps that are at least as large as before (see the guide),
    // so overwriting is safe.
    for (int col = 0; col < readers; col++) {
      if (col != reader) {
        cell(reader, col).write(best);
      }
    }
    return best.value();
  }
}
