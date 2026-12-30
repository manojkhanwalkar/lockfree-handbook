package handbook.ex03_registers;

import handbook.common.Hook;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Layer 2: a wait-free atomic register with {@code n} writers and {@code n} readers; every thread
 * has one slot and may both read and write. Built only from {@link MrswRegister}s: slot {@code j}
 * is the one writer of register {@code j}, and every slot reads all of them.
 *
 * <p>The idea: each write is labelled with (stamp, writer id). A writer first looks at all labels,
 * then writes a label one larger than the biggest it saw. Two writers that look at the same time
 * pick the same stamp, and the writer id breaks the tie, so all labels are different and ordered. A
 * read returns the value with the biggest label. Guide: {@code docs/ex03_registers.md}.
 */
public final class MrmwRegister {
  /**
   * The content of one writer's register: the label (stamp, writer) and the value.
   *
   * @param stamp the version number; larger is later
   * @param writer the slot that wrote it; breaks ties between equal stamps
   * @param value the stored value
   */
  record Label(long stamp, int writer, int value) {
    /**
     * True if this label is later than {@code other}: bigger stamp, or equal stamp and bigger id.
     *
     * @param other the label to compare with
     * @return true only if strictly later; false for two equal labels
     */
    boolean after(Label other) {
      return stamp != other.stamp ? stamp > other.stamp : writer > other.writer;
    }
  }

  private final int slots;
  private final List<MrswRegister<Label>> registers;
  private final Hook hook;

  /**
   * Creates a register holding {@code initial}.
   *
   * @param slots how many threads (and slots) use it
   * @param initial the value before the first write
   */
  public MrmwRegister(int slots, int initial) {
    this(slots, initial, Hook.NONE, true);
  }

  /**
   * Creates a register with a hook and optional ownership checks.
   *
   * @param slots how many threads (and slots) use it
   * @param initial the value before the first write
   * @param hook test pause points: {@code mrmw.write.afterCollect}, plus the inner {@code mrsw.*}
   *     points of every layer-1 register
   * @param checkOwners whether each slot must stay with one thread
   */
  public MrmwRegister(int slots, int initial, Hook hook, boolean checkOwners) {
    if (slots < 1) {
      throw new IllegalArgumentException("slots must be at least 1");
    }
    this.slots = slots;
    this.hook = Objects.requireNonNull(hook);
    List<MrswRegister<Label>> list = new ArrayList<>(slots);
    for (int j = 0; j < slots; j++) {
      // Stamp 0 and writer 0 for the initial value: every real write has stamp >= 1 and beats it.
      list.add(new MrswRegister<>(slots, new Label(0, 0, initial), hook, checkOwners));
    }
    this.registers = List.copyOf(list);
  }

  /** Reads every writer's register as reader {@code me} and returns the latest label. */
  private Label collect(int me) {
    Label best = registers.get(0).read(me);
    for (int j = 1; j < slots; j++) {
      Label seen = registers.get(j).read(me);
      if (seen.after(best)) {
        best = seen;
      }
    }
    return best;
  }

  /**
   * Writes a value as slot {@code me}. Wait-free: {@code n} layer-1 reads and one layer-1 write,
   * each wait-free with a fixed bound, so exactly {@code 2 n^2} cell steps ({@code n} layer-1 reads
   * of {@code 2n-1} steps each, plus {@code n} cell stores) and no loop depending on other threads.
   * Atomic register semantics: writes are ordered by label (stamp, then id) and each read goes
   * right after the write whose label it returned. It holds because a write that starts after
   * another write returned collects that write's label and takes a larger stamp.
   *
   * @param me this thread's slot {@code 0..n-1}
   * @param value the new value
   */
  public void write(int me, int value) {
    // Step 1: find the biggest label anyone has published. Other writers may publish a bigger one
    // right after we looked; then both of us pick the same or similar stamp, and the id order
    // makes the two labels differ, so they are ordered, which is all that matters.
    Label latest = collect(me);
    hook.at("mrmw.write.afterCollect");
    // Step 2: publish a label one stamp larger in our own register. Only slot `me` writes
    // registers.get(me), which is what makes that register single-writer.
    registers.get(me).write(new Label(latest.stamp() + 1, me, value));
  }

  /**
   * Reads the latest value as slot {@code me}. Wait-free: {@code n} layer-1 reads (see {@link
   * #write}). Atomic register semantics. It holds because layer-1 reads are atomic and the maximum
   * of the labels they return never decreases from one read to the next.
   *
   * @param me this thread's slot {@code 0..n-1}
   * @return the value with the largest label
   */
  public int read(int me) {
    return collect(me).value();
  }
}
