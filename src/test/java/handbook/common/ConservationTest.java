package handbook.common;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class ConservationTest {
  @Test
  void balancedBooksPass() {
    Conservation<Integer> c = new Conservation<>();
    c.in(1);
    c.in(2);
    c.in(3);
    c.out(1);
    c.check(List.of(2, 3));
  }

  @Test
  void lostItemIsReported() {
    Conservation<Integer> c = new Conservation<>();
    c.in(1);
    c.in(2);
    c.out(1);
    assertThrows(AssertionError.class, () -> c.check(List.of()));
  }

  @Test
  void duplicatedItemIsReported() {
    Conservation<Integer> c = new Conservation<>();
    c.in(1);
    c.out(1);
    c.out(1);
    assertThrows(AssertionError.class, () -> c.check(List.of()));
  }

  @Test
  void itemBothRemovedAndLeftIsReported() {
    Conservation<Integer> c = new Conservation<>();
    c.in(1);
    c.out(1);
    assertThrows(AssertionError.class, () -> c.check(List.of(1)));
  }
}
