package handbook.ex05_consensus;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Runs every interleaving of a two-thread protocol written as explicit steps, on one thread, and
 * reports the schedules after which a property fails.
 *
 * <p>A protocol is two lists of {@link Step}s over one shared state object. Each thread's steps run
 * in list order, but the explorer chooses, for every position, which thread goes next: with {@code
 * a} steps in one thread and {@code b} in the other that is every one of the {@code (a+b)! / (a!
 * b!)} merges. For each merge it builds a fresh state, runs the steps and tests the property.
 *
 * <p><b>Convention, not enforced:</b> the explorer is only as faithful as the steps. Each step
 * should do at most one access to shared state (one read, one write, or one atomic
 * read-modify-write), because that is the granularity the schedules interleave at. A step that did
 * two shared accesses would hide interleavings between them.
 *
 * <p><b>What a result means.</b> A violation is a real counterexample: this schedule, on this
 * protocol, with these inputs, breaks the property. "No violation" only means that this protocol
 * with these inputs has no bad schedule. It says nothing about other protocols; the general claim
 * that no read/write protocol can solve two-thread consensus is a theorem (Loui and Abu-Amara 1987;
 * Herlihy 1991; Fischer, Lynch and Paterson 1985 is the message-passing analogue) which this code
 * illustrates but does not prove.
 *
 * <p>This is a single-threaded tool: no atomics, no locks, and no progress guarantee to state. The
 * guide is {@code docs/ex05_consensus.md}.
 */
public final class InterleavingExplorer {
  /**
   * Refuse to enumerate more schedules than this, so a mistake in step counts fails fast instead of
   * running for hours.
   */
  static final long MAX_SCHEDULES = 2_000_000;

  private InterleavingExplorer() {}

  /**
   * One atomic step of one thread.
   *
   * @param label a readable description, shown in traces
   * @param action what the step does to the state
   * @param <S> the state type
   */
  public record Step<S>(String label, Consumer<S> action) {}

  /**
   * What an exploration found.
   *
   * @param total how many interleavings were run
   * @param violations how many of them failed the property
   * @param firstViolation the thread ids in run order of the first failing schedule, or an empty
   *     list
   * @param trace the labels of that schedule's steps, in run order, each prefixed {@code T0} or
   *     {@code T1}; empty if none failed
   * @param finalState the state's {@code toString()} after that schedule, or an empty string
   */
  public record Result(
      long total,
      long violations,
      List<Integer> firstViolation,
      List<String> trace,
      String finalState) {

    /**
     * Returns true if every interleaving satisfied the property.
     *
     * @return true if {@code violations} is 0
     */
    public boolean holdsForAll() {
      return violations == 0;
    }
  }

  /**
   * Returns how many interleavings two threads with {@code a} and {@code b} steps have, that is the
   * binomial coefficient {@code C(a + b, a)}.
   *
   * @param a steps of thread 0
   * @param b steps of thread 1
   * @return the number of schedules, saturating at {@code Long.MAX_VALUE}
   * @throws IllegalArgumentException if either count is negative
   */
  public static long scheduleCount(int a, int b) {
    if (a < 0 || b < 0) {
      throw new IllegalArgumentException("step counts must not be negative");
    }
    long result = 1;
    int smaller = Math.min(a, b);
    for (int i = 1; i <= smaller; i++) {
      // result * (a + b - smaller + i) / i is always an exact integer at every step.
      long factor = (long) a + b - smaller + i;
      if (result > Long.MAX_VALUE / factor) {
        return Long.MAX_VALUE;
      }
      result = result * factor / i;
    }
    return result;
  }

  /**
   * Runs every interleaving of the two step lists.
   *
   * @param init makes a fresh state for each schedule; steps mutate it
   * @param thread0 thread 0's steps, in program order
   * @param thread1 thread 1's steps, in program order
   * @param property tested on the state after all steps of a schedule have run; true means good
   * @param <S> the state type
   * @return the counts and the first failing schedule, if any
   * @throws IllegalArgumentException if there would be more than {@link #MAX_SCHEDULES}
   */
  public static <S> Result explore(
      Supplier<S> init, List<Step<S>> thread0, List<Step<S>> thread1, Predicate<S> property) {
    if (scheduleCount(thread0.size(), thread1.size()) > MAX_SCHEDULES) {
      throw new IllegalArgumentException("too many interleavings to enumerate");
    }
    int length = thread0.size() + thread1.size();
    var run = new Run<S>(init, List.of(thread0, thread1), property, new int[length]);
    run.extend(0, 0, 0);
    return new Result(run.total, run.violations, run.firstBad, run.firstTrace, run.firstState);
  }

  /** The mutable bookkeeping of one exploration, kept out of the public signature. */
  private static final class Run<S> {
    private final Supplier<S> init;
    private final List<List<Step<S>>> threads;
    private final Predicate<S> property;
    private final int[] schedule;
    long total;
    long violations;
    List<Integer> firstBad = List.of();
    List<String> firstTrace = List.of();
    String firstState = "";

    Run(Supplier<S> init, List<List<Step<S>>> threads, Predicate<S> property, int[] schedule) {
      this.init = init;
      this.threads = threads;
      this.property = property;
      this.schedule = schedule;
    }

    /**
     * Builds schedules one position at a time: at each position either thread 0 or thread 1 takes
     * its next step, as long as it has one left. {@code done0} and {@code done1} are the steps each
     * thread has already taken in the prefix chosen so far.
     */
    void extend(int position, int done0, int done1) {
      if (position == schedule.length) {
        runSchedule();
        return;
      }
      if (done0 < threads.get(0).size()) {
        schedule[position] = 0;
        extend(position + 1, done0 + 1, done1);
      }
      if (done1 < threads.get(1).size()) {
        schedule[position] = 1;
        extend(position + 1, done0, done1 + 1);
      }
    }

    /** Runs the finished schedule on a fresh state and records the outcome. */
    private void runSchedule() {
      S state = init.get();
      int[] taken = new int[2];
      List<String> trace = new ArrayList<>();
      for (int thread : schedule) {
        Step<S> step = threads.get(thread).get(taken[thread]++);
        step.action().accept(state);
        trace.add("T" + thread + ": " + step.label());
      }
      total++;
      if (!property.test(state)) {
        violations++;
        if (firstBad.isEmpty()) {
          List<Integer> copy = new ArrayList<>();
          for (int thread : schedule) {
            copy.add(thread);
          }
          firstBad = List.copyOf(copy);
          firstTrace = List.copyOf(trace);
          firstState = String.valueOf(state);
        }
      }
    }
  }
}
