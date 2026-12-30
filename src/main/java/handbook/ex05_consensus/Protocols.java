package handbook.ex05_consensus;

import handbook.ex05_consensus.InterleavingExplorer.Result;
import handbook.ex05_consensus.InterleavingExplorer.Step;
import java.util.List;
import java.util.function.IntFunction;

/**
 * Two-thread consensus protocols written as explicit steps for the {@link InterleavingExplorer}:
 * two that use only reads and writes (and so must fail somewhere), and the CAS, swap and queue
 * protocols that the real classes implement (which must not), plus one deliberately broken CAS
 * protocol that shows the explorer can find an ordering mistake.
 *
 * <p>These are <em>models</em> of the classes, written separately so the explorer can interleave
 * them one shared access at a time. They are not the classes themselves; the real classes are
 * tested with real threads.
 *
 * <p>Every step is one shared access (a read, a write, or one atomic operation) followed by local
 * bookkeeping. The state is one plain object because the explorer runs the steps on a single
 * thread.
 */
public final class Protocols {
  /** Marks an empty register in {@link Regs}. */
  static final int NONE = -1;

  private Protocols() {}

  /**
   * The shared registers and each thread's private variables for every protocol here.
   *
   * <p>Shared: {@code prop} (one slot per thread) and {@code cell} (the winner, first or ticket
   * counter, depending on the protocol). Private to thread {@code i}: {@code seen[i]} and {@code
   * decision[i]}.
   */
  static final class Regs {
    /** Each thread's own proposal; fixed for the run. */
    final int[] input;

    /** Shared: the slot where each thread publishes its proposal; {@link #NONE} until then. */
    final int[] prop = {NONE, NONE};

    /** Private to each thread: what it last got from {@link #cell}. */
    final int[] seen = {NONE, NONE};

    /** Private to each thread: the value it decided; {@link #NONE} while undecided. */
    final int[] decision = {NONE, NONE};

    /** Shared: the winner's id, the first swapper's id or the ticket counter. */
    int cell;

    /**
     * Creates the starting state.
     *
     * @param cell the first value of the shared cell
     * @param input0 thread 0's proposal
     * @param input1 thread 1's proposal
     */
    Regs(int cell, int input0, int input1) {
      this.cell = cell;
      this.input = new int[] {input0, input1};
    }

    /**
     * Agreement and validity: both decided, the same value, and that value is an input.
     *
     * @return true if both hold; meant for a finished run
     */
    boolean good() {
      return decision[0] == decision[1] && (decision[0] == input[0] || decision[0] == input[1]);
    }

    @Override
    public String toString() {
      return "prop=["
          + prop[0]
          + ","
          + prop[1]
          + "] cell="
          + cell
          + " decisions=["
          + decision[0]
          + ","
          + decision[1]
          + "]";
    }
  }

  /** Builds thread {@code i}'s steps for one protocol. */
  private interface Steps extends IntFunction<List<Step<Regs>>> {}

  private static Result run(int cell0, int p0, int p1, Steps steps) {
    return InterleavingExplorer.explore(
        () -> new Regs(cell0, p0, p1), steps.apply(0), steps.apply(1), Regs::good);
  }

  private static Step<Regs> publish(int me) {
    return new Step<>("write prop[" + me + "]", r -> r.prop[me] = r.input[me]);
  }

  /**
   * A read/write protocol that "adopts": write my proposal, read the other's slot, and if it is
   * filled decide that value, otherwise decide my own. Both threads can write before either reads,
   * and then each adopts the other's value, so they swap and disagree.
   *
   * @param p0 thread 0's proposal
   * @param p1 thread 1's proposal
   * @return the exploration result; it has violations
   */
  public static Result readWriteAdopt(int p0, int p1) {
    return run(
        NONE,
        p0,
        p1,
        me ->
            List.of(
                publish(me),
                new Step<>(
                    "read prop[" + (1 - me) + "], decide",
                    r -> {
                      int other = r.prop[1 - me];
                      r.decision[me] = other == NONE ? r.input[me] : other;
                    })));
  }

