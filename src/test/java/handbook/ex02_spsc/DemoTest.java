package handbook.ex02_spsc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.structures.SpscRing;
import handbook.common.structures.SpscRing.Ordering;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Runs the demo's scenarios once; {@code main} exits non-zero only when this returns false. */
class DemoTest {
  @Test
  void demoPasses() {
    assertTrue(Demo.run());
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
  void offerAcceptedIsTrueForTheOwningThreadOnly() {
    SpscRing<Integer> ring = new SpscRing<>(8, Ordering.VOLATILE, true);
    assertTrue(Demo.offerAccepted(ring), "first caller becomes the producer");
  }
}
