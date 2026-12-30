package handbook.common;

import handbook.common.History.Call;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A Wing-Gong style linearizability checker.
 *
 * <p>A history is linearizable if the calls can be put in a sequence that (1) respects real time: a
 * call that returned before another started stays before it, and (2) is legal for a sequential
 * model of the object. The search tries each call that could go first (no other pending call
 * finished before it started), applies it to the model, and recurses. Failed (remaining calls,
 * model state) pairs are remembered so the search never repeats them. Histories are kept short (at
 * most 4 threads and 5 calls per thread) so the search stays small.
 */
public final class LinChecker {
  private LinChecker() {}

  /**
   * A sequential specification.
   *
   * @param <S> an immutable state type with value-based {@code equals} and {@code hashCode}
   */
  public interface Model<S> {
    /**
     * Returns the initial state.
     *
     * @return the state before any call
     */
    S init();

    /**
     * Applies one call to a state.
     *
     * @param state the state before the call
     * @param op the description of the operation, as recorded in the history
     * @param result what the real call returned
     * @return the next state if {@code result} is what the object could legally return for {@code
     *     op} in {@code state}; empty if not
     */
    Optional<S> step(S state, Object op, Object result);
  }

  /**
   * Returns true if some legal sequential order of {@code calls} respects real time.
   *
   * @param <S> the model's state type
   * @param calls the completed calls of one history, at most 62
   * @param model the sequential specification the order must satisfy
   * @return true if the history is linearizable against {@code model}
   * @throws IllegalArgumentException if there are more than 62 calls
   */
  public static <S> boolean isLinearizable(List<Call> calls, Model<S> model) {
    if (calls.size() > 62) {
      throw new IllegalArgumentException("history too long: " + calls.size());
    }
    long all = calls.size() == 0 ? 0 : (1L << calls.size()) - 1;
    return search(calls, model, all, model.init(), new HashSet<>());
  }

  /**
   * Tries to order the {@code remaining} calls (a bit mask over {@code calls}) legally, starting
   * from {@code state}. Depth-first: pick any call that may go first, apply it to the model, and
   * recurse; {@code failed} remembers (remaining, state) pairs already shown to have no solution.
   */
  private static <S> boolean search(
      List<Call> calls, Model<S> model, long remaining, S state, Set<Memo<S>> failed) {
    if (remaining == 0) {
      return true;
    }
    Memo<S> key = new Memo<>(remaining, state);
    if (failed.contains(key)) {
      return false;
    }
    for (int i = 0; i < calls.size(); i++) {
      if ((remaining & (1L << i)) == 0 || !isMinimal(calls, remaining, i)) {
        continue;
      }
      Call c = calls.get(i);
      Optional<S> next = model.step(state, c.op(), c.result());
      if (next.isPresent() && search(calls, model, remaining & ~(1L << i), next.get(), failed)) {
        return true;
      }
    }
    failed.add(key);
    return false;
  }

  /** A call may go first if no other remaining call returned before it was invoked. */
  private static boolean isMinimal(List<Call> calls, long remaining, int i) {
    for (int j = 0; j < calls.size(); j++) {
      if (j != i
          && (remaining & (1L << j)) != 0
          && calls.get(j).respond() < calls.get(i).invoke()) {
        return false;
      }
    }
    return true;
  }

  /** Key for the failure memo: the set of calls left and the model state they start from. */
  private record Memo<S>(long remaining, S state) {}

  /**
   * Runs many short random histories against a structure and checks each one.
   *
   * @param histories how many histories to run (the spec asks for at least 2,000)
   * @param threads threads per history (at most 4)
   * @param callsPerThread calls per thread (at most 5)
   * @param label names the random stream, so a failure can be replayed with {@code -Dhandbook.seed}
   * @param structure creates a fresh structure; the function it returns performs one operation
   * @param nextOp picks a random operation
   * @param model the sequential specification
   * @param <S> the model's state type
   * @throws AssertionError printing the failing history, if any history is not linearizable
   */
  public static <S> void stress(
      int histories,
      int threads,
      int callsPerThread,
      String label,
      Supplier<Function<Object, Object>> structure,
      Function<Random, Object> nextOp,
      Model<S> model) {
    if (threads > 4 || callsPerThread > 5) {
      throw new IllegalArgumentException("keep histories small: at most 4 threads x 5 calls");
    }
    Random seeds = Config.random(label);
    for (int h = 0; h < histories; h++) {
      long seed = seeds.nextLong(); // per-history seed; the base seed is what a replay needs
      History history = new History(threads);
      Function<Object, Object> object = structure.get();
      Workers.run(
          threads,
          Duration.ofSeconds(30),
          id -> {
            Random random = Config.random(seed, id);
            for (int c = 0; c < callsPerThread; c++) {
              Object op = nextOp.apply(random);
              history.record(id, op, () -> object.apply(op));
            }
          });
      if (!isLinearizable(history.calls(), model)) {
        throw new AssertionError(
            "history "
                + h
                + " of '"
                + label
                + "' is not linearizable (replay with -Dhandbook.seed="
                + Config.seed()
                + "):\n"
                + show(history));
      }
    }
  }

  /** Formats a history one call per line, for the failure message. */
  private static String show(History history) {
    StringBuilder sb = new StringBuilder();
    for (Call c : history.calls()) {
      sb.append(
          String.format(
              "  t%d [%d..%d] %s -> %s%n",
              c.thread(), c.invoke(), c.respond(), c.op(), c.result()));
    }
    return sb.toString();
  }
}
