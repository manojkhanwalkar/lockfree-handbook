package handbook.ex05_consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.ex05_consensus.InterleavingExplorer.Result;
import handbook.ex05_consensus.InterleavingExplorer.Step;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class InterleavingExplorerTest {
  /** A state that only records the order in which steps ran. */
  private static List<Step<List<String>>> steps(String thread, int count) {
    List<Step<List<String>>> list = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      String name = thread + i;
      list.add(new Step<>(name, log -> log.add(name)));
    }
    return list;
  }

  @Test
  void scheduleCountIsTheBinomialCoefficient() {
    assertEquals(1, InterleavingExplorer.scheduleCount(0, 0));
    assertEquals(1, InterleavingExplorer.scheduleCount(0, 5));
    assertEquals(6, InterleavingExplorer.scheduleCount(2, 2));
    assertEquals(20, InterleavingExplorer.scheduleCount(3, 3));
    assertEquals(70, InterleavingExplorer.scheduleCount(4, 4));
    assertEquals(
        InterleavingExplorer.scheduleCount(5, 2), InterleavingExplorer.scheduleCount(2, 5));
    assertEquals(Long.MAX_VALUE, InterleavingExplorer.scheduleCount(200, 200));
    assertThrows(IllegalArgumentException.class, () -> InterleavingExplorer.scheduleCount(-1, 2));
    assertThrows(IllegalArgumentException.class, () -> InterleavingExplorer.scheduleCount(2, -1));
  }

  @Test
  void runsEveryDistinctInterleavingOnceAndKeepsEachThreadsOrder() {
    Set<String> seen = new HashSet<>();
    // The property is evaluated once per schedule on that schedule's own fresh state.
    Result result =
        InterleavingExplorer.explore(
            ArrayList::new,
            steps("a", 3),
            steps("b", 2),
            log -> {
              assertTrue(log.indexOf("a0") < log.indexOf("a1"), "thread a out of order: " + log);
              assertTrue(log.indexOf("a1") < log.indexOf("a2"), "thread a out of order: " + log);
              assertTrue(log.indexOf("b0") < log.indexOf("b1"), "thread b out of order: " + log);
              assertEquals(5, log.size());
              seen.add(String.join("", log));
              return true;
            });
    assertEquals(10, result.total());
    assertEquals(10, seen.size(), "every schedule must be different");
    assertTrue(result.holdsForAll());
    assertTrue(result.firstViolation().isEmpty());
    assertTrue(result.trace().isEmpty());
    assertEquals("", result.finalState());
  }

  @Test
  void reportsTheFirstViolatingScheduleWithItsTrace() {
    // Property: b0 must run before a0. It fails for exactly the schedules with a0 first.
    Result result =
        InterleavingExplorer.explore(
            ArrayList::new, steps("a", 1), steps("b", 1), log -> log.indexOf("b0") == 0);
    assertEquals(2, result.total());
    assertEquals(1, result.violations());
    assertFalse(result.holdsForAll());
    assertEquals(List.of(0, 1), result.firstViolation());
    assertEquals(List.of("T0: a0", "T1: b0"), result.trace());
    assertEquals("[a0, b0]", result.finalState());
  }

  @Test
  void countsEveryViolationNotJustTheFirst() {
    Result result =
        InterleavingExplorer.explore(ArrayList::new, steps("a", 2), steps("b", 2), log -> false);
    assertEquals(6, result.total());
    assertEquals(6, result.violations());
    assertEquals(List.of(0, 0, 1, 1), result.firstViolation());
  }

  @Test
  void threadWithNoStepsHasOnlyOneSchedule() {
    Result result =
        InterleavingExplorer.explore(ArrayList::new, steps("a", 3), List.of(), log -> true);
    assertEquals(1, result.total());
    Result both = InterleavingExplorer.explore(ArrayList::new, List.of(), List.of(), log -> true);
    assertEquals(1, both.total());
  }

  @Test
  void refusesToEnumerateAnAbsurdNumberOfSchedules() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            InterleavingExplorer.explore(
                ArrayList::new, steps("a", 20), steps("b", 20), log -> true));
  }
}
