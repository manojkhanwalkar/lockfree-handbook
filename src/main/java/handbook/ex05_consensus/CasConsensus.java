package handbook.ex05_consensus;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Consensus for any number of threads from one compare-and-set. Each thread publishes its proposal
 * in its own slot, then tries to CAS its id into a shared {@code winner} cell that starts at {@code
 * -1}. Exactly one CAS succeeds. The winner decides its own proposal; everyone else reads the
 * winner's id and adopts the proposal in the winner's slot.
 *
 * <pre>
 *   proposals: [ 0: a ][ 1: b ][ 2: c ][ 3: d ]       winner = -1
 *   thread 2: CAS(winner, -1, 2) succeeds     -> decides c
 *   thread 0: CAS(winner, -1, 0) fails        -> reads winner = 2, decides proposals[2] = c
 *   thread 3: CAS(winner, -1, 3) fails        -> reads winner = 2, decides c
 * </pre>
 *
 * <p><b>Consensus number.</b> Compare-and-set has consensus number infinity: this one cell solves
 * wait-free consensus for any {@code n}, which is why CAS can build every other wait-free object
 * (examples 6 and 7). Unlike a queue or {@code getAndSet}, a failed CAS leaves the winner's id in
 * the cell for every loser to read, however many losers there are.
 *
 * <p>Guide: {@code docs/ex05_consensus.md}.
 *
 * @param <T> the type of the proposed values
 */
public final class CasConsensus<T> implements Consensus<T> {
  /** The value of {@link #winner} while the race is still open. Thread ids are never negative. */
  private static final int OPEN = -1;

  /**
   * Slot {@code i} is written once, by thread {@code i}, and read by any other thread after the
   * race. Atomic array elements give volatile access, so a published proposal is visible to
   * everyone who sees the winner's id.
   *
   * <p>Padding is deliberately absent: the object is used once per decision, so neighbouring slots
   * sharing a cache line costs at most a few extra misses in a one-shot race, not a hot loop.
   */
  private final AtomicReferenceArray<T> proposals;

  /** Id of the winning thread, or {@link #OPEN}. Changes exactly once, by a successful CAS. */
  private final AtomicInteger winner = new AtomicInteger(OPEN);

  /** Final, non-volatile: set once at construction, read at the two pause points. */
  private final Hook hook;

  /**
   * Creates a consensus object for {@code threads} threads with no pause points.
   *
   * @param threads how many threads take part, at least 1
   */
  public CasConsensus(int threads) {
    this(threads, Hook.NONE);
  }

  /**
   * Creates a consensus object that calls {@code hook} at {@code consensus.afterPublish} and {@code
   * consensus.afterDecide} (after the CAS, before the result is computed).
   *
   * @param threads how many threads take part, at least 1
   * @param hook the pause points, normally {@link Hook#NONE}
   * @throws IllegalArgumentException if {@code threads} is less than 1
   */
  public CasConsensus(int threads, Hook hook) {
    if (threads < 1) {
      throw new IllegalArgumentException("threads must be at least 1: " + threads);
    }
    this.proposals = new AtomicReferenceArray<>(threads);
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Proposes a value and returns the agreed one.
   *
   * <p><b>Progress:</b> wait-free. One compare-and-set to publish, one to race, at most two reads;
   * no loop, so the step count is the same constant however many threads take part or stall.
   *
   * <p><b>Linearization point:</b> the successful CAS on {@code winner} (the winner's call
   * linearizes there, and fixes the decision for everyone). A loser linearizes at its failed CAS,
   * which is after the winning one.
   *
   * <p><b>Why it holds:</b> a CAS from {@code OPEN} succeeds for exactly one thread, because the
   * cell never returns to {@code OPEN}. A thread whose CAS fails knows the cell is already set, so
   * its following read cannot see {@code OPEN}. The winner published before its CAS, so the
   * proposal the loser then reads is never {@code null}.
   *
   * @param me this thread's id, {@code 0 <= me < threads()}
   * @param proposal the value to propose, not {@code null}
   * @return the winner's proposal
   * @throws NullPointerException if {@code proposal} is {@code null}
   * @throws IllegalArgumentException if {@code me} is out of range
   * @throws IllegalStateException if {@code me} has already called
   */
  @Override
  public T decide(int me, T proposal) {
    Objects.requireNonNull(proposal, "proposal");
    if (me < 0 || me >= proposals.length()) {
      throw new IllegalArgumentException("me out of range: " + me);
    }
    // Step 1: publish first. Once our id can be seen in `winner`, our proposal must already be
    // readable. The CAS only rejects a repeated call with the same id; it is not a retry loop.
    if (!proposals.compareAndSet(me, null, proposal)) {
      throw new IllegalStateException("thread " + me + " has already decided");
    }
    hook.at("consensus.afterPublish");

    // Step 2: race for the decision. LINEARIZATION POINT when it succeeds. Failure is not an
    // error and needs no retry: it means somebody else's id is already in the cell for good.
    boolean won = winner.compareAndSet(OPEN, me);
    hook.at("consensus.afterDecide");
    if (won) {
      return proposal;
    }

    // Step 3: we lost, so the cell holds the winner's id (it never goes back to OPEN). Adopt the
    // proposal the winner published before its CAS.
    return proposals.get(winner.get());
  }

  /**
   * Returns the proposal in slot {@code id}, or {@code null} if unpublished. Test hook.
   *
   * @param id the thread id whose slot to read
   * @return the published proposal, or {@code null}
   */
  T published(int id) {
    return proposals.get(id);
  }

  @Override
  public int threads() {
    return proposals.length();
  }
}
