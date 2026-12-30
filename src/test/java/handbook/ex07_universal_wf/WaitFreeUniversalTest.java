package handbook.ex07_universal_wf;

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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class WaitFreeUniversalTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(30);

  record Enq(int value) {}

  record Deq() {}

  /** Sequential queue model: the state is the immutable list of items, oldest first. */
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

  private static WaitFreeUniversal<ArrayDeque<Integer>, Integer> queue(int n) {
    return new WaitFreeUniversal<>(n, ArrayDeque::new);
  }

  private static Integer enqueue(WaitFreeUniversal<ArrayDeque<Integer>, Integer> q, int me, int v) {
    return q.apply(
        me,
        s -> {
          s.add(v);
          return v;
        });
  }

  private static Integer dequeue(WaitFreeUniversal<ArrayDeque<Integer>, Integer> q, int me) {
    return q.apply(me, ArrayDeque::poll);
  }

  @Test
  void sequentialBehaviourMatchesTheWrappedObject() {
    assertTimeoutPreemptively(
        TIMEOUT,
        () -> {
          var q = queue(2);
          assertNull(dequeue(q, 0));
          for (int i = 0; i < 50; i++) {
            enqueue(q, i % 2, i);
          }
          // Two different threads see the one log: order is the order of the calls.
          for (int i = 0; i < 50; i++) {
            assertEquals(i, dequeue(q, (i + 1) % 2));
          }
          assertNull(dequeue(q, 1));
        });
  }

  @Test
  void soloCallNeedsOneIteration() {
    assertTimeoutPreemptively(
        TIMEOUT,
        () -> {
          var q = queue(4);
          enqueue(q, 2, 1);
          assertEquals(1, q.lastIterations(2));
          assertEquals(0, q.lastIterations(0));
        });
  }

  @Test
  void anOperationThatThrowsIsLoggedOnceAndNobodyDriftsOrFails() {
    assertTimeoutPreemptively(
        TIMEOUT,
        () -> {
          var q = queue(2);
          // Thread 1 pops an empty deque: the op throws for its caller only.
          assertThrows(NoSuchElementException.class, () -> q.apply(1, ArrayDeque::pop));
          enqueue(q, 0, 1);
          enqueue(q, 0, 2);
          // Thread 1 replays 1 and 2 first, then its own op, which changes the state and throws.
          assertThrows(
              IllegalStateException.class,
              () ->
                  q.apply(
                      1,
                      s -> {
                        s.add(99);
                        throw new IllegalStateException("boom");
                      }));
          // Thread 0 replays the throwing node as someone else's: no exception, no double apply.
          enqueue(q, 0, 3);
          // Thread 1 must not replay 1, 2 or 99 a second time.
          List<Integer> seenByThread1 = new ArrayList<>();
          for (Integer got = dequeue(q, 1); got != null; got = dequeue(q, 1)) {
            seenByThread1.add(got);
          }
          assertEquals(List.of(1, 2, 99, 3), seenByThread1);
          enqueue(q, 0, 4);
          assertEquals(4, dequeue(q, 1));
        });
  }

  @Test
  void positionsPastTwoToThe31DoNotWrap() {
    assertTimeoutPreemptively(
        TIMEOUT,
        () -> {
          int threads = 3;
          // Start just below the int range's end; 200 calls per thread cross it.
          var q =
              new WaitFreeUniversal<ArrayDeque<Integer>, Integer>(
                  threads, ArrayDeque::new, Hook.NONE, Integer.MAX_VALUE - 50L);
          var worst = new AtomicInteger();
          Workers.run(
              threads,
              Duration.ofSeconds(20),
              id -> {
                for (int i = 0; i < 200; i++) {
                  enqueue(q, id, id * 1000 + i);
                  worst.accumulateAndGet(q.lastIterations(id), Math::max);
                }
              });
          int total = 0;
          while (dequeue(q, 0) != null) {
            total++;
          }
          assertEquals(threads * 200, total);
          assertTrue(worst.get() <= threads + 1, "a call needed " + worst + " > n + 1 iterations");
        });
  }

  @Test
  void rejectsBadArguments() {
    assertThrows(IllegalArgumentException.class, () -> queue(0));
    var q = queue(2);
    assertThrows(IllegalArgumentException.class, () -> q.apply(2, ArrayDeque::poll));
    assertThrows(IllegalArgumentException.class, () -> q.apply(-1, ArrayDeque::poll));
    assertThrows(NullPointerException.class, () -> q.apply(0, null));
    assertThrows(NullPointerException.class, () -> new WaitFreeUniversal<>(1, null));
  }

  @Test
  void slotsArePaddedAtBothEnds() {
    assertEquals(WaitFreeUniversal.STRIDE, WaitFreeUniversal.slot(0));
    assertEquals(WaitFreeUniversal.STRIDE, WaitFreeUniversal.slot(5) - WaitFreeUniversal.slot(4));
    // Far end: a full stride of padding after the last thread's cell.
    var q = queue(4);
    assertTrue(q.capacity() >= WaitFreeUniversal.slot(3) + WaitFreeUniversal.STRIDE);
  }

  @Test
  void linearizableAsQueue() {
    assertTimeoutPreemptively(
        TIMEOUT,
        () ->
            LinChecker.stress(
                2_000,
                4,
                5,
                "ex07-queue",
                () -> {
                  var q = queue(4);
                  var slots = new Slots(4);
                  // The checker's threads are anonymous; give each its number on first use.
                  var mine = ThreadLocal.withInitial(slots::register);
                  return op ->
                      op instanceof Enq e
                          ? enqueue(q, mine.get(), e.value())
                          : dequeue(q, mine.get());
                },
                r -> r.nextBoolean() ? new Enq(r.nextInt(100)) : new Deq(),
                MODEL));
  }

  @Test
  void nothingLostAndEveryCallWithinTheBound() {
    int threads = Config.threads();
    int per = 2_000;
    var q = queue(threads);
    var conservation = new Conservation<Integer>();
    var worst = new AtomicInteger();
    assertTimeoutPreemptively(
        TIMEOUT,
        () ->
            Workers.run(
                threads,
                Duration.ofSeconds(25),
                id -> {
                  for (int i = 0; i < per; i++) {
                    int item = id * per + i;
                    conservation.in(item);
                    enqueue(q, id, item);
                    worst.accumulateAndGet(q.lastIterations(id), Math::max);
                    Integer got = dequeue(q, id);
                    worst.accumulateAndGet(q.lastIterations(id), Math::max);
                    if (got != null) {
                      conservation.out(got);
                    }
                  }
                }));
    List<Integer> leftover = new ArrayList<>();
    for (Integer got = dequeue(q, 0); got != null; got = dequeue(q, 0)) {
      leftover.add(got);
    }
    conservation.check(leftover);
    assertTrue(worst.get() <= threads + 1, "a call needed " + worst + " > n + 1 iterations");
  }

  @Test
  void slowThreadStillFinishesWithinTheBound() {
    int threads = Math.max(4, Config.threads());
    var slow = new AtomicBoolean();
    var q =
        new WaitFreeUniversal<ArrayDeque<Integer>, Integer>(
            threads,
            ArrayDeque::new,
            point -> {
              // Thread 0 yields at every decision: it keeps falling behind the others.
              if (point.equals("universal.afterDecide")
                  && Thread.currentThread().getName().equals("slow")) {
                slow.set(true);
                for (int i = 0; i < 200; i++) {
                  Thread.onSpinWait();
                }
              }
            });
    var worst = new AtomicInteger();
    assertTimeoutPreemptively(
        TIMEOUT,
        () ->
            Workers.run(
                threads,
                Duration.ofSeconds(25),
                id -> {
                  if (id == 0) {
                    Thread.currentThread().setName("slow");
                  }
                  for (int i = 0; i < 1_000; i++) {
                    enqueue(q, id, i);
                    worst.accumulateAndGet(q.lastIterations(id), Math::max);
                  }
                }));
    assertTrue(slow.get(), "the slow hook never ran");
    assertTrue(worst.get() <= threads + 1, "a call needed " + worst + " > n + 1 iterations");
  }

  /**
   * The victim is frozen right after announcing. Other threads' calls must append the victim's
   * operation for it: a later call by them sees its marker in the state while the victim is still
   * frozen. A lock around apply (the mutant) makes the others wait for the victim, so they time
   * out.
   */
  @Test
  void frozenAfterAnnounceIsHelpedByOthers() {
    int others = 3;
    var gate = new StallTest.Gate("universal.afterAnnounce", 1);
    var q = new WaitFreeUniversal<ArrayDeque<Integer>, Integer>(others + 1, ArrayDeque::new, gate);
    var sawMarker = new AtomicBoolean();
    boolean finished =
        assertTimeoutPreemptively(
            TIMEOUT,
            () ->
                StallTest.othersFinish(
                    gate,
                    1,
                    id -> enqueue(q, id, -1),
                    others,
                    id -> {
                      for (int i = 0; i < 500; i++) {
                        enqueue(q, id, i);
                      }
                      // The victim is still frozen here: its marker can only be in the log
                      // because someone else appended its node.
                      Integer present = q.apply(id, s -> s.contains(-1) ? 1 : 0);
                      if (present == 1) {
                        sawMarker.set(true);
                      }
                    },
                    Duration.ofSeconds(10)));
    assertTrue(finished, "the others did not finish while a thread was frozen");
    assertTrue(sawMarker.get(), "the frozen thread's operation was not helped into the log");
  }

  @Test
  void frozenAfterDecideBlocksNobody() {
    int others = 3;
    var gate = new StallTest.Gate("universal.afterDecide", 1);
    var q = new WaitFreeUniversal<ArrayDeque<Integer>, Integer>(others + 1, ArrayDeque::new, gate);
    boolean finished =
        assertTimeoutPreemptively(
            TIMEOUT,
            () ->
                StallTest.othersFinish(
                    gate,
                    1,
                    id -> enqueue(q, id, -1),
                    others,
                    id -> {
                      for (int i = 0; i < 500; i++) {
                        enqueue(q, id, i);
                      }
                    },
                    Duration.ofSeconds(10)));
    assertTrue(finished, "the others did not finish while a thread was frozen after deciding");
    assertFalse(q.apply(0, s -> s.isEmpty() ? 1 : 0) == 1);
  }

  @Test
  void foreignErrorDoesNotEscapeIntoUnrelatedCall() throws Exception {
    var q = queue(2);
    var owner = new AtomicReference<Throwable>();
    Thread t =
        new Thread(() -> {
          try {
            q.apply(
                1,
                d -> {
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
    q.apply(
        0,
        d -> {
          d.addLast(5);
          return null;
        });
    assertEquals(Integer.valueOf(5), q.apply(0, ArrayDeque::removeFirst));
  }

  @Test
  void exhaustedReplayerIsToldAndItsCopyIsNotUsedAgain() throws Exception {
    var q = new WaitFreeUniversal<ArrayDeque<Integer>, Integer>(2, ArrayDeque::new);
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
    Thread t = new Thread(() -> owner.set(q.apply(1, op)));
    t.setDaemon(true);
    t.start();
    t.join(5_000);
    assertEquals(1, owner.get());
    // Swallowing the error would answer from a copy that misses the 7.
    assertThrows(StackOverflowError.class, () -> q.apply(0, ArrayDeque::size));
    var refused = assertThrows(IllegalStateException.class, () -> q.apply(0, ArrayDeque::size));
    assertTrue(refused.getCause() instanceof StackOverflowError);
    var other = new AtomicReference<Object>();
    Thread t2 = new Thread(() -> other.set(q.apply(1, ArrayDeque::size)));
    t2.setDaemon(true);
    t2.start();
    t2.join(5_000);
    assertEquals(1, other.get(), "the other thread's copy is not affected");
  }
}
