package handbook.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.History.Call;
import java.util.List;
import org.junit.jupiter.api.Test;

class HistoryTest {
  @Test
  void recordsTicksInRealTimeOrderAndReturnsTheResult() {
    History h = new History(2);
    assertEquals(7, h.<Integer>record(0, "a", () -> 7));
    h.record(1, "b", () -> "x");
    List<Call> calls = h.calls();
    assertEquals(2, calls.size());
    Call first = calls.get(0);
    Call second = calls.get(1);
    assertTrue(first.invoke() < first.respond());
    assertTrue(first.respond() < second.invoke(), "sequential calls must not overlap");
    assertEquals("a", first.op());
    assertEquals(7, first.result());
  }

  @Test
  void callsOnDifferentThreadsAreMergedByInvocationTick() {
    History h = new History(2);
    Workers.run(2, java.time.Duration.ofSeconds(5), id -> h.record(id, "op" + id, () -> id));
    assertEquals(2, h.calls().size());
    assertTrue(h.calls().get(0).invoke() < h.calls().get(1).invoke());
  }
}
