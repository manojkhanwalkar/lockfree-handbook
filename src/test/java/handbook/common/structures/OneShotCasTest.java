package handbook.common.structures;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.History;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.junit.jupiter.api.Test;

class OneShotCasTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(20);

  @Test
  void firstProposalWinsAndLaterOnesSeeIt() {
    OneShotCas<String> cell = new OneShotCas<>();
    assertNull(cell.get(), "undecided cell must read null");
    assertEquals("a", cell.decide("a"));
    assertEquals("a", cell.decide("b"), "a late proposal must get the first decision");
    assertEquals("a", cell.get());
  }

  @Test
  void winnerGetsItsOwnInstance() {
    Object mine = new Object();
    assertSame(mine, new OneShotCas<Object>().decide(mine));
  }

  @Test
  void rejectsNullProposalAndNullHook() {
    OneShotCas<String> cell = new OneShotCas<>();
    assertThrows(NullPointerException.class, () -> cell.decide(null));
    assertNull(cell.get(), "a rejected null must not decide the cell");
    assertThrows(NullPointerException.class, () -> new OneShotCas<String>(null));
  }

  @Test
  void hookSeesBothPointsInOrder() {
    List<String> seen = new ArrayList<>();
    OneShotCas<String> cell = new OneShotCas<>(seen::add);
    cell.decide("a");
    assertEquals(List.of("oneshot.beforeDecide", "oneshot.afterDecide"), seen);
  }

  @Test
  @SuppressWarnings("unchecked")
  void decisionIsVisibleAtAfterDecideForTheWinner() {
    List<Object> atAfter = new ArrayList<>();
    OneShotCas<String>[] holder = new OneShotCas[1];
    holder[0] =
        new OneShotCas<>(point -> {
          if (point.equals("oneshot.afterDecide")) {
            atAfter.add(holder[0].get());
          }
        });
    holder[0].decide("a");
    assertEquals(List.of("a"), atAfter, "the CAS must already have happened at afterDecide");
  }

  @Test
  void racersAgreeAndTheDecisionIsSomeonesProposal() {
    int n = 6;
    for (int round = 0; round < 2000; round++) {
      OneShotCas<Integer> cell = new OneShotCas<>();
      AtomicReferenceArray<Integer> results = new AtomicReferenceArray<>(n);
      Workers.run(n, TIMEOUT, id -> results.set(id, cell.decide(id)));
      Integer decided = cell.get();
      assertTrue(decided != null && decided >= 0 && decided < n, "validity: " + decided);
      for (int i = 0; i < n; i++) {
        assertEquals(decided, results.get(i), "agreement: thread " + i + " round " + round);
      }
    }
  }

  @Test
  void frozenThreadBeforeItsCasDoesNotBlockOthers() {
    StallTest.Gate gate = new StallTest.Gate("oneshot.beforeDecide", 1);
    OneShotCas<Integer> cell = new OneShotCas<>(gate);
    AtomicReferenceArray<Integer> results = new AtomicReferenceArray<>(4);
    boolean others =
        StallTest.othersFinish(
            gate,
            1,
            id -> results.set(id, cell.decide(id)),
            3,
            id -> results.set(id, cell.decide(id)),
            Duration.ofSeconds(10));
    assertTrue(others, "other threads must finish while one is frozen before its CAS");
    // The frozen thread was released by othersFinish and decided after the others.
    Integer decided = cell.get();
    assertTrue(decided != null && decided >= 1, "frozen thread must not have won: " + decided);
    for (int i = 0; i < 4; i++) {
      assertEquals(decided, results.get(i), "agreement incl. the released thread " + i);
    }
  }

  /** Sequential model: undecided (null) or decided; decide returns the decision. */
  private record Model1() implements LinChecker.Model<Optional<Integer>> {
    @Override
    public Optional<Integer> init() {
      return Optional.empty();
    }

    @Override
    public Optional<Optional<Integer>> step(Optional<Integer> state, Object op, Object result) {
      if (op instanceof Integer proposal) {
        Optional<Integer> next = state.isPresent() ? state : Optional.of(proposal);
        return result.equals(next.get()) ? Optional.of(next) : Optional.empty();
      }
      // get(): null before the decision, the decision after.
      return Optional.of(state).filter(s -> s.map(v -> v.equals(result)).orElse(result == null));
    }
  }

  @Test
  void concurrentHistoriesAreLinearizable() {
    for (int round = 0; round < 300; round++) {
      OneShotCas<Integer> cell = new OneShotCas<>();
      History history = new History(3);
      Workers.run(
          3,
          TIMEOUT,
          id -> {
            history.record(id, "get", cell::get);
            history.record(id, Integer.valueOf(id + 10), () -> cell.decide(id + 10));
            history.record(id, "get", cell::get);
          });
      assertTrue(
          LinChecker.isLinearizable(history.calls(), new Model1()),
          "history not linearizable in round " + round);
    }
  }
}
