package handbook.common;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hands out small thread ids {@code 0..n-1}.
 *
 * <p>Many algorithms keep one array cell per participating thread (announce arrays, hazard slots,
 * per-thread counters). They need each thread to own a stable, small index. Java thread ids are
 * large and sparse, so a thread asks for a slot with {@link #register()} and gives it back with
 * {@link #close(int)}.
 *
 * <p>This class is test and demo infrastructure, not an algorithm under study.
 */
public final class Slots {
  private final AtomicBoolean[] taken;

  /**
   * Creates a registry with room for {@code capacity} threads.
   *
   * @param capacity the maximum number of simultaneously registered threads
   */
  public Slots(int capacity) {
    if (capacity <= 0) {
      throw new IllegalArgumentException("capacity must be positive");
    }
    taken = new AtomicBoolean[capacity];
    for (int i = 0; i < capacity; i++) {
      taken[i] = new AtomicBoolean();
    }
  }

  /**
   * Returns the number of slots.
   *
   * @return the capacity given at construction
   */
  public int capacity() {
    return taken.length;
  }

  /**
   * Claims the lowest free slot.
   *
   * <p>Lock-free: each attempt is one CAS on one flag; a failed CAS means another thread claimed
   * that slot, so some registration succeeded.
   *
   * @return the claimed id
   * @throws IllegalStateException if every slot is taken
   */
  public int register() {
    for (int id = 0; id < taken.length; id++) {
      // Claim only if free. The CAS makes two racing threads pick different ids.
      if (taken[id].compareAndSet(false, true)) {
        return id;
      }
    }
    throw new IllegalStateException("all " + taken.length + " slots are registered");
  }

  /**
   * Releases a slot so another thread can use it.
   *
   * @param id a value returned by {@link #register()}
   * @throws IllegalStateException if the slot was not registered
   */
  public void close(int id) {
    if (!taken[id].compareAndSet(true, false)) {
      throw new IllegalStateException("slot " + id + " is not registered");
    }
  }
}