  /**
   * A read/write protocol that decides the minimum: write my proposal, read the other's slot, and
   * decide the smaller of the two if the other is filled, otherwise my own. It looks safer than
   * {@link #readWriteAdopt} (it disagrees only when thread 1, the one with the larger proposal,
   * runs completely before thread 0 starts: 1 of the 6 schedules), but that one schedule is enough
   * to break it.
   *
   * @param p0 thread 0's proposal
   * @param p1 thread 1's proposal
   * @return the exploration result; it has violations unless {@code p0 == p1}
   */
  public static Result readWriteMin(int p0, int p1) {
    return run(
        NONE,
        p0,
        p1,
        me ->
            List.of(
                publish(me),
                new Step<>(
                    "read prop[" + (1 - me) + "], decide",
                    r -> {
                      int other = r.prop[1 - me];
                      r.decision[me] = other == NONE ? r.input[me] : Math.min(r.input[me], other);
                    })));
  }

  /**
   * The CAS protocol of {@link CasConsensus}: publish, CAS the id into the winner cell, and a loser
   * reads the cell and then the winner's slot. Every interleaving must agree.
   *
   * @param p0 thread 0's proposal
   * @param p1 thread 1's proposal
   * @return the exploration result; it has no violations
   */
  public static Result cas(int p0, int p1) {
    return run(
        NONE,
        p0,
        p1,
        me ->
            List.of(
                publish(me),
                new Step<>(
                    "CAS(winner, none, " + me + ")",
                    r -> {
                      if (r.cell == NONE) {
                        r.cell = me;
                        r.decision[me] = r.input[me];
                      }
                    }),
                new Step<>(
                    "lost: read winner",
                    r -> {
                      if (r.decision[me] == NONE) {
                        r.seen[me] = r.cell;
                      }
                    }),
                new Step<>(
                    "lost: read prop[winner]",
                    r -> {
                      if (r.decision[me] == NONE) {
                        r.decision[me] = r.prop[r.seen[me]];
                      }
                    })));
  }

  /**
   * The protocol of {@link SwapConsensus}: publish, swap my id into the cell, and the second
   * swapper reads the first one's slot.
   *
   * @param p0 thread 0's proposal
   * @param p1 thread 1's proposal
   * @return the exploration result; it has no violations
   */
  public static Result swap(int p0, int p1) {
    return run(
        NONE,
        p0,
        p1,
        me ->
            List.of(
                publish(me),
                new Step<>(
                    "getAndSet(first, " + me + ")",
                    r -> {
                      r.seen[me] = r.cell;
                      r.cell = me;
                      if (r.seen[me] == NONE) {
                        r.decision[me] = r.input[me];
                      }
                    }),
                new Step<>(
                    "second: read prop[first]",
                    r -> {
                      if (r.decision[me] == NONE) {
                        r.decision[me] = r.prop[r.seen[me]];
                      }
                    })));
  }

  /**
   * The protocol of {@link QueueConsensus}: publish, take the next ticket (0 wins), and the loser
   * reads the other thread's slot.
   *
   * @param p0 thread 0's proposal
   * @param p1 thread 1's proposal
   * @return the exploration result; it has no violations
   */
  public static Result queue(int p0, int p1) {
    return run(
        0,
        p0,
        p1,
        me ->
            List.of(
                publish(me),
                new Step<>(
                    "take next token",
                    r -> {
                      r.seen[me] = r.cell++;
                      if (r.seen[me] == 0) {
                        r.decision[me] = r.input[me];
                      }
                    }),
                new Step<>(
                    "lost: read prop[" + (1 - me) + "]",
                    r -> {
                      if (r.decision[me] == NONE) {
                        r.decision[me] = r.prop[1 - me];
                      }
                    })));
  }

  /**
   * The CAS protocol with its two first steps swapped: race first, publish afterwards. This is the
   * ordering mistake the real classes avoid. A loser can read the winner's slot before the winner
   * has filled it and "decide" nothing, so validity fails.
   *
   * @param p0 thread 0's proposal
   * @param p1 thread 1's proposal
   * @return the exploration result; it has violations
   */
  public static Result casPublishTooLate(int p0, int p1) {
    return run(
        NONE,
        p0,
        p1,
        me ->
            List.of(
                new Step<>(
                    "CAS(winner, none, " + me + ")",
                    r -> {
                      if (r.cell == NONE) {
                        r.cell = me;
                        r.decision[me] = r.input[me];
                      }
                    }),
                publish(me),
                new Step<>(
                    "lost: read winner",
                    r -> {
                      if (r.decision[me] == NONE) {
                        r.seen[me] = r.cell;
                      }
                    }),
                new Step<>(
                    "lost: read prop[winner]",
                    r -> {
                      if (r.decision[me] == NONE) {
                        r.decision[me] = r.prop[r.seen[me]];
                      }
                    })));
  }
}
