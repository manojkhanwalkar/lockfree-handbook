package handbook.ex14_wfqueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.Hook;
import handbook.common.LinChecker;
import handbook.common.Slots;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class WaitFreeQueueTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(30);

  record Enq(int value) {}

  record Deq() {}

  /** Sequential queue model: state is the immutable list of items, oldest first. */
  private static final LinChecker.Model<List<Integer>> MODEL =
      new LinChecker.Model<>() {
        @Override
        public List<Integer> init() {
          return List.of();
        }

        @Override
        public Optional<List<Integer>> step(List<Integer> state, Object op, Object result) {
          if (op instanceof Enq e) {
            List<Integer> next = new ArrayList<>(state);
            next.add(e.value());
            return Optional.of(List.copyOf(next));
          }
          if (state.isEmpty()) {
            return result == null ? Optional.of(state) : Optional.empty();
          }
          if (!state.get(0).equals(result)) {
            return Optional.empty();
          }
          return Optional.of(List.copyOf(state.subList(1, state.size())));
        }
      };

  /**
   * The step bound asserted for one call with {@code n} thread ids: {@code 4n + 8} helping loop
   * iterations (own call and helped calls together). It is a measured margin, not a proof: with all
   * other {@code n - 1} threads frozen after announcing, the running thread needs exactly {@code n}
   * iterations (one per announced call, own included), and the largest count in the contended runs
   * is about 11 for any {@code n} from 4 to 32 (both printed by the tests). The paper's argument
   * gives a bound linear in {@code n}; the constant here is generous but small enough that a call
   * that loops for ever, or for {@code n} squared, fails.
   */
  static int bound(int n) {
    return 4 * n + 8;
  }

  /**
   * A hook that counts {@code wfq.step} per thread and throws when the current call exceeds the
   * bound, so a regression that would loop forever fails with a named assertion instead.
   */
  static final class Counting implements Hook {
    private final Hook delegate;
    private final int bound;
    private final ThreadLocal<int[]> count = ThreadLocal.withInitial(() -> new int[1]);
    private final AtomicInteger max = new AtomicInteger();

    Counting(Hook delegate, int bound) {
      this.delegate = delegate;
      this.bound = bound;
    }

    int max() {
      return max.get();
    }

    @Override
    public void at(String point) {
      if ("wfq.afterPublish".equals(point)) {
        // A new call starts on this thread: count its steps from zero.
        count.get()[0] = 0;
      } else if ("wfq.step".equals(point)) {
        int c = ++count.get()[0];
        max.accumulateAndGet(c, Math::max);
        if (c > bound) {
          throw new AssertionError(
              "step bound " + bound + " exceeded on " + Thread.currentThread().getName());
        }
      }
      delegate.at(point);
    }
  }

  /** A queue whose every call is checked against the step bound, so a livelock fails fast. */
  static <T> WaitFreeQueue<T> queue(int n, Hook inner) {
    return new WaitFreeQueue<>(n, new Counting(inner, bound(n)));
  }

  static <T> WaitFreeQueue<T> queue(int n) {
    return queue(n, Hook.NONE);
  }

  @Test
  void emptyDequeueReturnsNull() {
    assertNull(WaitFreeQueueTest.<Integer>queue(2).dequeue(1));
  }

  @Test
  void sequentialFifoOrderWithEveryId() {
    var q = WaitFreeQueueTest.<Integer>queue(3);
    for (int i = 0; i < 90; i++) {
      q.enqueue(i % 3, i);
    }
    for (int i = 0; i < 90; i++) {
      assertEquals(i, q.dequeue((i + 1) % 3));
    }
    assertNull(q.dequeue(2));
    // The queue stays usable after being drained.
    q.enqueue(1, 7);
    assertEquals(7, q.dequeue(0));
    assertFalse(q.isTailLagging());
    assertFalse(q.isPending(0));
  }

  @Test
  void rejectsNullAndBadIds() {
    var q = WaitFreeQueueTest.<String>queue(2);
    assertThrows(NullPointerException.class, () -> q.enqueue(0, null));
    assertThrows(IndexOutOfBoundsException.class, () -> q.enqueue(2, "x"));
    assertThrows(IndexOutOfBoundsException.class, () -> q.enqueue(-1, "x"));
    assertThrows(IndexOutOfBoundsException.class, () -> q.dequeue(2));
    assertThrows(IndexOutOfBoundsException.class, () -> q.lastSteps(2));
    assertThrows(IndexOutOfBoundsException.class, () -> q.isPending(-1));
    assertThrows(IllegalArgumentException.class, () -> new WaitFreeQueue<String>(0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new WaitFreeQueue<String>(WaitFreeQueue.MAX_THREADS + 1));
    assertThrows(
        IllegalArgumentException.class, () -> new WaitFreeQueue<String>(Integer.MAX_VALUE));
    assertThrows(NullPointerException.class, () -> new WaitFreeQueue<String>(2, null));
  }

  @Test
  void lastStepsCountsOnlyTheLatestCall() {
    var q = WaitFreeQueueTest.<Integer>queue(2);
    q.enqueue(0, 1);
    int afterEnqueue = q.lastSteps(0);
    assertTrue(afterEnqueue >= 1, "an enqueue runs at least one helping iteration");
    // A second identical call must start counting from zero again, not add to the first.
    q.enqueue(0, 2);
    assertEquals(afterEnqueue, q.lastSteps(0));
    q.dequeue(1);
    assertTrue(q.lastSteps(1) >= 1);
    int single = q.lastSteps(1);
    q.dequeue(1);
    assertEquals(single, q.lastSteps(1));
    assertEquals(0, q.lastSteps(0) - afterEnqueue);
  }

  @Test
  void linearizable() {
    LinChecker.stress(
        2_000,
        4,
        5,
        "wfqueue",
        () -> {
          var q = WaitFreeQueueTest.<Integer>queue(4);
          var slots = new Slots(4);
          // The checker's threads are anonymous; give each its number on first use.
          var mine = ThreadLocal.withInitial(slots::register);
          return op -> {
            if (op instanceof Enq e) {
              q.enqueue(mine.get(), e.value());
              return null;
            }
            return q.dequeue(mine.get());
          };
        },
        r -> r.nextBoolean() ? new Enq(r.nextInt(100)) : new Deq(),
        MODEL);
  }

  @Test
  void perProducerOrderAndConservation() {
    int producers = Math.max(2, Config.threads() / 2);
    int consumers = producers;
    int perProducer = 5_000;
    var q = WaitFreeQueueTest.<Long>queue(producers + consumers);
    var conservation = new Conservation<Long>();
    List<List<Long>> taken = new ArrayList<>();
    for (int c = 0; c < consumers; c++) {
      taken.add(new ArrayList<>());
    }
    var done = new AtomicInteger();
    Workers.run(
        producers + consumers,
        TIMEOUT,
        id -> {
          if (id < producers) {
            for (int i = 0; i < perProducer; i++) {
              long item = (long) id * perProducer + i;
              conservation.in(item);
              q.enqueue(id, item);
            }
            done.incrementAndGet();
          } else {
            List<Long> mine = taken.get(id - producers);
            // Read the done flag before the dequeue: if it was set first, a null result means the
            // queue really is drained, because no producer can add more.
            while (true) {
              boolean producersDone = done.get() == producers;
              Long got = q.dequeue(id);
              if (got != null) {
                conservation.out(got);
                mine.add(got);
              } else if (producersDone) {
                return;
              }
            }
          }
        });
    List<Long> leftover = new ArrayList<>();
    for (Long got = q.dequeue(0); got != null; got = q.dequeue(0)) {
      leftover.add(got);
    }
    conservation.check(leftover);
    // FIFO per producer: within one consumer, a producer's items appear in increasing order.
    for (List<Long> mine : taken) {
      Map<Long, Long> lastSeen = new HashMap<>();
      for (long item : mine) {
        long producer = item / perProducer;
        Long previous = lastSeen.put(producer, item);
        assertTrue(previous == null || previous < item, "producer " + producer + " out of order");
      }
    }
  }

  /**
   * Every thread mixes both calls; the counting hook fails the run if any call exceeds the bound.
   */
  @Test
  void stepBoundHoldsUnderContention() {
    int n = Config.threads();
    var counting = new Counting(Hook.NONE, bound(n));
    var q = new WaitFreeQueue<Integer>(n, counting);
    var conservation = new Conservation<Integer>();
    int perThread = 20_000;
    Workers.run(
        n,
        TIMEOUT,
        id -> {
          for (int i = 0; i < perThread; i++) {
            int item = id * perThread + i;
            conservation.in(item);
            q.enqueue(id, item);
            Integer got = q.dequeue(id);
            if (got != null) {
              conservation.out(got);
            }
          }
        });
    List<Integer> leftover = new ArrayList<>();
    for (Integer got = q.dequeue(0); got != null; got = q.dequeue(0)) {
      leftover.add(got);
    }
    conservation.check(leftover);
    System.out.println(
        "threads=" + n + " bound=" + bound(n) + " largest count seen=" + counting.max());
    assertTrue(counting.max() <= bound(n));
  }

  /**
   * All but one thread announce a call and freeze (half enqueues, half dequeues); the last thread
   * runs both calls. Its own step count must stay within the bound, and it must finish every frozen
   * call for them: that is what makes the queue wait-free and not merely lock-free.
   */
  @Test
  void oneThreadFinishesAndCompletesEveryFrozenCall() {
    int n = Math.max(4, Config.threads());
    int victims = n - 1;
    var armed = new AtomicBoolean();
    var gate = new StallTest.Gate("wfq.afterPublish", victims);
    var counting =
        new Counting(
            point -> {
              if (armed.get()) {
                gate.at(point);
              }
            },
            bound(n));
    var q = new WaitFreeQueue<Integer>(n, counting);
    // Preload items so the frozen dequeuers have something to take.
    for (int i = 0; i < victims; i++) {
      q.enqueue(n - 1, 1_000 + i);
    }
    armed.set(true);
    // Items always outnumber dequeues here, so a null result would mean a lost item.
    var nulls = new AtomicInteger();
    boolean ok =
        StallTest.othersFinish(
            gate,
            victims,
            id -> {
              if (id % 2 == 0) {
                q.enqueue(id, id);
              } else {
                if (q.dequeue(id) == null) {
                  nulls.incrementAndGet();
                }
              }
            },
            1,
            id -> {
              for (int i = 0; i < 200; i++) {
                q.enqueue(id, 5_000 + i);
                if (q.dequeue(id) == null) {
                  nulls.incrementAndGet();
                }
              }
              // The frozen victims are still frozen here. If the runner did not finish their
              // calls for them, they are still pending, and this assertion names them.
              for (int v = 0; v < victims; v++) {
                assertFalse(q.isPending(v), "the call of frozen thread " + v + " was not helped");
              }
            },
            TIMEOUT);
    assertTrue(ok, "the one running thread must finish while all the others are frozen");
    System.out.println(
        "frozen scenario: n=" + n + " bound=" + bound(n) + " largest count=" + counting.max());
    assertEquals(0, nulls.get(), "a dequeue lost an item");
  }

  /** The same scenario, with the frozen threads stopped inside the helping loop. */
  @Test
  void oneThreadFinishesWhileOthersAreFrozenMidHelp() {
    int n = Math.max(4, Config.threads());
    int victims = n - 1;
    var gate = new StallTest.Gate("wfq.step", victims);
    var q = WaitFreeQueueTest.<Integer>queue(n, gate);
    boolean ok =
        StallTest.othersFinish(
            gate,
            victims,
            id -> {
              if (id % 2 == 0) {
                q.enqueue(id, id);
              } else {
                q.dequeue(id);
              }
            },
            1,
            id -> {
              for (int i = 0; i < 500; i++) {
                q.enqueue(id, i);
                q.dequeue(id);
              }
            },
            TIMEOUT);
    assertTrue(ok, "the one running thread must finish while the others are frozen mid-help");
  }

  @Test
  void dequeueHelpsLaggingTailAndOthersFinishAfterFrozenLink() {
    var gate = new StallTest.Gate("wfq.afterLink", 1);
    var q = WaitFreeQueueTest.<Integer>queue(4, gate);
    var seen = new ConcurrentLinkedQueue<Integer>();
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> q.enqueue(id, -1),
            3,
            id -> {
              // The victim has linked its node and froze before moving tail. These calls both
              // enqueue and dequeue, so they must meet the lagging tail and repair it.
              for (int i = 0; i < 500; i++) {
                q.enqueue(id, i);
                seen.add(q.dequeue(id));
              }
            },
            TIMEOUT);
    assertTrue(ok);
    assertEquals(1_500, seen.size());
  }

  /**
   * A dequeuer finishes the frozen enqueue and takes its item. The dequeuer's id (0) is lower than
   * the victim's (1), so its scan reaches its own dequeue first and meets the lagging tail inside
   * {@code helpDequeue}, the path this test is for; with the ids the other way round the scan would
   * repair the tail while helping the enqueue, one step earlier.
   */
  @Test
  void dequeuerFinishesFrozenEnqueueAndTakesItsItem() throws Exception {
    var gate = new StallTest.Gate("wfq.afterLink", 1);
    var q = WaitFreeQueueTest.<Integer>queue(2, gate);
    Throwable[] failure = new Throwable[1];
    Thread victim =
        new Thread(() -> {
          try {
            q.enqueue(1, 42);
          } catch (Throwable t) {
            failure[0] = t;
          }
        });
    victim.setDaemon(true);
    victim.start();
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      assertTrue(q.isTailLagging());
      Integer got = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> q.dequeue(0));
      assertEquals(42, got.intValue());
      assertFalse(q.isTailLagging());
      assertFalse(q.isPending(1));
    } finally {
      gate.release();
    }
    victim.join(5_000);
    assertFalse(victim.isAlive());
    assertNull(failure[0]);
  }

  /** The step test must fail when a call needs more steps than the bound (here: forced by 0). */
  @Test
  void countingHookThrowsWhenTheBoundIsExceeded() {
    var counting = new Counting(Hook.NONE, 0);
    var q = new WaitFreeQueue<Integer>(2, counting);
    assertThrows(AssertionError.class, () -> q.enqueue(0, 1));
  }

  /**
   * Helping is in id order, not oldest first: id 1 announces the older call and freezes; id 0 then
   * announces a newer call, scans id 0 first and links its own node before the older one.
   */
  @Test
  void helpingIsInIdOrderNotOldestFirst() throws Exception {
    var reached = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    var victim = new AtomicReference<Thread>();
    Hook hook =
        point -> {
          if (point.equals("wfq.afterPublish") && Thread.currentThread() == victim.get()) {
            reached.countDown();
            try {
              release.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
        };
    var q = new WaitFreeQueue<String>(2, hook);
    Thread t = new Thread(() -> q.enqueue(1, "older"));
    t.setDaemon(true);
    victim.set(t);
    t.start();
    try {
      assertTrue(reached.await(5, java.util.concurrent.TimeUnit.SECONDS));
      q.enqueue(0, "newer");
      assertFalse(q.isPending(1), "the newer call must finish the older one before returning");
      assertEquals("newer", q.dequeue(0));
      assertEquals("older", q.dequeue(0));
    } finally {
      release.countDown();
      t.join(5_000);
    }
  }
}
