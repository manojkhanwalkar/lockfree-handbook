package handbook.ex12_elimination;

import handbook.common.Hook;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A fixed-width array of {@link Exchanger}s. A thread that lost a race for the stack's top visits a
 * random slot; spreading visitors over {@code width} slots keeps them from crowding one cell.
 *
 * <p>Guide: {@code docs/ex12_elimination.md}. AMP chapter 11.
 *
 * @param <V> the offer type
 */
public final class EliminationArray<V> {
  private final Exchanger<V>[] slots;

  /**
   * Creates the array.
   *
   * @param width the number of slots, at least 1
   * @param hook passed to every slot's exchanger
   */
  @SuppressWarnings("unchecked")
  public EliminationArray(int width, Hook hook) {
    if (width < 1) {
      throw new IllegalArgumentException("width must be at least 1");
    }
    slots = new Exchanger[width];
    for (int i = 0; i < width; i++) {
      slots[i] = new Exchanger<>(hook);
    }
  }

  /**
   * Visits a random slot.
   *
   * <p>Progress and linearization point: those of {@link Exchanger#exchange}; the random choice is
   * one local step.
   *
   * @param mine a fresh, non-null offer
   * @param timeoutNanos how long to wait for a partner at the chosen slot
   * @return the partner's offer, or {@code null} if no exchange happened
   */
  public V visit(V mine, long timeoutNanos) {
    return slots[ThreadLocalRandom.current().nextInt(slots.length)].exchange(mine, timeoutNanos);
  }

  /**
   * Returns the number of slots.
   *
   * <p>Progress: wait-free; reads a final field, so it has no linearization point to speak of.
   *
   * @return the width given at construction
   */
  public int width() {
    return slots.length;
  }

  /**
   * Returns the slot at {@code index}; for tests.
   *
   * @param index from 0 to {@code width() - 1}
   * @return the exchanger in that slot
   */
  Exchanger<V> slot(int index) {
    return slots[index];
  }
}
