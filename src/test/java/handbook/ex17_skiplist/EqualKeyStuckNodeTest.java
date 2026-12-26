package handbook.ex17_skiplist;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.StallTest;
import handbook.common.structures.LockFreeSkipList;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A removed node must not stay linked at an upper level behind a live node of an equal key. An
 * adder reads the old node unmarked, a remover then marks it everywhere and freezes before its own
 * cleanup, and the adder links its new node in front of the old one. {@code find} stops at the
 * first live node with a key not smaller than the search key, so the equal-key new node hides the
 * dead one from every later find unless the adder cuts it out first.
 */
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class EqualKeyStuckNodeTest {

  private static final Duration SHORT = Duration.ofSeconds(5);

  /** Equal keys compare equal; the tag tells the two nodes apart in the output. */
  private static final class Trap {
    final CountDownLatch inCompare = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicBoolean fired = new AtomicBoolean();
    volatile Thread adder;
  }

  private record Key(int key, String tag, Trap trap) implements Comparable<Key> {
    @Override
    public int compareTo(Key other) {
      // The first time the adder compares the old node with the new element, pause: find has
      // already read the old node's level-1 mark as clear.
      if (Thread.currentThread() == trap.adder
          && tag.equals("old")
          && other.tag.equals("new")
          && trap.fired.compareAndSet(false, true)) {
        trap.inCompare.countDown();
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
  void equalKeyAdderDoesNotHideRemovedNodeAboveItself() throws Exception {
    var trap = new Trap();
    var gate = new StallTest.Gate("skip.afterBottomMark", 1);
    var set = new LockFreeSkipList<Key>(gate, () -> 1);
    set.add(new Key(5, "old", trap));
    var addResult = new AtomicReference<Object>();
    var removeResult = new AtomicReference<Object>();
    var adder = new Thread(() -> addResult.set(set.add(new Key(5, "new", trap))));
    var remover = new Thread(() -> removeResult.set(set.remove(new Key(5, "rem", trap))));
    adder.setDaemon(true);
    remover.setDaemon(true);
    trap.adder = adder;
    try {
      adder.start();
      assertTrue(trap.inCompare.await(5, TimeUnit.SECONDS), "adder paused inside find");
      remover.start();
      assertTrue(gate.awaitFrozen(SHORT), "remover marked every level and froze");
      trap.release.countDown();
      adder.join(SHORT.toMillis());
      assertEquals(true, addResult.get(), "the adder finished");
    } finally {
      trap.release.countDown();
      gate.release();
    }
    remover.join(SHORT.toMillis());
    assertEquals(true, removeResult.get());
    assertEquals(List.of("new"), set.levelKeys(0).stream().map(Key::tag).toList());
    assertEquals(0, set.markedLinked(1), "a removed node is still linked at level 1");
    assertEquals(0, set.markedLinked(0));
  }
}
