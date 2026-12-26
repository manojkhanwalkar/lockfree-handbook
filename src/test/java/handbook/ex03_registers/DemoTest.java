package handbook.ex03_registers;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Runs the demo's scenarios once; {@code main} exits non-zero only when this returns false. */
class DemoTest {
  @Test
  void demoPassesWithinTheTimeLimit() {
    assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(60), Demo::run));
  }

  @Test
  void failedCheckIsReportedAsFalseNotAnExit() {
    assertFalse(Demo.guarded(() -> Demo.check(false, "boom")));
    assertTrue(Demo.guarded(() -> Demo.check(true, "fine")));
    assertThrows(AssertionError.class, () -> Demo.check(false, "boom"));
  }

  @Test
  void finishExitsWithOneOnlyOnFailure() {
    List<Integer> codes = new ArrayList<>();
    Demo.finish(true, codes::add);
    assertEquals(List.of(), codes);
    Demo.finish(false, codes::add);
    assertEquals(List.of(1), codes);
  }

  @Test
  void probeReportsWhatEachReaderSawMidWrite() {
    assertArrayEquals(new int[] {1, 0}, Demo.probe(hook -> new BrokenMrswRegister<>(2, 0, hook)));
    assertArrayEquals(new int[] {1, 1}, Demo.probe(hook -> new MrswRegister<>(2, 0, hook, true)));
  }
}
