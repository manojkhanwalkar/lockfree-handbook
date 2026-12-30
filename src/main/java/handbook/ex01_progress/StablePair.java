package handbook.ex01_progress;

import handbook.common.Hook;
import java.util.Objects;

/**
 * Two volatile fields that a reader can see as one consistent pair, without a lock: the reader
 * collects both fields twice and returns only if nothing changed between the two collects. This is
 * obstruction-free, the weakest non-blocking guarantee: a read finishes if it eventually runs
 * alone, but a writer that changes the pair between every two collects can keep it retrying
 * forever.
 *
 * <pre>
 *   first  --> Cell(version 7, value 40)    collect #1 sees versions (7, 3)
 *   second --> Cell(version 3, value 41)    collect #2 sees (7, 3): same, return (40, 41)
 *                                           collect #2 sees (8, 3): changed, retry
 * </pre>
 *
 * <p>Each field has exactly one writer thread (one for {@code first}, one for {@code second}; they
 * may be the same thread). Every write installs a new immutable cell with a higher version, so a
 * version seen twice means the field did not change in between: no ABA is possible.
 *
 * <p>Guide: {@code docs/ex01_progress.md}. AMP chapter 3.
 */
public final class StablePair {

  /**
   * A consistent view of both fields.
   *
   * @param first the value of the first field
   * @param second the value of the second field
   */
  public record Pair(long first, long second) {}

  /** An immutable cell: the value and the version of the write that stored it. */
  private record Cell(long version, long value) {}

  /** Written only by the writer of the first field; read by readers. Volatile for visibility. */
  private volatile Cell first = new Cell(0, 0);

  /** Written only by the writer of the second field; read by readers. Volatile for visibility. */
  private volatile Cell second = new Cell(0, 0);

  /** Pause points {@code pair.midCollect} and {@code pair.betweenCollects}. Final, non-volatile. */
  private final Hook hook;

  /** Creates a pair (0, 0) with no pause points. */
  public StablePair() {
    this(Hook.NONE);
  }

  /**
   * Creates a pair (0, 0) that calls {@code hook} at {@code pair.midCollect} (between reading the
   * two fields of one collect) and {@code pair.betweenCollects} (between two collects).
   *
   * @param hook the pause points, usually a stall-test gate or an adversary
   */
  public StablePair(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Sets the first field. Only one thread may call this method.
   *
   * <p>Progress: wait-free, one read and one volatile write. Linearization point: the volatile
   * write.
   *
   * @param value the new value
   */
  public void setFirst(long value) {
    // Single writer: nobody else changes the field, so reading the old version is safe.
    // LINEARIZATION POINT: the write below makes the new value visible to readers.
    first = new Cell(first.version() + 1, value);
  }

  /**
   * Sets the second field. Only one thread may call this method.
   *
   * <p>Progress: wait-free: one read and one volatile write, no loop. Linearization point: the
   * volatile write.
   *
   * @param value the new value
   */
  public void setSecond(long value) {
    // LINEARIZATION POINT: the write below makes the new value visible to readers.
    second = new Cell(second.version() + 1, value);
  }

  /**
   * Sets both fields, first then second. Readers may see the state in between: the first field
   * already new, the second still old. A consistent {@link #read} returns one of the states that
   * really existed.
   *
   * <p>Progress: wait-free: two calls that are each one read and one volatile write, no loop.
   * Linearization point: each field's own write; the pair is not atomic.
   *
   * @param value the value for both fields
   */
  public void write(long value) {
    setFirst(value);
    setSecond(value);
  }

  /**
   * Reads both fields as a pair that existed at one moment.
   *
   * <p>Progress: obstruction-free. If no write happens between the two collects the read returns;
   * if writes keep landing between collects, it retries without bound. Linearization point: any
   * instant after the earlier collect read the second field and before the later collect read the
   * first field (the hook {@code pair.betweenCollects} sits there); both fields held exactly the
   * returned values at that instant.
   *
   * @return a consistent pair
   */
  public Pair read() {
    // Collect once up front; each loop turn collects again and compares with the previous one.
    Cell a1 = first;
    hook.at("pair.midCollect");
    Cell b1 = second;
    while (true) {
      // Test pause point: a writer scheduled here changes the pair between our two collects.
      hook.at("pair.betweenCollects");
      Cell a2 = first;
      hook.at("pair.midCollect");
      Cell b2 = second;
      // Equal versions mean neither field was written between the two reads of it. The first
      // field held a1 from its first read to a2's read, the second held b1 from b1's read to b2's
      // read, and b1's read came before a2's read. LINEARIZATION POINT: any instant in between.
      if (a1.version() == a2.version() && b1.version() == b2.version()) {
        return new Pair(a1.value(), b1.value());
      }
      // Something changed, so the earlier collect may be torn. Use the newer collect as the base
      // and compare again with a fresh one. This loop ends only when a window with no writes
      // appears: that is exactly obstruction-freedom.
      a1 = a2;
      b1 = b2;
      Thread.onSpinWait();
    }
  }
}
