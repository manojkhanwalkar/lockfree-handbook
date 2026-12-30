package handbook.common;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.History.Call;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

class LinCheckerTest {
  record Enq(int value) {}

  record Deq() {}

  /** A FIFO queue as a sequential model: the state is the list of queued values. */
  static final LinChecker.Model<List<Integer>> QUEUE =
      new LinChecker.Model<>() {
        @Override
        public List<Integer> init() {
          return List.of();
        }

        @Override
        public Optional<List<Integer>> step(List<Integer> state, Object op, Object result) {
          if (op instanceof Enq e) {
            List<Integer> next = new ArrayList<>(state);
            next.add(e.value());
            return Optional.of(next);
          }
          if (state.isEmpty()) {
            return result == null ? Optional.of(state) : Optional.empty();
          }
          if (!state.get(0).equals(result)) {
            return Optional.empty();
          }
          return Optional.of(List.copyOf(state.subList(1, state.size())));
        }
      };

  private static Call call(int thread, Object op, Object result, long invoke, long respond) {
    return new Call(thread, op, result, invoke, respond);
  }

  @Test
  void emptyHistoryIsLinearizable() {
    assertTrue(LinChecker.isLinearizable(List.of(), QUEUE));
  }

  @Test
  void sequentialLegalHistoryIsAccepted() {
    List<Call> h =
        List.of(
            call(0, new Enq(1), null, 1, 2),
            call(0, new Enq(2), null, 3, 4),
            call(0, new Deq(), 1, 5, 6));
    assertTrue(LinChecker.isLinearizable(h, QUEUE));
  }

  @Test
  void overlappingCallsMayTakeEitherOrder() {
    // Enq(1) and Enq(2) overlap, so a later Deq may legally return either of them first.
    List<Call> h =
        List.of(
            call(0, new Enq(1), null, 1, 4),
            call(1, new Enq(2), null, 2, 3),
            call(0, new Deq(), 2, 5, 6));
    assertTrue(LinChecker.isLinearizable(h, QUEUE));
  }

  @Test
  void illegalHistoryOutOfOrderDequeueIsRejected() {
    // Enq(1) finished before Enq(2) started, so FIFO forces Deq to return 1, not 2.
    List<Call> h =
        List.of(
            call(0, new Enq(1), null, 1, 2),
            call(0, new Enq(2), null, 3, 4),
            call(1, new Deq(), 2, 5, 6));
    assertFalse(LinChecker.isLinearizable(h, QUEUE));
  }

  @Test
  void illegalHistoryDequeueOfNeverEnqueuedValueIsRejected() {
    List<Call> h = List.of(call(0, new Enq(1), null, 1, 2), call(1, new Deq(), 7, 3, 4));
    assertFalse(LinChecker.isLinearizable(h, QUEUE));
  }

  @Test
  void rejectsHistoriesTooLongToSearch() {
    List<Call> h = new ArrayList<>();
    for (int i = 0; i < 63; i++) {
      h.add(call(0, new Deq(), null, 2L * i, 2L * i + 1));
    }
    assertThrows(IllegalArgumentException.class, () -> LinChecker.isLinearizable(h, QUEUE));
  }

  /** The reference queue may block: it is the harness's own correct object. */
  private static Object lockedQueue(Deque<Integer> q, Object op) {
    synchronized (q) {
      if (op instanceof Enq e) {
        q.addLast(e.value());
        return null;
      }
      return q.pollFirst();
    }
  }

  private static Object nextOp(Random r) {
    return r.nextBoolean() ? new Enq(r.nextInt(100)) : new Deq();
  }

  @Test
  void correctQueuePassesTwoThousandRandomHistories() {
    LinChecker.stress(
        2_000,
        4,
        5,
        "lin.correct",
        () -> {
          Deque<Integer> q = new ArrayDeque<>();
          return op -> lockedQueue(q, op);
        },
        LinCheckerTest::nextOp,
        QUEUE);
  }

  @Test
  void brokenQueueThatActsLikeStackIsCaught() {
    assertThrows(
        AssertionError.class,
        () ->
            LinChecker.stress(
                2_000,
                4,
                5,
                "lin.broken",
                () -> {
                  Deque<Integer> q = new ArrayDeque<>();
                  return op -> {
                    synchronized (q) {
                      if (op instanceof Enq e) {
                        q.addLast(e.value());
                        return null;
                      }
                      return q.pollLast(); // wrong end: LIFO
                    }
                  };
                },
                LinCheckerTest::nextOp,
                QUEUE));
  }

  @Test
  void stressRejectsOversizedHistories() {
    assertThrows(
        IllegalArgumentException.class,
        () -> LinChecker.stress(1, 5, 5, "x", () -> op -> null, LinCheckerTest::nextOp, QUEUE));
  }

  @Test
  void stressMixesTheFirstOperationsOfTheThreads() {
    // Four threads that all begin with the same kind of call never test an enqueue racing a dequeue
    // on a fresh structure. Independent streams make all four alike in about 1 history in 8.
    List<Map<Thread, Boolean>> firstOps = new ArrayList<>();
    LinChecker.stress(
        400,
        4,
        5,
        "lin.first",
        () -> {
          Map<Thread, Boolean> firstIsEnq = new ConcurrentHashMap<>();
          firstOps.add(firstIsEnq);
          return op -> firstIsEnq.putIfAbsent(Thread.currentThread(), op instanceof Enq);
        },
        LinCheckerTest::nextOp,
        ANYTHING);
    long alike = firstOps.stream().filter(m -> new HashSet<>(m.values()).size() == 1).count();
    assertTrue(alike < 200, alike + " of 400 histories began with four calls of one kind");
  }

  /** A model that allows every result. */
  private static final LinChecker.Model<Integer> ANYTHING =
      new LinChecker.Model<>() {
        @Override
        public Integer init() {
          return 0;
        }

        @Override
        public Optional<Integer> step(Integer state, Object op, Object result) {
          return Optional.of(state);
        }
      };
}
