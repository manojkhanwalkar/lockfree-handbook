package handbook.ex13_msqueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class MichaelScottQueueTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(20);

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

  @Test
  void emptyDequeueReturnsNull() {
    assertNull(new MichaelScottQueue<Integer>().dequeue());
  }

  @Test
  void sequentialFifoOrder() {
    var q = new MichaelScottQueue<Integer>();
    for (int i = 0; i < 100; i++) {
      q.enqueue(i);
    }
    for (int i = 0; i < 100; i++) {
      assertEquals(i, q.dequeue());
    }
    assertNull(q.dequeue());
    // The queue stays usable after being drained.
    q.enqueue(7);
    assertEquals(7, q.dequeue());
  }

  @Test
  void rejectsNull() {
    assertThrows(NullPointerException.class, () -> new MichaelScottQueue<String>().enqueue(null));
  }

  @Test
  void linearizable() {
    LinChecker.stress(
        2_000,
        4,
        5,
        "msqueue",
        () -> {
          var q = new MichaelScottQueue<Integer>();
          return op -> {
            if (op instanceof Enq e) {
              q.enqueue(e.value());
              return null;
            }
            return q.dequeue();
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
    var q = new MichaelScottQueue<Long>();
    var conservation = new Conservation<Long>();
    // Each consumer records what it took, in order; items encode (producer, sequence).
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
              q.enqueue(item);
            }
            done.incrementAndGet();
          } else {
            List<Long> mine = taken.get(id - producers);
            // Keep going until producers finished and a final dequeue finds nothing.
            while (true) {
              Long got = q.dequeue();
              if (got != null) {
                conservation.out(got);
                mine.add(got);
              } else if (done.get() == producers) {
                return;
              } else {
                Thread.onSpinWait();
              }
            }
          }
        });
    List<Long> leftover = new ArrayList<>();
    for (Long got = q.dequeue(); got != null; got = q.dequeue()) {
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

  @Test
  void frozenEnqueuerIsRepairedByHelper() throws Exception {
    var gate = new StallTest.Gate("enq.afterLink", 1);
    var q = new MichaelScottQueue<Integer>(gate);
    Thread victim = new Thread(() -> q.enqueue(1));
    victim.setDaemon(true);
    victim.start();
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      assertTrue(q.isTailLagging());
      // Preemptive timeout: without helping this call would spin forever; fail it instead.
      assertTimeoutPreemptively(Duration.ofSeconds(5), () -> q.enqueue(2));
      assertFalse(q.isTailLagging());
    } finally {
      gate.release();
    }
    victim.join(5_000);
    assertFalse(victim.isAlive());
    assertEquals(1, q.dequeue());
    assertEquals(2, q.dequeue());
    assertNull(q.dequeue());
  }

  @Test
  void dequeueHelpsLaggingTail() throws Exception {
    var gate = new StallTest.Gate("enq.afterLink", 1);
    var q = new MichaelScottQueue<Integer>(gate);
    Thread victim = new Thread(() -> q.enqueue(1));
    victim.setDaemon(true);
    victim.start();
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      // head == tail and head.next != null: dequeue must advance tail, then return the item.
      assertEquals(1, assertTimeoutPreemptively(Duration.ofSeconds(5), q::dequeue));
      assertFalse(q.isTailLagging());
    } finally {
      gate.release();
    }
    victim.join(5_000);
    assertNull(q.dequeue());
  }

  @Test
  void othersFinishWhileEnqueuerFrozen() {
    var gate = new StallTest.Gate("enq.afterLink", 1);
    var q = new MichaelScottQueue<Integer>(gate);
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> q.enqueue(-1),
            3,
            id -> {
              for (int i = 0; i < 1_000; i++) {
                q.enqueue(i);
                q.dequeue();
              }
            },
            TIMEOUT);
    assertTrue(ok);
  }

  @Test
  void othersFinishWhileDequeuerFrozen() {
    var gate = new StallTest.Gate("deq.beforeCas", 1);
    var q = new MichaelScottQueue<Integer>(gate);
    // The victim enqueues one item, then freezes inside dequeue just before its head CAS. The
    // other threads both enqueue and dequeue, so each must get past the frozen dequeuer: a
    // dequeue that blocked other dequeuers (for example a lock held across the hook) would time
    // out.
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> {
              q.enqueue(-1);
              q.dequeue();
            },
            3,
            id -> {
              for (int i = 0; i < 1_000; i++) {
                q.enqueue(i);
                q.dequeue();
              }
            },
            TIMEOUT);
    assertTrue(ok, "other threads must finish while one dequeuer is frozen");
  }

  @Test
  void oneThreadFinishesWhileThreeEnqueuersFrozen() throws Exception {
    var gate = new StallTest.Gate("enq.afterLink", 3);
    var q = new MichaelScottQueue<Integer>(gate);
    Thread[] victims = new Thread[3];
    for (int i = 0; i < victims.length; i++) {
      int item = 100 + i;
      victims[i] = new Thread(() -> q.enqueue(item));
      victims[i].setDaemon(true);
      victims[i].start();
    }
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)), "three enqueuers should freeze");
      // The one remaining thread must finish despite the three frozen after their links.
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> {
            q.enqueue(1);
            assertNotNull(q.dequeue());
          });
    } finally {
      gate.release();
    }
    for (Thread t : victims) {
      t.join(5_000);
      assertFalse(t.isAlive());
    }
    int remaining = 0;
    while (q.dequeue() != null) {
      remaining++;
    }
    assertEquals(3, remaining);
  }

  @Test
  void dequeueClearsRemovedValue() throws Exception {
    var q = new MichaelScottQueue<Object>();
    q.enqueue(new Object());
    q.dequeue();
    // Reflection (test only): the new dummy node must not keep the removed item alive.
    var headField = MichaelScottQueue.class.getDeclaredField("head");
    headField.setAccessible(true);
    Object dummy = ((AtomicReference<?>) headField.get(q)).get();
    var valueField = dummy.getClass().getDeclaredField("value");
    valueField.setAccessible(true);
    assertNull(valueField.get(dummy));
  }

  @Test
  void nullHookIsRejectedAtConstruction() {
    // Found later, inside enqueue, it would throw although the item is already linked.
    assertThrows(NullPointerException.class, () -> new MichaelScottQueue<String>(null));
  }
}
