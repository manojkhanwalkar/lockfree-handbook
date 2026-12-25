package handbook.ex02_spsc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.Workers;
import handbook.common.structures.SpscRing;
import handbook.common.structures.SpscRing.Ordering;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Concurrent tests for {@link SpscRing}: one producer thread and one consumer thread. */
class SpscRingConcurrentTest {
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
}
