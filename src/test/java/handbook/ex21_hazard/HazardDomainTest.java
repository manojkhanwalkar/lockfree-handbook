package handbook.ex21_hazard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Hook;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Tests the domain on its own, with plain {@code Object} nodes and a recording recycler. */
class HazardDomainTest {
  private final List<Object> recycled = new ArrayList<>();

  private HazardDomain<Object> domain(int threads, int slots) {
    return new HazardDomain<>(threads, slots, (me, node) -> recycled.add(node), Hook.NONE);
  }

  @Test
  void thresholdIsTwiceTheNumberOfHazardSlots() {
    assertEquals(2, domain(1, 1).scanThreshold());
    assertEquals(12, domain(3, 2).scanThreshold());
    assertEquals(3, domain(3, 2).threads());
  }

  @Test
  void badArgumentsAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> domain(0, 1));
    assertThrows(IllegalArgumentException.class, () -> domain(1, 0));
    assertThrows(NullPointerException.class, () -> new HazardDomain<>(1, 1, null, Hook.NONE));
    assertThrows(NullPointerException.class, () -> new HazardDomain<>(1, 1, (m, n) -> {}, null));
    HazardDomain<Object> d = domain(2, 1);
    var source = new AtomicReference<>();
    assertThrows(IllegalArgumentException.class, () -> d.protect(2, 0, source));
    assertThrows(IllegalArgumentException.class, () -> d.protect(0, 1, source));
    assertThrows(IllegalArgumentException.class, () -> d.clear(-1, 0));
    assertThrows(NullPointerException.class, () -> d.retire(0, null));
  }

  @Test
  void everyIdTakingMethodChecksTheThreadId() {
    HazardDomain<Object> d = domain(2, 1);
    for (int bad : new int[] {2, -1}) {
      assertThrows(IllegalArgumentException.class, () -> d.retire(bad, new Object()));
      assertThrows(IllegalArgumentException.class, () -> d.retired(bad));
      assertThrows(IllegalArgumentException.class, () -> d.maxRetired(bad));
      assertThrows(IllegalArgumentException.class, () -> d.scans(bad));
    }
    var stack = new HazardStack(2);
    assertThrows(IllegalArgumentException.class, () -> stack.push(2, 1));
    assertThrows(IllegalArgumentException.class, () -> stack.push(-1, 1));
  }

  /** Retiring one published node over and over would write past the list into the next region. */
  @Test
  void retiringOnePublishedNodeTwiceThrowsInsteadOfOverflowingTheList() {
    HazardDomain<Object> d = domain(2, 1); // threshold 4
    Object held = new Object();
    d.protect(0, 0, new AtomicReference<>(held));
    Object other = new Object();
    d.retire(1, other);
    assertThrows(
        IllegalStateException.class,
        () -> {
          for (int i = 0; i < 40; i++) {
            d.retire(0, held);
          }
        });
    assertTrue(d.retired(0) <= d.scanThreshold());
    assertTrue(d.maxRetired(0) <= d.scanThreshold());
    assertTrue(d.holds(other), "thread 1's list was overwritten");
    assertEquals(1, d.retired(1));
  }

  @Test
  void protectReturnsTheNodeOrNullForAnEmptySource() {
    HazardDomain<Object> d = domain(1, 1);
    var source = new AtomicReference<>();
    assertNull(d.protect(0, 0, source));
    Object a = new Object();
    source.set(a);
    assertSame(a, d.protect(0, 0, source));
  }

  @Test
  void protectedNodeSurvivesScansUntilItIsCleared() {
    HazardDomain<Object> d = domain(1, 1); // threshold 2
    Object held = new Object();
    var source = new AtomicReference<>(held);
    d.protect(0, 0, source);
    source.set(null); // unlinked
    d.retire(0, held);
    d.retire(0, new Object()); // list reaches 2: scan
    assertEquals(1, recycled.size(), "only the unprotected node is recycled");
    assertFalse(recycled.contains(held), "the node held by a hazard slot was recycled");
    assertEquals(1, d.retired(0));
    assertTrue(d.holds(held));
    d.clear(0, 0);
    d.retire(0, new Object()); // 2 again: scan
    assertTrue(recycled.contains(held), "the cleared node should be recycled");
    assertFalse(d.holds(held));
    assertEquals(0, d.retired(0));
  }

  @Test
  void protectingNullClearsTheSlot() {
    HazardDomain<Object> d = domain(1, 1);
    Object a = new Object();
    var source = new AtomicReference<>(a);
    d.protect(0, 0, source);
    source.set(null);
    assertNull(d.protect(0, 0, source)); // must drop the hold on a
    d.retire(0, a);
    d.retire(0, new Object());
    assertTrue(recycled.contains(a), "protect(null) should have released the old node");
  }

  @Test
  void scanReadsTheSlotsOfEveryThread() {
    HazardDomain<Object> d = domain(3, 1); // threshold 6
    Object held = new Object();
    var source = new AtomicReference<>(held);
    d.protect(2, 0, source); // thread 2 holds it, thread 0 scans
    for (int i = 0; i < 5; i++) {
      d.retire(0, new Object());
    }
    d.retire(0, held); // sixth: scan
    assertEquals(5, recycled.size());
    assertFalse(recycled.contains(held), "a slot of another thread was ignored");
  }

  @Test
  void twoSlotsOfOneThreadAreIndependent() {
    HazardDomain<Object> d = domain(1, 2); // threshold 4
    Object a = new Object();
    Object b = new Object();
    d.protect(0, 0, new AtomicReference<>(a));
    d.protect(0, 1, new AtomicReference<>(b));
    d.retire(0, a);
    d.retire(0, b);
    d.retire(0, new Object());
    d.retire(0, new Object());
    assertEquals(2, recycled.size());
    d.clear(0, 1);
    d.retire(0, new Object());
    d.retire(0, new Object());
    assertTrue(recycled.contains(b));
    assertFalse(recycled.contains(a));
  }

  /**
   * The memory bound: all {@code H} slots hold distinct retired nodes, the most a scan can be
   * forced to keep, and a thread retires hundreds of nodes. Its list never exceeds {@code 2H}, and
   * after every scan exactly the {@code H} held nodes remain.
   */
  @Test
  void retiredListNeverExceedsTwiceTheHazardSlots() {
    int threads = 3;
    int slots = 2;
    HazardDomain<Object> d = domain(threads, slots);
    int bound = 2 * threads * slots;
    List<Object> held = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      for (int s = 0; s < slots; s++) {
        Object node = new Object();
        held.add(node);
        d.protect(t, s, new AtomicReference<>(node));
      }
    }
    for (Object node : held) {
      d.retire(0, node);
    }
    for (int i = 0; i < 500; i++) {
      d.retire(0, new Object());
      assertTrue(d.retired(0) <= bound, "retired list of " + d.retired(0) + " exceeds " + bound);
    }
    assertEquals(bound, d.maxRetired(0), "the list should reach the bound and no more");
    assertEquals(bound, d.scanThreshold());
    assertTrue(d.scans(0) > 0);
    // After a scan only the held nodes stay: the list never fills with garbage.
    assertTrue(d.retired(0) >= held.size() && d.retired(0) <= bound);
    for (Object node : held) {
      assertFalse(recycled.contains(node), "a held node was recycled");
      assertTrue(d.holds(node));
    }
    assertEquals(d.recycledTotal(), recycled.size());
    assertTrue(d.retiredTotal() <= (long) threads * bound);
  }

  @Test
  void protectRetriesWhenTheSourceChangesBetweenReadAndPublish() {
    var source = new AtomicReference<Object>();
    Object first = new Object();
    Object second = new Object();
    source.set(first);
    AtomicInteger beforePublish = new AtomicInteger();
    AtomicInteger afterProtect = new AtomicInteger();
    Hook hook =
        point -> {
          if (point.equals("hazard.beforePublish") && beforePublish.incrementAndGet() == 1) {
            source.set(second); // the pointer moves after the read, before the publish
          } else if (point.equals("hazard.afterProtect")) {
            afterProtect.incrementAndGet();
          }
        };
    HazardDomain<Object> d = new HazardDomain<>(1, 1, (me, node) -> recycled.add(node), hook);
    assertSame(second, d.protect(0, 0, source));
    assertEquals(2, beforePublish.get(), "one forced retry means two reads and publishes");
    assertEquals(1, afterProtect.get(), "afterProtect fires once, after validation");
  }

  @Test
  void brokenProtectTrustsTheFirstRead() {
    var source = new AtomicReference<Object>();
    Object first = new Object();
    source.set(first);
    Hook hook = point -> source.set(null); // the pointer moves; the broken version cannot notice
    var d = new BrokenHazardDomain<>(1, 1, (me, node) -> recycled.add(node), hook);
    assertSame(first, d.protect(0, 0, source));
    assertNull(d.protect(0, 0, new AtomicReference<>()), "an empty source still returns null");
  }

  @Test
  void scanRunsTheBeforeScanHook() {
    List<String> points = new ArrayList<>();
    HazardDomain<Object> d = new HazardDomain<>(1, 1, (me, node) -> {}, point -> points.add(point));
    d.retire(0, new Object());
    d.retire(0, new Object());
    assertEquals(List.of("hazard.beforeScan"), points);
  }
}
