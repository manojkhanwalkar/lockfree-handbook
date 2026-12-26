package handbook.ex10_counting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Workers;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLongArray;
import org.junit.jupiter.api.Test;

/** A balancer alternates top and bottom, also under contention. */
class BalancerTest {
  @Test
  void alternatesStartingAtTheTop() {
    Balancer b = new Balancer();
    for (int i = 0; i < 10; i++) {
      assertEquals(i % 2, b.traverse(), "arrival " + i);
    }
  }

  @Test
  void concurrentArrivalsSplitEvenly() {
    Balancer b = new Balancer();
    AtomicLongArray outs = new AtomicLongArray(2);
    int threads = 4;
    int per = 50_001;
    Workers.run(
        threads,
        Duration.ofSeconds(20),
        id -> {
          for (int i = 0; i < per; i++) {
            outs.incrementAndGet(b.traverse());
          }
        });
    long total = (long) threads * per;
    assertEquals(total, outs.get(0) + outs.get(1));
    assertTrue(outs.get(0) - outs.get(1) <= 1 && outs.get(0) >= outs.get(1), "split " + outs);
  }
}
