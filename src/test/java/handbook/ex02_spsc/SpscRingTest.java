package handbook.ex02_spsc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.Workers;
import handbook.common.structures.SpscRing;
import handbook.common.structures.SpscRing.Ordering;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Tests for {@link SpscRing}: sequential rules first, then concurrent invariants. */
class SpscRingTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(30);

  /** A payload with plain fields: if publication were broken the consumer would see a mix. */
  private static final class Payload {
    final int value;
    final int inverse;

    Payload(int v) {
      this.value = v;
      this.inverse = ~v;
    }
  }

  @ParameterizedTest
  @EnumSource(Ordering.class)
  void itemsComeOutInOrder(Ordering ordering) {
    SpscRing<Integer> ring = new SpscRing<>(8, ordering);
    for (int i = 0; i < 5; i++) {
      assertTrue(ring.offer(i));
    }
    for (int i = 0; i < 5; i++) {
      assertEquals(i, ring.poll());
    }
    assertNull(ring.poll());
  }

  @ParameterizedTest
  @EnumSource(Ordering.class)
  void offerFailsWhenFullAndPollFailsWhenEmpty(Ordering ordering) {
    SpscRing<String> ring = new SpscRing<>(4, ordering);
    assertNull(ring.poll(), "a new ring is empty");
    for (int i = 0; i < 4; i++) {
      assertTrue(ring.offer("x" + i));
    }
    assertFalse(ring.offer("overflow"), "the fifth offer must be refused");
    assertEquals("x0", ring.poll());
    assertTrue(ring.offer("again"), "polling one item frees exactly one slot");
    assertFalse(ring.offer("overflow"));
    for (String expected : List.of("x1", "x2", "x3", "again")) {
      assertEquals(expected, ring.poll());
    }
    assertNull(ring.poll());
  }

  @ParameterizedTest
  @EnumSource(Ordering.class)
  void indicesWrapAroundTheArray(Ordering ordering) {
    SpscRing<Integer> ring = new SpscRing<>(2, ordering);
    for (int i = 0; i < 1000; i++) {
      assertTrue(ring.offer(i));
      assertEquals(i, ring.poll());
    }
    assertNull(ring.poll());
  }

  @Test
  void capacityOfOneHoldsOneItem() {
    SpscRing<Integer> ring = new SpscRing<>(1, Ordering.VOLATILE);
    assertTrue(ring.offer(7));
    assertFalse(ring.offer(8));
    assertEquals(7, ring.poll());
  }

  @Test
  void rejectsNull() {
    SpscRing<Object> ring = new SpscRing<>(2, Ordering.VOLATILE);
    assertThrows(NullPointerException.class, () -> ring.offer(null));
    assertNull(ring.poll(), "a rejected null leaves the ring empty");
  }

  @Test
  void rejectsBadCapacityAndNullOrdering() {
    for (int bad : new int[] {0, -4, 3, 6, 1000}) {
      assertThrows(
          IllegalArgumentException.class, () -> new SpscRing<Integer>(bad, Ordering.VOLATILE));
    }
    assertThrows(NullPointerException.class, () -> new SpscRing<Integer>(4, null));
  }

  @Test
  void reportsCapacityAndOrdering() {
    assertEquals(16, new SpscRing<Integer>(16, Ordering.VOLATILE).capacity());
    assertEquals(Ordering.VOLATILE, new SpscRing<Integer>(2, Ordering.VOLATILE).ordering());
    assertEquals(
        Ordering.ACQUIRE_RELEASE, new SpscRing<Integer>(2, Ordering.ACQUIRE_RELEASE).ordering());
  }

  @ParameterizedTest
  @EnumSource(Ordering.class)
  void sameObjectComesBack(Ordering ordering) {
    SpscRing<Object> ring = new SpscRing<>(2, ordering);
    Object item = new Object();
    ring.offer(item);
    assertSame(item, ring.poll());
  }

  /** Twenty seeds, each with its own capacity and item count: order and totals must always hold. */
  @ParameterizedTest
  @EnumSource(Ordering.class)
  void concurrentTransferKeepsOrderAndLosesNothing(Ordering ordering) {
    for (int run = 0; run < 20; run++) {
      Random random = new Random(Config.seed() + run);
      int capacity = 1 << random.nextInt(8);
      int items = 20_000 + random.nextInt(30_000);
      String context = ordering + " run " + run + " capacity " + capacity + " items " + items;
      SpscRing<Integer> ring = new SpscRing<>(capacity, ordering);
      Conservation<Integer> conservation = new Conservation<>();
      List<Integer> received = new ArrayList<>(items);
      Workers.run(
          2,
          TIMEOUT,
          id -> {
            if (id == 0) {
              for (int i = 0; i < items; i++) {
                conservation.in(i);
                while (!ring.offer(i)) {
                  Thread.onSpinWait();
                }
              }
            } else {
              while (received.size() < items) {
                Integer got = ring.poll();
                if (got == null) {
                  Thread.onSpinWait();
                } else {
                  conservation.out(got);
                  received.add(got);
                }
              }
            }
          });
      for (int i = 0; i < items; i++) {
        assertEquals(i, received.get(i), "order broken: " + context);
      }
      conservation.check(List.of());
      assertNull(ring.poll(), "ring must end empty: " + context);
    }
  }

  /** The item's plain fields must be fully visible once the item is seen: the publication edge. */
  @ParameterizedTest
  @EnumSource(Ordering.class)
  void itemFieldsAreVisibleToTheConsumer(Ordering ordering) {
    int items = 100_000;
    SpscRing<Payload> ring = new SpscRing<>(64, ordering);
    Workers.run(
        2,
        TIMEOUT,
        id -> {
          if (id == 0) {
            for (int i = 0; i < items; i++) {
              Payload p = new Payload(i);
              while (!ring.offer(p)) {
                Thread.onSpinWait();
              }
            }
          } else {
            for (int i = 0; i < items; i++) {
              Payload p;
              while ((p = ring.poll()) == null) {
                Thread.onSpinWait();
              }
              assertEquals(i, p.value);
              assertEquals(~i, p.inverse, "payload fields torn at item " + i);
            }
          }
        });
  }

  @ParameterizedTest
  @EnumSource(Ordering.class)
  void secondProducerIsRejectedInAssertionMode(Ordering ordering) throws InterruptedException {
    SpscRing<Integer> ring = new SpscRing<>(8, ordering, true);
    assertTrue(ring.offer(1), "the first caller becomes the producer");
    assertTrue(ring.offer(2), "the same thread may keep producing");
    assertThrows(IllegalStateException.class, () -> runOnOtherThread(() -> ring.offer(3)));
    assertEquals(1, ring.poll());
  }

  @ParameterizedTest
  @EnumSource(Ordering.class)
  void secondConsumerIsRejectedInAssertionMode(Ordering ordering) {
    SpscRing<Integer> ring = new SpscRing<>(8, ordering, true);
    ring.offer(1);
    ring.offer(2);
    assertEquals(1, ring.poll(), "the first caller becomes the consumer");
    assertThrows(IllegalStateException.class, () -> runOnOtherThread(ring::poll));
    assertEquals(2, ring.poll());
  }

  /** The right pairing: one thread produces, a different thread consumes; both are accepted. */
  @ParameterizedTest
  @EnumSource(Ordering.class)
  void distinctProducerAndConsumerThreadsAreAccepted(Ordering ordering) {
    SpscRing<Integer> ring = new SpscRing<>(8, ordering, true);
    assertTrue(ring.offer(1), "this thread is the producer");
    runOnOtherThread(() -> assertEquals(1, ring.poll()));
    assertThrows(IllegalStateException.class, ring::poll, "the other thread owns consuming");
  }

  @Test
  void checkingOffDoesNotRestrictThreads() throws InterruptedException {
    SpscRing<Integer> ring = new SpscRing<>(8, Ordering.VOLATILE);
    ring.offer(1);
    runOnOtherThread(() -> ring.offer(2));
    assertEquals(1, ring.poll());
    assertEquals(2, ring.poll());
  }

  /** Neither method may contain a loop: that is what makes them wait-free. */
  @Test
  void ringSourceContainsNoLoops() throws IOException {
    String source =
        Files.readString(Path.of("src/main/java/handbook/common/structures/SpscRing.java"));
    for (String line : source.lines().toList()) {
      String code = line.strip();
      if (code.startsWith("*") || code.startsWith("//") || code.startsWith("/*")) {
        continue;
      }
      assertFalse(
          code.matches(".*\\b(while|for|do)\\b\\s*[({].*"), "loop in SpscRing code: " + code);
    }
  }

  /** Runs the body on a fresh thread and rethrows whatever it threw, as the same type. */
  private static void runOnOtherThread(Runnable body) {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread thread =
        new Thread(() -> {
          try {
            body.run();
          } catch (RuntimeException e) {
            failure.set(e);
          }
        });
    thread.start();
    try {
      thread.join(TIMEOUT.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
    if (failure.get() instanceof RuntimeException e) {
      throw e;
    }
  }
}
