package handbook.ex17_skiplist;

import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.StallTest;
import handbook.common.structures.LockFreeSkipList;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A search must not go down a level from a removed node. An adder that is late with an upper link
 * can make such a node reachable again until its cleanup {@code find} runs; its lower pointers are
 * frozen, so every element added since the removal is invisible from it.
 */
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StaleUpperLinkContainsTest {
  private static final class Trap {
    final CountDownLatch paused = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicBoolean armed = new AtomicBoolean();
    volatile Thread adder;
  }

  /** A key whose next comparison by the adder can be paused: that is inside its cleanup find. */
  private record Key(int key, Trap trap) implements Comparable<Key> {
    @Override
    public int compareTo(Key other) {
      if (Thread.currentThread() == trap.adder && trap.armed.compareAndSet(true, false)) {
        trap.paused.countDown();
        try {
          trap.release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return Integer.compare(key, other.key);
    }
  }

  @Test
  void containsFindsPresentKeyBehindRemovedNodeLinkedAboveLate() throws Exception {
    var trap = new Trap();
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("skip.beforeUpperLink", 1);
    var next = new AtomicInteger();
    int[] tops = {2, 1, 0}; // key 1 joins levels 0-2, key 5 levels 0-1, key 7 level 0 only
    var set =
        new LockFreeSkipList<Key>(
            point -> {
              if (armed.get()) {
                gate.at(point);
              }
            },
            () -> tops[next.getAndIncrement()]);
    set.add(new Key(1, trap));
    armed.set(true);
    var adder = new Thread(() -> set.add(new Key(5, trap)));
    adder.setDaemon(true);
    trap.adder = adder;
    adder.start();
    try {
      // 5 is linked at the bottom only; its adder has checked the level-1 mark and is about to
      // link.
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      assertTrue(set.remove(new Key(5, trap))); // marked at 1 and 0, cut out at the bottom
      assertTrue(set.add(new Key(7, trap))); // bottom: 1 -> 7
      assertTrue(set.contains(new Key(7, trap)));
      // The next compare by the adder is in its cleanup find, after the late link 1 -> 5* at level
      // 1.
      trap.armed.set(true);
      gate.release();
      assertTrue(trap.paused.await(5, TimeUnit.SECONDS), "adder paused in its cleanup find");
      assertTrue(set.toList().stream().anyMatch(k -> k.key() == 7), "7 is in the set");
      assertTrue(set.contains(new Key(7, trap)), "contains(7) must see the present element");
    } finally {
      gate.release();
      trap.release.countDown();
    }
    adder.join(5_000);
    assertTrue(set.contains(new Key(7, trap)));
  }
}
