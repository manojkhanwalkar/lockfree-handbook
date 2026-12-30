package handbook.ex05_consensus;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Two-thread consensus from {@code getAndSet}. Each thread publishes its proposal, then swaps its
 * own id into a shared cell that starts at {@code -1}. The thread that finds {@code -1} was first
 * and decides its own proposal; the other thread finds the first thread's id and adopts that
 * thread's proposal.
 *
 * <pre>
 *   proposals: [ 0: ? ][ 1: ? ]       first = -1
 *   thread 0: publish, getAndSet(0) returns -1 -> first, decides its own proposal
 *   thread 1: publish, getAndSet(1) returns  0 -> second, decides proposals[0]
 * </pre>
 *
 * <p><b>Consensus number.</b> Exactly two threads work here. A third thread's {@code getAndSet}
 * would return the <em>second</em> thread's id, not the first's, so it could not tell who won. That
 * this limit is unavoidable for {@code getAndSet} (and queues, fetch-and-add, test-and-set) is
 * Herlihy's 1991 result; this code only shows the obvious extension failing and proves nothing
 * general.
 *
 * <p>Guide: {@code docs/ex05_consensus.md}.
 *
 * @param <T> the type of the proposed values
 */
public final class SwapConsensus<T> implements Consensus<T> {
  /** The value of {@link #first} before anyone has swapped. Thread ids are never negative. */
  private static final int NOBODY = -1;

  /**
   * Slot {@code i} is written once by thread {@code i} and read at most once by the other thread;
   * atomic array elements give volatile access, so a published proposal is visible to the loser.
   */
  private final AtomicReferenceArray<T> proposals = new AtomicReferenceArray<>(2);

  /** Id of the first thread to swap, or {@link #NOBODY}. Written by getAndSet from both threads. */
  private final AtomicInteger first = new AtomicInteger(NOBODY);

  /** Final, non-volatile: set once at construction, read at the two pause points. */
  private final Hook hook;

  /** Creates a consensus object with no pause points. */
  public SwapConsensus() {
    this(Hook.NONE);
  }

  /**
   * Creates a consensus object that calls {@code hook} at {@code consensus.afterPublish} and {@code
   * consensus.afterDecide} (after the swap, before the result is computed).
   *
   * @param hook the pause points, normally {@link Hook#NONE}
   */
  public SwapConsensus(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Proposes a value and returns the agreed one.
   *
   * <p><b>Progress:</b> wait-free where the hardware provides an atomic exchange. One
   * compare-and-set, one {@code getAndSet} and at most one read; no loop, no waiting for the other
   * thread.
   *
   * <p><b>Linearization point:</b> the {@code getAndSet}. Whichever thread's swap comes first in
   * the cell's atomic order decides; the second swap linearizes after it.
   *
   * <p><b>Why it holds:</b> the swap always succeeds in one step, and what it returns tells the
   * caller whether it was first. The loser's read of the first thread's slot finds a value because
   * that thread published before swapping, and the loser swapped after it.
   *
   * @param me 0 or 1
   * @param proposal the value to propose, not {@code null}
   * @return the proposal of whichever thread swapped first
   * @throws NullPointerException if {@code proposal} is {@code null}
   * @throws IllegalArgumentException if {@code me} is not 0 or 1
   * @throws IllegalStateException if {@code me} has already called
   */
  @Override
  public T decide(int me, T proposal) {
    Objects.requireNonNull(proposal, "proposal");
    if (me < 0 || me > 1) {
      throw new IllegalArgumentException("me must be 0 or 1: " + me);
    }
    // Step 1: publish first, so whoever sees our id in the cell can find our proposal. The CAS only
    // rejects a repeated call with the same id; it is not a retry loop.
    if (!proposals.compareAndSet(me, null, proposal)) {
      throw new IllegalStateException("thread " + me + " has already decided");
    }
    hook.at("consensus.afterPublish");

    // Step 2: swap our id in and look at what was there. LINEARIZATION POINT. NOBODY means we got
    // in first. Anything else is the id of the thread that did. getAndSet cannot fail or retry.
    int before = first.getAndSet(me);
    hook.at("consensus.afterDecide");

    // Step 3: the first thread keeps its proposal; the other adopts the first one's published slot.
    return before == NOBODY ? proposal : proposals.get(before);
  }

  @Override
  public int threads() {
    return 2;
  }
}
