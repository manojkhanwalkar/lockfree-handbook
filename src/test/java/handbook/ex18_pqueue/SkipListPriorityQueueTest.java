package handbook.ex18_pqueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Sequential behaviour, quiescent consistency at rest, and stall tests for the queue. */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SkipListPriorityQueueTest {
  private static final Duration LIMIT = Duration.ofSeconds(20);

  private static List<Integer> drain(SkipListPriorityQueue<Integer> queue) {
    List<Integer> out = new ArrayList<>();
    for (Integer v = queue.removeMin(); v != null; v = queue.removeMin()) {
      out.add(v);
    }
    return out;
  }

  @Test
  void removesSmallestPriorityFirst() {
    var queue = new SkipListPriorityQueue<Integer>();
    queue.add(50, 5);
    queue.add(10, 1);
    queue.add(90, 9);
    assertEquals(List.of(10, 50, 90), drain(queue));
  }

  @Test
  void equalPrioritiesLeaveInArrivalOrder() {
    var queue = new SkipListPriorityQueue<Integer>();
    for (int i = 0; i < 10; i++) {
      queue.add(i, 7);
    }
    assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), drain(queue));
  }

  @Test
  void samePriorityAndSameValueAreBothKept() {
    var queue = new SkipListPriorityQueue<Integer>();
    queue.add(4, 2);
    queue.add(4, 2);
    assertEquals(List.of(4, 4), drain(queue));
  }

  @Test
  void extremePrioritiesDoNotOverflow() {
    var queue = new SkipListPriorityQueue<Integer>();
    queue.add(1, Integer.MAX_VALUE);
    queue.add(2, Integer.MIN_VALUE);
    queue.add(3, 0);
    queue.add(4, -1);
    assertEquals(List.of(2, 4, 3, 1), drain(queue));
  }

  @Test
  void emptyQueueReturnsNullAndNullValueIsRejected() {
    var queue = new SkipListPriorityQueue<Integer>();
    assertNull(queue.removeMin());
    assertThrows(NullPointerException.class, () -> queue.add(null, 1));
    assertThrows(NullPointerException.class, () -> new SkipListPriorityQueue<Integer>(null));
    assertTrue(queue.unclaimed().isEmpty());
  }

  @Test
  void removedEntriesAreUnlinked() {
    var queue = new SkipListPriorityQueue<Integer>();
    for (int i = 0; i < 5; i++) {
      queue.add(i, i);
    }
    assertEquals(5, queue.linked());
    queue.removeMin();
    queue.removeMin();
    assertEquals(3, queue.linked());
    assertEquals(List.of(2, 3, 4), queue.unclaimed());
  }

  /** After all adds finish, a single-thread drain returns every value exactly once. */
  @Test
  void drainAfterParallelAddsLosesAndDoublesNothing() {
    int threads = Config.threads();
    int perThread = 1_000;
    var queue = new SkipListPriorityQueue<Integer>();
    var conservation = new Conservation<Integer>();
    for (int v = 0; v < threads * perThread; v++) {
      conservation.in(v);
    }
    Workers.run(
        threads,
        LIMIT,
        id -> {
          var random = Config.random("add" + id);
          for (int i = 0; i < perThread; i++) {
            int v = id * perThread + i;
            // Few distinct priorities, so many entries tie.
            queue.add(v, random.nextInt(50));
          }
        });
    int count = 0;
    for (Integer v = queue.removeMin(); v != null; v = queue.removeMin()) {
      conservation.out(v);
      count++;
    }
    assertEquals(threads * perThread, count);
    conservation.check(List.of());
  }

  @Test
  void quiescentDrainFollowsPriorityOrder() {
    int threads = Config.threads();
    int perThread = 1_000;
    var queue = new SkipListPriorityQueue<Integer>();
    Workers.run(
        threads,
        LIMIT,
        id -> {
          for (int i = 0; i < perThread; i++) {
            int priority = (id * 31 + i * 7) % 400;
            queue.add(priority, priority);
          }
        });
    List<Integer> out = drain(queue);
    assertEquals(threads * perThread, out.size());
    List<Integer> sorted = new ArrayList<>(out);
    Collections.sort(sorted);
    assertEquals(sorted, out, "a drain at rest must be in priority order");
  }

  /** With removal only (no adds running), the removed set is exactly the smallest k. */
  @Test
  void parallelRemovalTakesExactlyTheSmallestK() {
    int threads = Config.threads();
    int n = 4_000;
    int k = 1_500;
    var queue = new SkipListPriorityQueue<Integer>();
    for (int i = n - 1; i >= 0; i--) {
      queue.add(i, i);
    }
    var taken = new ConcurrentLinkedQueue<Integer>();
    var tickets = new AtomicInteger();
    Workers.run(
        threads,
        LIMIT,
        id -> {
          while (tickets.getAndIncrement() < k) {
            Integer v = queue.removeMin();
            assertNotNull(v, "removeMin returned null with entries left");
            taken.add(v);
          }
        });
    Set<Integer> expected = new HashSet<>();
    for (int i = 0; i < k; i++) {
      expected.add(i);
    }
    assertEquals(k, taken.size());
    assertEquals(expected, new HashSet<>(taken), "the removed set must be the smallest k");
    List<Integer> rest = drain(queue);
    assertEquals(n - k, rest.size());
    assertEquals(k, rest.get(0));
  }

  /** Adds and removes at once; whatever the interleaving, nothing is lost or doubled. */
  @Test
  void mixedAddsAndRemovesConserve() {
    int threads = Config.threads();
    int perThread = 2_000;
    var queue = new SkipListPriorityQueue<Integer>();
    var conservation = new Conservation<Integer>();
    for (int v = 0; v < threads * perThread; v++) {
      conservation.in(v);
    }
    Workers.run(
        threads,
        LIMIT,
        id -> {
          var random = Config.random("mixed" + id);
          for (int i = 0; i < perThread; i++) {
            int v = id * perThread + i;
            queue.add(v, random.nextInt(100));
            if (random.nextBoolean()) {
              Integer got = queue.removeMin();
              if (got != null) {
                conservation.out(got);
              }
            }
          }
        });
    conservation.check(drain(queue));
    assertEquals(0, queue.linked());
  }

  /** A remover frozen after its claim: the claimed entry is skipped and the others all finish. */
  @Test
  void removerFrozenAfterClaimBlocksNobody() {
    var gate = new StallTest.Gate("pq.afterClaim", 1);
    var queue = new SkipListPriorityQueue<Integer>(gate);
    int n = 300;
    for (int i = 0; i < n; i++) {
      queue.add(i, i);
    }
    var victimResult = new AtomicReference<Integer>();
    var removed = new ConcurrentLinkedQueue<Integer>();
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> victimResult.set(queue.removeMin()),
            3,
            id -> {
              for (Integer v = queue.removeMin(); v != null; v = queue.removeMin()) {
                removed.add(v);
              }
            },
            Duration.ofSeconds(10),
            Duration.ofSeconds(6));
    assertTrue(ok, "the others must finish while one remover is frozen after its claim");
    assertEquals(0, victimResult.get(), "the victim returns the entry it claimed");
    assertEquals(n - 1, removed.size());
    assertTrue(!removed.contains(0), "a claimed entry must be skipped, not handed out twice");
    assertEquals(0, queue.linked());
  }

  /**
   * A remover frozen mid-walk holds no claim, so the others take everything; it then finds none.
   */
  @Test
  void removerFrozenDuringWalkBlocksNobody() {
    var gate = new StallTest.Gate("pq.duringWalk", 1);
    var queue = new SkipListPriorityQueue<Integer>(gate);
    int n = 300;
    for (int i = 0; i < n; i++) {
      queue.add(i, i);
    }
    var victimResult = new AtomicReference<Integer>(-1);
    var removed = new ConcurrentLinkedQueue<Integer>();
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> victimResult.set(queue.removeMin()),
            3,
            id -> {
              for (Integer v = queue.removeMin(); v != null; v = queue.removeMin()) {
                removed.add(v);
              }
            },
            Duration.ofSeconds(10),
            Duration.ofSeconds(6));
    assertTrue(ok, "the others must finish while one remover is frozen mid-walk");
    assertEquals(n, removed.size(), "the frozen walker claimed nothing, so the others take all");
    assertNull(victimResult.get(), "after release the victim walks on and finds nothing");
  }

  /**
   * Two walkers frozen holding one entry, then one entry added behind them (nothing ahead): the
   * loser returns null, although an entry is queued all the time.
   */
  @Test
  void removeMinReturnsNullWhileAnEntryIsQueued() throws InterruptedException {
    var gate = new StallTest.Gate("pq.duringWalk", 2);
    var queue = new SkipListPriorityQueue<Integer>(gate);
    queue.add(5, 5);
    var results = new ConcurrentLinkedQueue<Integer>();
    var failure = new AtomicReference<Throwable>();
    Thread[] threads = new Thread[2];
    for (int i = 0; i < 2; i++) {
      threads[i] =
          new Thread(() -> {
            try {
              Integer v = queue.removeMin();
              results.add(v == null ? -1 : v);
            } catch (Throwable e) {
              failure.compareAndSet(null, e);
            }
          });
      threads[i].setDaemon(true);
      threads[i].start();
    }
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)), "both walkers must freeze");
      queue.add(1, 1);
    } finally {
      gate.release();
    }
    for (Thread t : threads) {
      t.join(Duration.ofSeconds(5));
      assertTrue(!t.isAlive(), "a walker did not finish");
    }
    assertNull(failure.get(), () -> "a walker failed: " + failure.get());
    List<Integer> got = new ArrayList<>(results);
    Collections.sort(got);
    assertEquals(List.of(-1, 5), got, "one wins 5, the other walks past it and sees nothing");
    assertEquals(List.of(1), queue.unclaimed());
  }

  /** The queue gives its hook to the skip list: a {@code skip.*} point reached by removeMin. */
  @Test
  void skipListPointsReachTheQueuesHook() throws InterruptedException {
    var gate = new StallTest.Gate("skip.afterBottomMark", 1);
    var queue = new SkipListPriorityQueue<Integer>(gate);
    queue.add(4, 4);
    var result = new AtomicReference<Integer>();
    Thread remover = new Thread(() -> result.set(queue.removeMin()));
    remover.setDaemon(true);
    remover.start();
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)), "the unlink must reach the hook");
    } finally {
      gate.release();
    }
    remover.join(Duration.ofSeconds(5));
    assertTrue(!remover.isAlive(), "the remover did not finish");
    assertEquals(4, result.get());
  }
}
