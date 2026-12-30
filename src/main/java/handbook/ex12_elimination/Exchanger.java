package handbook.ex12_elimination;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicStampedReference;

/**
 * A one-slot meeting point where two threads swap items (our own, not the JDK's {@code Exchanger}).
 * The item and the state live together in one {@link AtomicStampedReference}, so a single
 * compare-and-set (CAS) changes both.
 *
 * <pre>
 *   EMPTY   --first thread CASes its item in-->            WAITING(first)
 *   WAITING --second thread CASes its item in-->           BUSY(second)   &lt;- exchange
 *   BUSY    --first thread takes second's item, resets-->  EMPTY
 *   WAITING --first thread's timeout CAS-->                EMPTY          (nobody came)
 * </pre>
 *
 * <p>Offers are compared by identity, so every call must pass a freshly allocated object. A slot in
 * {@code BUSY} belongs to the first thread alone: any other thread that sees it leaves.
 *
 * <p>Guide: {@code docs/ex12_elimination.md}. AMP chapter 11.
 *
 * @param <V> the offer type; offers must not be {@code null}
 */
public final class Exchanger<V> {
  /** Stamp: nobody is here. */
  static final int EMPTY = 0;

  /** Stamp: the first thread has left its item and waits for a partner. */
  static final int WAITING = 1;

  /** Stamp: a partner has swapped; only the first thread may reset the slot. */
  static final int BUSY = 2;

  /** Longs of padding on each side of the hot field: 16 longs are 128 bytes, two cache lines. */
  private static final int PAD = 16;

  // Allocated one after the other, so the two arrays tend to sit on either side of the slot and
  // the cell shares no cache line with its neighbour exchangers. The JVM decides the layout, so
  // this is best effort and no test can prove it.
  private final long[] padBefore = new long[PAD];
  private final AtomicStampedReference<V> slot = new AtomicStampedReference<>(null, EMPTY);
  private final long[] padAfter = new long[PAD];

  /** Pause points {@code exchange.waiting} and {@code exchange.beforeTimeoutCas}. */
  private final Hook hook;

  /** Creates an empty exchanger with no pause points. */
  public Exchanger() {
    this(Hook.NONE);
  }

  /**
   * Creates an empty exchanger.
   *
   * @param hook called at {@code exchange.waiting} and {@code exchange.beforeTimeoutCas}
   */
  public Exchanger(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Offers {@code mine} and waits up to {@code timeoutNanos} for a partner.
   *
   * <p>Progress: wait-free in the sense that matters here: the call ends within the timeout plus a
   * constant number of steps, and a frozen partner cannot hold it up beyond the timeout, because a
   * waiter that times out leaves by its own CAS. A waiter frozen in the slot holds it: the next
   * caller swaps with it ({@code WAITING} to {@code BUSY}), and only later callers see {@code BUSY}
   * and return at once, so the frozen thread costs one slot but never blocks another thread.
   * Linearization point: the CAS from {@code WAITING} to {@code BUSY} for a pair that exchanged;
   * for a call that returns {@code null}, the read or CAS that showed it was alone, busy or timed
   * out.
   *
   * @param mine a fresh, non-null offer
   * @param timeoutNanos how long the first thread waits for a partner, in nanoseconds
   * @return the partner's offer, or {@code null} if no exchange happened
   * @throws NullPointerException if {@code mine} is null
   * @throws IllegalArgumentException if {@code timeoutNanos} is negative
   */
  public V exchange(V mine, long timeoutNanos) {
    Objects.requireNonNull(mine, "mine");
    if (timeoutNanos < 0) {
      throw new IllegalArgumentException("timeoutNanos must not be negative: " + timeoutNanos);
    }
    // Deadlines are compared by subtraction, so a wrapped sum is fine for any non-negative wait.
    long deadline = System.nanoTime() + timeoutNanos;
    int[] stamp = new int[1];
    do {
      // One atomic read of item and state together.
      V theirs = slot.get(stamp);
      switch (stamp[0]) {
        case EMPTY -> {
          // We are first: leave our item. If the CAS fails someone else got here first; re-read.
          if (slot.compareAndSet(null, mine, EMPTY, WAITING)) {
            return awaitPartner(mine, deadline);
          }
        }
        case WAITING -> {
          // We are second: swap in our item. LINEARIZATION POINT when it succeeds: the pair has
          // exchanged. A failed CAS means the first thread timed out or another second arrived.
          if (slot.compareAndSet(theirs, mine, WAITING, BUSY)) {
            return theirs;
          }
        }
        default -> {
          return null; // BUSY: a pair is finishing here. Do not wait; go use another path.
        }
      }
    } while (System.nanoTime() - deadline < 0);
    return null;
  }

  /** The first thread's side: spin until a partner turns the slot BUSY or the deadline passes. */
  private V awaitPartner(V mine, long deadline) {
    hook.at("exchange.waiting");
    int[] stamp = new int[1];
    while (System.nanoTime() - deadline < 0) {
      V theirs = slot.get(stamp);
      if (stamp[0] == BUSY) {
        slot.set(null, EMPTY); // only we may leave BUSY, so a plain write is safe
        return theirs;
      }
      Thread.onSpinWait();
    }
    hook.at("exchange.beforeTimeoutCas");
    // Timeout rule: try to withdraw. LINEARIZATION POINT (no exchange): the slot is empty again.
    if (slot.compareAndSet(mine, null, WAITING, EMPTY)) {
      return null;
    }
    // The CAS failed, so the slot is not WAITING(mine) any more: a partner arrived just now. Only
    // the partner changes WAITING, and only we change BUSY, so the slot is BUSY and stable. We must
    // finish the exchange, or the partner would think it swapped with someone who left.
    V theirs = slot.getReference();
    slot.set(null, EMPTY);
    return theirs;
  }

  /**
   * Returns the current state stamp; for tests.
   *
   * @return {@link #EMPTY}, {@link #WAITING} or {@link #BUSY}
   */
  int state() {
    return slot.getStamp();
  }

  /**
   * Returns the number of padding longs around the slot; for tests.
   *
   * @return the longs before and after the slot, added together
   */
  int padding() {
    return padBefore.length + padAfter.length;
  }
}
