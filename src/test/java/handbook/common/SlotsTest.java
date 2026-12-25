package handbook.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

class SlotsTest {
  @Test
  void registersLowestFreeSlotFirst() {
    Slots slots = new Slots(3);
    assertEquals(0, slots.register());
    assertEquals(1, slots.register());
    slots.close(0);
    assertEquals(0, slots.register());
    assertEquals(3, slots.capacity());
  }

  @Test
  void rejectsRegistrationWhenFullAndDoubleClose() {
    Slots slots = new Slots(1);
    slots.register();
    assertThrows(IllegalStateException.class, slots::register);
    slots.close(0);
    assertThrows(IllegalStateException.class, () -> slots.close(0));
  }

  @Test
  void rejectsNonPositiveCapacity() {
    assertThrows(IllegalArgumentException.class, () -> new Slots(0));
  }

  @Test
  void racingThreadsNeverShareOneSlot() {
    int n = 8;
    Slots slots = new Slots(n);
    Set<Integer> seen = ConcurrentHashMap.newKeySet();
    Workers.run(
        n,
        Duration.ofSeconds(10),
        id -> {
          if (!seen.add(slots.register())) {
            throw new IllegalStateException("duplicate slot");
          }
        });
    assertEquals(n, seen.size());
  }
}
