package handbook.ex20_scheduler;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts the outstanding units of one run; the run is finished when the count is zero.
 *
 * <p>A <em>unit</em> is one scheduled piece of work: a task body or a task continuation. The rule
 * that makes the count trustworthy has two halves:
 *
 * <ul>
 *   <li>call {@link #beforeVisible()} <em>before</em> the unit can be seen by another thread
 *       (before it is pushed or published), so a thief can never finish a unit that was not yet
 *       counted;
 *   <li>call {@link #afterFinished()} <em>after</em> the unit has finished <em>and</em> after
 *       everything it caused has been counted: the next unit it schedules (a parent's continuation)
 *       is counted first, then this one is released. The other order lets the count touch zero
 *       while work is still to come.
 * </ul>
 *
 * <p>The count is one {@link AtomicLong}, written only by fetch-and-add. Zero is final for a run
 * only if every unit followed the rule above; the pool's tests show what happens when one does not.
 */
public final class TerminationDetector {
  // The number of units counted and not yet released. Written by any thread, only by
  // getAndAdd; volatile semantics because the waiting caller reads it without any other lock.
  private final AtomicLong outstanding = new AtomicLong();

  /**
   * Counts one more unit. Call before the unit becomes visible to any other thread.
   *
   * <p>Progress: wait-free where the hardware provides fetch-and-add (one {@code getAndIncrement},
   * no loop). Linearization point: that increment.
   */
  public void beforeVisible() {
    outstanding.incrementAndGet();
  }

  /**
   * Releases one unit. Call after the unit finished and after any unit it scheduled was counted.
   *
   * <p>Progress: wait-free where the hardware provides fetch-and-add. Linearization point: the
   * decrement.
   *
   * @return true if this call brought the count to zero, so the run is finished
   * @throws IllegalStateException if more units were released than counted (an accounting bug)
   */
  public boolean afterFinished() {
    long now = outstanding.decrementAndGet();
    if (now < 0) {
      // Put it back, so the detector is not left below zero for the diagnostics, then fail loudly.
      outstanding.incrementAndGet();
      throw new IllegalStateException("more units finished than were counted");
    }
    return now == 0;
  }

  /**
   * Returns whether the count is zero. Wait-free, one volatile read. A zero read before the first
   * {@link #beforeVisible()} of a run means "nothing started", not "finished".
   *
   * @return true if no unit is outstanding
   */
  public boolean isDone() {
    return outstanding.get() == 0;
  }

  /**
   * Returns the number of outstanding units. Wait-free, one volatile read; a diagnostic.
   *
   * @return the current count, at least 0
   */
  public long outstanding() {
    return outstanding.get();
  }
}
