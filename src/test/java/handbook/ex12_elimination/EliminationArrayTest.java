package handbook.ex12_elimination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import handbook.common.Hook;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class EliminationArrayTest {
  @Test
  void widthMustBePositive() {
    assertThrows(IllegalArgumentException.class, () -> new EliminationArray<Object>(0, Hook.NONE));
    assertEquals(3, new EliminationArray<Object>(3, Hook.NONE).width());
  }

  @Test
  void loneVisitorTimesOut() {
    var array = new EliminationArray<Object>(2, Hook.NONE);
    assertNull(array.visit(new Object(), 1_000_000));
  }

  @Test
  void twoVisitorsOnOneSlotArrayMeet() {
    var array = new EliminationArray<Object>(1, Hook.NONE);
    Object a = new Object();
    Object b = new Object();
    var first =
        new ForcedCollision.Task(
            "first", () -> assertSame(b, array.visit(a, Duration.ofSeconds(5).toNanos())));
    // The second visitor retries until it finds the first one waiting (bounded by its own wait).
    Object got = null;
    long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (got == null && System.nanoTime() - end < 0) {
      got = array.visit(b, 1_000_000);
    }
    assertSame(a, got);
    first.await(Duration.ofSeconds(5));
  }

  /** A waiter sits in every slot; visits must find waiters in all of them. */
  @Test
  void visitsReachEverySlot() {
    int width = 4;
    var array = new EliminationArray<int[]>(width, Hook.NONE);
    var stop = new AtomicBoolean();
    var waiters = new ArrayList<ForcedCollision.Task>();
    for (int i = 0; i < width; i++) {
      int slot = i;
      waiters.add(
          new ForcedCollision.Task(
              "waiter" + i,
              () -> {
                while (!stop.get()) {
                  array.slot(slot).exchange(new int[] {slot}, 1_000_000);
                }
              }));
    }
    Set<Integer> reached = new HashSet<>();
    long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    try {
      while (reached.size() < width && System.nanoTime() - end < 0) {
        int[] got = array.visit(new int[] {-1}, 100_000);
        if (got != null) {
          reached.add(got[0]);
        }
      }
    } finally {
      stop.set(true);
    }
    for (var waiter : waiters) {
      waiter.await(Duration.ofSeconds(5));
    }
    assertEquals(width, reached.size(), "visits should reach every slot");
  }
}
