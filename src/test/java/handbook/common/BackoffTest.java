package handbook.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class BackoffTest {
  @Test
  void limitDoublesUpToTheCapAndResets() {
    Backoff b = new Backoff(2, 8);
    assertEquals(2, b.limit());
    b.backoff();
    assertEquals(4, b.limit());
    b.backoff();
    assertEquals(8, b.limit());
    b.backoff(); // at the cap: parks briefly, limit stays
    assertEquals(8, b.limit());
    b.reset();
    assertEquals(2, b.limit());
  }

  @Test
  void defaultsAndValidation() {
    assertEquals(16, new Backoff().limit());
    assertThrows(IllegalArgumentException.class, () -> new Backoff(0, 4));
    assertThrows(IllegalArgumentException.class, () -> new Backoff(8, 4));
  }

  @Test
  void doublingLargeLimitStopsAtTheCapInsteadOfOverflowing() {
    // Checked on the step itself: a real backoff() at this limit would spin for seconds first.
    assertEquals(Integer.MAX_VALUE, Backoff.next((1 << 30) + 1, Integer.MAX_VALUE));
    assertEquals(8, Backoff.next(4, 8));
  }
}
