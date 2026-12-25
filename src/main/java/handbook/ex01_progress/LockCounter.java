package handbook.ex01_progress;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

// BLOCKING BASELINE: this class takes a lock on purpose. It shows what "blocking" looks like.
/**
 * A counter guarded by one lock: the blocking baseline. If a thread stalls while it holds the lock,
 * every other caller waits until it comes back.
 *
 * <p>Guide: {@code docs/ex01_progress.md}. AMP chapter 3.
 */
public final class LockCounter implements Counter {
  /** Guards {@link #value}. Every read and write of the value happens while it is held. */
  private final ReentrantLock lock = new ReentrantLock();

  /** The count. Plain field: the lock gives the ordering, so it needs no atomic or volatile. */
  private long value;

  /** Pause point {@code lock.held}, called while the lock is held. Final and non-volatile. */
  private final Hook hook;

  /** Creates a counter at zero with no pause points. */
  public LockCounter() {
    this(Hook.NONE);
  }

  /**
   * Creates a counter at zero that calls {@code hook} at {@code lock.held}.
   *
   * @param hook the pause points, usually a stall-test gate
   */
  public LockCounter(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Adds one and returns the new value.
   *
   * <p>Progress: blocking. A thread stalled while holding the lock stops every other caller.
   * Linearization point: the write to {@code value} inside the critical section.
   */
  @Override
  public long increment() {
    lock.lock();
    try {
      // The pause point sits inside the critical section: a frozen thread here holds the lock.
      hook.at("lock.held");
      // LINEARIZATION POINT: the update is done while no other thread can touch the value.
      return ++value;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Reads the value.
   *
   * <p>Progress: blocking, for the same reason as {@link #increment}. Linearization point: the read
   * inside the critical section.
   */
  @Override
  public long get() {
    lock.lock();
    try {
      // LINEARIZATION POINT: the read is ordered against every increment by the lock.
      return value;
    } finally {
      lock.unlock();
    }
  }
}
