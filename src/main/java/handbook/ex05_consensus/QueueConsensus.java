package handbook.ex05_consensus;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Two-thread consensus from a queue that holds two tokens, {@code WIN} then {@code LOSE}. Each
 * thread publishes its proposal, then takes the next token; whoever gets {@code WIN} decides its
 * own proposal, and the thread that gets {@code LOSE} adopts the other thread's proposal.
 *
 * <pre>
 *   proposals: [ 0: ? ][ 1: ? ]       tokens: [ WIN ][ LOSE ]   next = 0
 *   thread 0 publishes, takes tokens[next++] = WIN  -> decides its own proposal
 *   thread 1 publishes, takes tokens[next++] = LOSE -> decides proposals[0]
 * </pre>
 *
 * <p>The "queue" is an array prefilled with the two tokens and an index advanced with {@code
 * getAndIncrement}, so a dequeue is one fetch-and-add and cannot fail or retry. That is what keeps
 * it wait-free.
 *
 * <p><b>Consensus number.</b> This works for exactly two threads. By a theorem of Herlihy (1991), a
 * FIFO queue (and fetch-and-add, and {@code getAndSet}) cannot solve wait-free consensus for three
 * threads, even together with atomic registers. This code does not prove that theorem; it only
 * shows why the obvious three-thread extension fails: a thread that draws the second or third token
 * learns that it lost, but not <em>who</em> won, because either earlier thread could have.
 *
 * <p>Guide: {@code docs/ex05_consensus.md}.
 *
 * @param <T> the type of the proposed values
 */
public final class QueueConsensus<T> implements Consensus<T> {
  /** What a thread finds when it takes a token from the front of the queue. */
  private enum Token {
    WIN,
    LOSE
  }

  /**
   * The prefilled queue contents, oldest first. Never modified after class initialisation, so any
   * thread may read it without synchronisation.
   */
  private static final Token[] TOKENS = {Token.WIN, Token.LOSE};

  /**
   * Slot {@code i} is written once by thread {@code i} (before it takes a token) and read, at most
   * once, by the other thread. An atomic array gives volatile reads and writes of the elements,
   * which is what makes a published proposal visible to the loser.
   */
  private final AtomicReferenceArray<T> proposals = new AtomicReferenceArray<>(2);

  /**
   * Index of the next token to hand out. Written by getAndIncrement from both threads; each of the
   * two calls gets a distinct index, so it never exceeds 2 as long as each id calls once.
   */
  private final AtomicInteger next = new AtomicInteger();

  /** Final, non-volatile: set once at construction, read at the two pause points. */
  private final Hook hook;

  /** Creates a consensus object with no pause points. */
  public QueueConsensus() {
    this(Hook.NONE);
  }

  /**
   * Creates a consensus object that calls {@code hook} at {@code consensus.afterPublish} (proposal
   * published, token not yet taken) and {@code consensus.afterDecide} (token taken, result not yet
   * computed).
   *
   * @param hook the pause points, normally {@link Hook#NONE}
   */
  public QueueConsensus(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Proposes a value and returns the agreed one.
   *
   * <p><b>Progress:</b> wait-free where the hardware provides fetch-and-add. At most one
   * compare-and-set, one fetch-and-add and one read, no loop and no waiting for the other thread.
   *
   * <p><b>Linearization point:</b> the {@code getAndIncrement} that takes a token. The thread that
   * draws {@code WIN} fixes the decision with that step; the thread that draws {@code LOSE}
   * linearizes later, at its own draw, so the order "winner, then loser" is a legal sequential
   * history of a one-shot consensus object.
   *
   * <p><b>Why it holds:</b> there is no loop, and no step waits on the other thread. The loser's
   * read of {@code proposals[1 - me]} always finds a value: the winner published before it drew
   * {@code WIN}, and the loser drew after the winner, and all of these are volatile operations,
   * which are ordered consistently with each thread's program order.
   *
   * @param me 0 or 1
   * @param proposal the value to propose, not {@code null}
   * @return the winner's proposal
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
    // Step 1: publish the proposal BEFORE taking a token. If we took the token first, a thread
    // that loses to us could look for our proposal while it is still missing. The compare-and-set
    // is not a retry loop: it only guards against a second call with the same id, so on failure we
    // throw rather than retry.
    if (!proposals.compareAndSet(me, null, proposal)) {
      throw new IllegalStateException("thread " + me + " has already decided");
    }
    hook.at("consensus.afterPublish");

    // Step 2: take the next token. LINEARIZATION POINT. Exactly one caller gets index 0 (WIN).
    // No retry is possible or needed: getAndIncrement always succeeds and hands out a unique index.
    Token token = TOKENS[next.getAndIncrement()];
    hook.at("consensus.afterDecide");

    // Step 3: the winner keeps its own proposal. The loser is the only other thread, so the winner
    // is "the other one"; its slot was filled before it drew WIN, so the read cannot see null.
    return token == Token.WIN ? proposal : proposals.get(1 - me);
  }

  @Override
  public int threads() {
    return 2;
  }
}
