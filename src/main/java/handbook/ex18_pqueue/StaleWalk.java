package handbook.ex18_pqueue;

import handbook.common.History;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The scenario that shows the queue is not linearizable, shared by {@link Demo} and the tests.
 *
 * <p>Setup: the queue holds {@code 3}. Two removers start and both freeze at {@code pq.duringWalk}
 * holding the entry for 3. While they are frozen, one thread adds 1 and then 9 (the add of 1
 * finishes before the add of 9 starts). Then both are released. One wins the claim on 3 and returns
 * it; the other loses, walks on past 3, finds 9 (ahead of the walk) but never 1 (behind it), and
 * returns 9, while 1 stays in the queue.
 *
 * <p>Why no sequential order explains it: returning 9 means 1 was not yet added at that call's
 * point; but 9 only exists after add(1) completed, so 1 was already there. A walker reads forward
 * only, so what it sees is not a snapshot of any one instant.
 */
final class StaleWalk {
  private StaleWalk() {}

  /**
   * An add call in the recorded history.
   *
   * @param value the value added
   */
  record Add(int value) {}

  /** A removeMin call in the recorded history. */
  record RemoveMin() {}

  /**
   * What happened.
   *
   * @param results the two removers' results (3 and 9, in either order)
   * @param left what the queue still held at the end
   * @param linearizable whether {@link LinChecker} found a legal sequential order
   */
  record Outcome(List<Integer> results, List<Integer> left, boolean linearizable) {}

  /** The sequential priority queue: the state is the sorted list of values (value = priority). */
  static final LinChecker.Model<List<Integer>> MODEL =
      new LinChecker.Model<>() {
        @Override
        public List<Integer> init() {
          return List.of();
        }

        @Override
        public Optional<List<Integer>> step(List<Integer> state, Object op, Object result) {
          List<Integer> next = new ArrayList<>(state);
          if (op instanceof Add add) {
            next.add(add.value());
            Collections.sort(next);
            return Optional.of(List.copyOf(next));
          }
          if (next.isEmpty()) {
            return result == null ? Optional.of(state) : Optional.empty();
          }
          Integer min = next.removeFirst();
          return min.equals(result) ? Optional.of(List.copyOf(next)) : Optional.empty();
        }
      };

  /**
   * Runs the scenario once.
   *
   * @return the outcome
   * @throws InterruptedException if interrupted while waiting
   * @throws AssertionError if a thread fails, does not freeze, or does not finish in time
   */
  static Outcome run() throws InterruptedException {
    var gate = new StallTest.Gate("pq.duringWalk", 2);
    var queue = new SkipListPriorityQueue<Integer>(gate);
    var history = new History(3);
    // The setup add is recorded too: without it the model starts empty and rejects any removeMin
    // that returns 3, so the history would be "not linearizable" whatever the walkers did.
    history.record(
        2,
        new Add(3),
        () -> {
          queue.add(3, 3);
          return null;
        });
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Integer[] results = new Integer[2];
    Thread[] removers = new Thread[2];
    for (int i = 0; i < 2; i++) {
      int id = i;
      removers[i] =
          new Thread(
              () -> {
                try {
                  results[id] = (Integer) history.record(id, new RemoveMin(), queue::removeMin);
                } catch (Throwable e) {
                  failure.compareAndSet(null, e);
                }
              },
              "remover-" + i);
      removers[i].setDaemon(true);
      removers[i].start();
    }
    try {
      if (!gate.awaitFrozen(Duration.ofSeconds(5))) {
        throw new AssertionError("both removers must reach the walk", failure.get());
      }
      // Both walkers now hold the entry for 3. Add behind them, then ahead of them, in order.
      history.record(
          2,
          new Add(1),
          () -> {
            queue.add(1, 1);
            return null;
          });
      history.record(
          2,
          new Add(9),
          () -> {
            queue.add(9, 9);
            return null;
          });
    } finally {
      gate.release();
    }
    for (Thread remover : removers) {
      remover.join(Duration.ofSeconds(5));
      if (remover.isAlive()) {
        throw new AssertionError("a remover did not finish");
      }
    }
    if (failure.get() != null) {
      throw new AssertionError("a remover failed: " + failure.get(), failure.get());
    }
    List<Integer> got = new ArrayList<>(List.of(results[0], results[1]));
    Collections.sort(got);
    return new Outcome(got, queue.unclaimed(), LinChecker.isLinearizable(history.calls(), MODEL));
  }
}
