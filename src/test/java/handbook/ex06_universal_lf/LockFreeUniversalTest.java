package handbook.ex06_universal_lf;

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
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class LockFreeUniversalTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(20);

  record Enq(int value) {}

  record Deq() {}

  /** Sequential queue model: the immutable list of items, oldest first. */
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
  void queueKeepsFifoOrderSequentially() {
    var q = new UniversalQueue<Integer>();
    assertNull(q.dequeue());
    for (int i = 0; i < 50; i++) {
      q.enqueue(i);
    }
    for (int i = 0; i < 50; i++) {
      assertEquals(i, q.dequeue());
    }
    assertNull(q.dequeue());
  }

  @Test
  void mapKeepsSortedContentSequentially() {
    var m = new UniversalMap<Integer, String>();
    assertNull(m.put(3, "c"));
    assertNull(m.put(1, "a"));
    assertEquals("a", m.put(1, "A"));
    assertEquals("A", m.get(1));
    assertNull(m.get(2));
    assertEquals(List.of(1, 3), m.keys());
    assertEquals("c", m.remove(3));
    assertNull(m.remove(3));
    assertEquals(List.of(1), m.keys());
  }

  @Test
  void rejectsNulls() {
    assertThrows(NullPointerException.class, () -> new LockFreeUniversal<>(null));
    assertThrows(NullPointerException.class, () -> new LockFreeUniversal<>(ArrayDeque::new, null));
    assertThrows(
        NullPointerException.class,
        () -> new LockFreeUniversal<ArrayDeque<Integer>>(ArrayDeque::new).apply(null));
    assertThrows(NullPointerException.class, () -> new UniversalQueue<String>().enqueue(null));
    assertThrows(
        NullPointerException.class, () -> new UniversalMap<String, String>().put(null, "x"));
    assertThrows(NullPointerException.class, () -> new UniversalMap<String, String>().get(null));
    assertThrows(NullPointerException.class, () -> new UniversalMap<String, String>().remove(null));
  }

  @Test
  void linearizableWrappedQueue() {
    LinChecker.stress(
        2_000,
        4,
        5,
        "universal-queue",
        () -> {
          var q = new UniversalQueue<Integer>();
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
  void noItemsLostUnderLoad() {
    int threads = Config.threads();
    int perThread = 2_000;
    var q = new UniversalQueue<Integer>();
    var conservation = new Conservation<Integer>();
    Workers.run(
        threads,
        TIMEOUT,
        id -> {
          for (int i = 0; i < perThread; i++) {
            int item = id * perThread + i;
            conservation.in(item);
            q.enqueue(item);
            Integer got = q.dequeue();
            if (got != null) {
              conservation.out(got);
            }
          }
        });
    List<Integer> leftover = new ArrayList<>();
    for (Integer got = q.dequeue(); got != null; got = q.dequeue()) {
      leftover.add(got);
    }
    conservation.check(leftover);
  }

  @Test
  void logHasOneNodePerOperationWithConsecutiveNumbers() {
    int threads = Config.threads();
    int perThread = 500;
    var u = new LockFreeUniversal<AtomicLong>(AtomicLong::new);
    Workers.run(
        threads,
        TIMEOUT,
        id -> {
          for (int i = 0; i < perThread; i++) {
            u.apply(AtomicLong::incrementAndGet);
          }
        });
    // Every thread's counter replica ends at the same value: the number of logged operations.
    assertEquals((long) threads * perThread, u.logLength());
    assertTrue(u.sequenceNumbersConsecutive());
    assertEquals((long) threads * perThread + 1, u.apply(AtomicLong::incrementAndGet));
  }

  @Test
  void threadReplaysOnlyNodesAddedSinceItsLastCall() {
    var runs = new AtomicInteger();
    var u = new LockFreeUniversal<ArrayDeque<Integer>>(ArrayDeque::new);
    for (int i = 0; i < 100; i++) {
      u.apply(d -> {
        runs.incrementAndGet();
        d.addLast(1);
        return null;
      });
    }
    // Replaying from the root on every call would run 1 + 2 + ... + 100 = 5050 operations.
    assertEquals(100, runs.get());
  }

  @Test
  void newThreadReplaysTheWholeLogOnItsFirstCall() throws Exception {
    var runs = new AtomicInteger();
    var u = new LockFreeUniversal<ArrayDeque<Integer>>(ArrayDeque::new);
    for (int i = 0; i < 20; i++) {
      u.apply(d -> {
        runs.incrementAndGet();
        d.addLast(1);
        return null;
      });
    }
    var size = new AtomicInteger();
    Thread t = new Thread(() -> size.set(u.apply(ArrayDeque::size)));
    t.setDaemon(true);
    t.start();
    t.join(5_000);
    assertFalse(t.isAlive());
    assertEquals(20, size.get());
    assertEquals(20 + 20, runs.get(), "the late thread replayed the 20 earlier operations once");
  }

  @Test
  void throwingOperationReachesItsCallerAndLeavesAllReplicasEqual() throws Exception {
    var u = new LockFreeUniversal<ArrayDeque<Integer>>(ArrayDeque::new);
    var failure = new AtomicReference<Throwable>();
    Thread t =
        new Thread(() -> {
          try {
            u.apply(ArrayDeque::removeFirst);
          } catch (Throwable e) {
            failure.set(e);
          }
        });
    t.setDaemon(true);
    t.start();
    t.join(5_000);
    assertFalse(t.isAlive());
    assertTrue(failure.get() instanceof NoSuchElementException);
    // This thread replays the failed removeFirst, ignores its exception and carries on.
    u.apply(d -> {
      d.addLast(7);
      return null;
    });
    assertEquals(Integer.valueOf(7), u.apply(ArrayDeque::removeFirst));
    assertThrows(NoSuchElementException.class, () -> u.apply(ArrayDeque::removeFirst));
    assertNull(u.apply(ArrayDeque::pollFirst));
  }

  @Test
  void frozenAfterDecideOperationIsAlreadyInTheLog() throws Exception {
    var gate = new StallTest.Gate("universal.afterDecide", 1);
    var q = new UniversalQueue<Integer>(gate);
    Thread victim = new Thread(() -> q.enqueue(42));
    victim.setDaemon(true);
    victim.start();
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      // The victim is frozen before it replayed anything, yet its node won the decide: another
      // thread replays that node and dequeues its item. Preemptive timeout: a blocked call fails.
      assertEquals(42, assertTimeoutPreemptively(Duration.ofSeconds(5), q::dequeue));
    } finally {
      gate.release();
    }
    victim.join(5_000);
    assertFalse(victim.isAlive());
    assertNull(q.dequeue());
  }

  @Test
  void numberingHappensAfterTheNodeIsLinked() throws Exception {
    var gate = new StallTest.Gate("universal.afterDecide", 1);
    var u = new LockFreeUniversal<AtomicLong>(AtomicLong::new, gate);
    Thread victim = new Thread(() -> u.apply(AtomicLong::incrementAndGet));
    victim.setDaemon(true);
    victim.start();
    try {
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
      // Linked but not yet numbered: the number is written after the link, never before.
      assertEquals(1, u.logLength());
      assertFalse(u.sequenceNumbersConsecutive());
    } finally {
      gate.release();
    }
    victim.join(5_000);
    assertFalse(victim.isAlive());
    assertTrue(u.sequenceNumbersConsecutive());
  }

  @Test
  void othersFinishWhileThreadFrozenAfterDecide() {
    var gate = new StallTest.Gate("universal.afterDecide", 1);
    var q = new UniversalQueue<Integer>(gate);
    // The others enqueue and dequeue through the very path the victim is frozen in, so a design
    // that held a lock across the decide would make them time out.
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
  void foreignErrorDoesNotEscapeIntoUnrelatedCall() throws Exception {
    var q = new LockFreeUniversal<ArrayDeque<Integer>>(ArrayDeque::new);
    var owner = new AtomicReference<Throwable>();
    Thread t =
        new Thread(() -> {
          try {
            q.<Object>apply(d -> {
              throw new AssertionError("owner error");
            });
          } catch (Throwable e) {
            owner.set(e);
          }
        });
    t.setDaemon(true);
    t.start();
    t.join(5_000);
    assertTrue(owner.get() instanceof AssertionError);
    // This thread replays the other thread's failed node; its Error belongs to the owner.
    q.apply(d -> {
      d.addLast(5);
      return null;
    });
    assertEquals(Integer.valueOf(5), q.apply(ArrayDeque::removeFirst));
  }

  @Test
  void ownMutateThenThrowIsAppliedOnce() {
    var q = new LockFreeUniversal<ArrayDeque<Integer>>(ArrayDeque::new);
    assertThrows(
        IllegalStateException.class,
        () ->
            q.<Object>apply(d -> {
              d.addLast(1);
              throw new IllegalStateException();
            }));
    // The position advanced before the operation ran, so the failed node is not replayed again.
    assertEquals(Integer.valueOf(1), q.apply(ArrayDeque::size));
  }

  @Test
  void hookFiresOnLostDecideToo() throws Exception {
    var gate = new StallTest.Gate("universal.beforeDecide", 2);
    var afterDecides = new AtomicInteger();
    Hook hook =
        point -> {
          if (point.equals("universal.afterDecide")) {
            afterDecides.incrementAndGet();
          }
          gate.at(point);
        };
    var u = new LockFreeUniversal<AtomicLong>(AtomicLong::new, hook);
    Thread a = new Thread(() -> u.apply(AtomicLong::incrementAndGet));
    Thread b = new Thread(() -> u.apply(AtomicLong::incrementAndGet));
    a.setDaemon(true);
    b.setDaemon(true);
    a.start();
    b.start();
    try {
      // Both found the end of the log empty and are about to propose to the same cell.
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)));
    } finally {
      gate.release();
    }
    a.join(5_000);
    b.join(5_000);
    assertFalse(a.isAlive() || b.isAlive());
    assertEquals(2, u.logLength());
    // Winner: one decide. Loser: a lost decide, then a won one on the next node.
    assertEquals(3, afterDecides.get());
  }

  @Test
  void hookNoneIsAccepted() {
    assertEquals(
        1,
        new LockFreeUniversal<AtomicLong>(AtomicLong::new, Hook.NONE)
            .apply(AtomicLong::incrementAndGet));
  }

  @Test
  void exhaustedReplayerIsToldAndItsCopyIsNotUsedAgain() throws Exception {
    var q = new LockFreeUniversal<ArrayDeque<Integer>>(ArrayDeque::new);
    Thread replayer = Thread.currentThread();
    Function<ArrayDeque<Integer>, Integer> op =
        d -> {
          if (Thread.currentThread() == replayer) {
            // Stands for a replayer that is almost out of stack; the owner's run succeeds.
            throw new StackOverflowError("replayer only");
          }
          d.addLast(7);
          return d.size();
        };
    var owner = new AtomicReference<Object>();
    Thread t = new Thread(() -> owner.set(q.apply(op)));
    t.setDaemon(true);
    t.start();
    t.join(5_000);
    assertEquals(1, owner.get());
    // Swallowing the error would answer from a copy that misses the 7.
    assertThrows(StackOverflowError.class, () -> q.apply(ArrayDeque::size));
    var refused = assertThrows(IllegalStateException.class, () -> q.apply(ArrayDeque::size));
    assertTrue(refused.getCause() instanceof StackOverflowError);
    var other = new AtomicReference<Object>();
    Thread t2 = new Thread(() -> other.set(q.apply(ArrayDeque::size)));
    t2.setDaemon(true);
    t2.start();
    t2.join(5_000);
    assertEquals(1, other.get(), "the other thread's copy is not affected");
  }
}
