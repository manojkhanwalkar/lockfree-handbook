package handbook.ex19_deque;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.History;
import handbook.common.Hook;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import handbook.common.structures.WorkStealingDeque;
import handbook.common.structures.WorkStealingDeque.Steal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

// A livelock or a blocked thread must fail a test by name instead of hanging the build. The tests
// run in a separate thread so the timeout also stops a loop that never reaches a blocking call.
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class WorkStealingDequeTest {

  private static final Duration SHORT = Duration.ofSeconds(5);
  private static final Duration STALL = Duration.ofSeconds(8);

  /** A deque whose pause points are live only after {@link #arm()}, so setup never freezes. */
  private static final class Rig {
    final WorkStealingDeque<Integer> deque;
    private final AtomicBoolean armed = new AtomicBoolean();

    Rig(int capacity, int maxCapacity, StallTest.Gate... gates) {
      deque =
          new WorkStealingDeque<>(
              capacity,
              maxCapacity,
              point -> {
                if (armed.get()) {
                  for (StallTest.Gate gate : gates) {
                    gate.at(point);
                  }
                }
              });
    }

    Rig arm() {
      armed.set(true);
      return this;
    }
  }

  /** A daemon helper thread that keeps whatever it throws, so the test thread can rethrow it. */
  private static final class Helper {
    private final Thread thread;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    Helper(String name, Runnable body) {
      thread =
          new Thread(
              () -> {
                try {
                  body.run();
                } catch (Throwable e) {
                  failure.set(e);
                }
              },
              name);
      thread.setDaemon(true);
      thread.start();
    }

    /** Waits for the helper (with a timeout) and rethrows anything it threw. */
    void join() throws InterruptedException {
      thread.join(SHORT.toMillis());
      assertFalse(thread.isAlive(), thread.getName() + " did not finish");
      Throwable e = failure.get();
      if (e != null) {
        throw new AssertionError(thread.getName() + " failed: " + e, e);
      }
    }
  }

  private static WorkStealingDeque<Integer> filled(int capacity, int items) {
    var deque = new WorkStealingDeque<Integer>(capacity);
    for (int i = 0; i < items; i++) {
      deque.push(i);
    }
    return deque;
  }

  private static Steal<Integer> stolen(int item) {
    return new Steal.Stolen<>(item);
  }

  private static Steal<Integer> empty() {
    return new Steal.Empty<>();
  }

  private static Steal<Integer> aborted() {
    return new Steal.Aborted<>();
  }

  // ---- Sequential behaviour ----

  @Test
  void ownerEndIsLastInFirstOut() {
    var deque = filled(4, 3);
    assertEquals(2, deque.pop());
    assertEquals(1, deque.pop());
    assertEquals(0, deque.pop());
    assertNull(deque.pop());
  }

  @Test
  void thiefEndIsFirstInFirstOut() {
    var deque = filled(4, 3);
    assertEquals(stolen(0), deque.steal());
    assertEquals(stolen(1), deque.steal());
    assertEquals(stolen(2), deque.steal());
    assertEquals(empty(), deque.steal());
  }

  @Test
  void bothEndsMeetWithoutLosingOrRepeating() {
    var deque = filled(4, 5);
    assertEquals(stolen(0), deque.steal());
    assertEquals(4, deque.pop());
    assertEquals(stolen(1), deque.steal());
    assertEquals(3, deque.pop());
    assertEquals(1, deque.size());
    assertEquals(2, deque.pop());
    assertNull(deque.pop());
    assertEquals(empty(), deque.steal());
  }

  @Test
  void emptyDequeAnswersNullAndEmptyAndStaysUsable() {
    var deque = new WorkStealingDeque<Integer>(4);
    assertNull(deque.pop());
    assertNull(deque.pop());
    assertEquals(empty(), deque.steal());
    assertEquals(0, deque.size());
    deque.push(9);
    assertEquals(1, deque.size());
    assertEquals(9, deque.pop());
  }

  @Test
  void popOnDequeThievesEmptiedRestoresBottom() {
    // Two steals leave top == bottom == 2. A pop on that empty deque lowers bottom to 1, sees
    // top 2, and must put bottom back; otherwise the next push lands below top and is lost.
    var deque = filled(4, 2);
    assertEquals(stolen(0), deque.steal());
    assertEquals(stolen(1), deque.steal());
    assertNull(deque.pop());
    assertEquals(0, deque.size());
    deque.push(5);
    assertEquals(1, deque.size());
    assertEquals(5, deque.pop());
  }

  @Test
  void nullItemsAreRejected() {
    var deque = new WorkStealingDeque<Integer>(4);
    assertThrows(NullPointerException.class, () -> deque.push(null));
    assertEquals(0, deque.size());
    assertThrows(NullPointerException.class, () -> new Steal.Stolen<Integer>(null));
  }

  @Test
  void constructorRejectsBadArguments() {
    assertThrows(IllegalArgumentException.class, () -> new WorkStealingDeque<Integer>(3));
    assertThrows(IllegalArgumentException.class, () -> new WorkStealingDeque<Integer>(1));
    assertThrows(IllegalArgumentException.class, () -> new WorkStealingDeque<Integer>(0));
    assertThrows(
        IllegalArgumentException.class, () -> new WorkStealingDeque<Integer>(8, 4, Hook.NONE));
    assertThrows(
        IllegalArgumentException.class, () -> new WorkStealingDeque<Integer>(4, 24, Hook.NONE));
    assertThrows(
        IllegalArgumentException.class,
        () -> new WorkStealingDeque<Integer>(4, 1 << 31, Hook.NONE));
    assertThrows(NullPointerException.class, () -> new WorkStealingDeque<Integer>(4, 8, null));
    assertEquals(32, new WorkStealingDeque<Integer>().capacity());
  }

  @Test
  void bufferDoublesWhenFullAndKeepsEveryItemInOrder() {
    var deque = new WorkStealingDeque<Integer>(4);
    for (int i = 0; i < 4; i++) {
      deque.push(i);
    }
    assertEquals(4, deque.capacity());
    deque.push(4);
    assertEquals(8, deque.capacity());
    for (int i = 5; i < 20; i++) {
      deque.push(i);
    }
    assertEquals(32, deque.capacity());
    assertEquals(20, deque.size());
    for (int i = 0; i < 20; i++) {
      assertEquals(stolen(i), deque.steal());
    }
  }

  @Test
  void growthCopiesOnlyTheLiveItemsWhenTopHasMoved() {
    // Move top and bottom far past the capacity, then fill and grow: the live range t..b-1 is
    // not 0..n-1, so a copy that starts or stops in the wrong place loses or invents items.
    var deque = new WorkStealingDeque<Integer>(4);
    for (int i = 0; i < 1_000; i++) {
      deque.push(i);
      assertEquals(stolen(i), deque.steal());
    }
    for (int i = 1_000; i < 1_004; i++) {
      deque.push(i);
    }
    assertEquals(4, deque.capacity());
    deque.push(1_004);
    assertEquals(8, deque.capacity());
    // Drain with pop: a slot the copy dropped comes back as null, which fails an assertion here
    // (a dropped slot read by steal would only throw from the null check).
    for (int i = 1_004; i >= 1_000; i--) {
      assertEquals(i, deque.pop(), "item " + i + " after growth");
    }
    assertNull(deque.pop());
    assertEquals(empty(), deque.steal());
  }

  @Test
  void fullDequeRejectsPushAndKeepsItsItems() {
    var deque = new WorkStealingDeque<Integer>(2, 4, Hook.NONE);
    for (int i = 0; i < 4; i++) {
      deque.push(i);
    }
    assertEquals(4, deque.capacity());
    assertThrows(IllegalStateException.class, () -> deque.push(99));
    assertEquals(4, deque.size());
    assertEquals(3, deque.pop());
    deque.push(7);
    assertEquals(7, deque.pop());
    assertEquals(stolen(0), deque.steal());
  }

  // ---- Deterministic races for the last item (pause points) ----

  @Test
  void popWinsTheLastItemAndThiefIsAborted() throws InterruptedException {
    var gate = new StallTest.Gate("deque.steal.beforeCas", 1);
    var rig = new Rig(4, 16, gate);
    rig.deque.push(7);
    rig.arm();
    var result = new AtomicReference<Steal<Integer>>();
    var thief = new Helper("thief", () -> result.set(rig.deque.steal()));
    try {
      assertTrue(gate.awaitFrozen(SHORT), "the thief did not reach its CAS");
      assertEquals(7, rig.deque.pop());
    } finally {
      gate.release();
    }
    thief.join();
    assertEquals(aborted(), result.get());
    assertEquals(0, rig.deque.size());
  }

  @Test
  void thiefWinsTheLastItemAndPopReturnsNull() throws InterruptedException {
    // The thief wins only if it read bottom before the owner lowered it, so: the thief freezes
    // after its reads; the owner pops and freezes before its CAS; the thief resumes and wins.
    var readGate = new StallTest.Gate("deque.steal.afterBuffer", 1);
    var casGate = new StallTest.Gate("deque.pop.beforeCas", 1);
    var rig = new Rig(4, 16, readGate, casGate);
    rig.deque.push(8);
    rig.arm();
    var stolenResult = new AtomicReference<Steal<Integer>>();
    var popResult = new AtomicReference<Integer>(-1);
    var thief = new Helper("thief", () -> stolenResult.set(rig.deque.steal()));
    Helper owner = null;
    try {
      assertTrue(readGate.awaitFrozen(SHORT), "the thief did not reach its read");
      owner = new Helper("owner", () -> popResult.set(rig.deque.pop()));
      assertTrue(casGate.awaitFrozen(SHORT), "the owner did not reach its CAS");
      readGate.release();
      thief.join();
      assertEquals(stolen(8), stolenResult.get());
    } finally {
      readGate.release();
      casGate.release();
    }
    owner.join();
    assertNull(popResult.get());
    // The owner's lost CAS must leave bottom at top; a new item is then found again.
    assertEquals(0, rig.deque.size());
    rig.deque.push(9);
    assertEquals(1, rig.deque.size());
    assertEquals(9, rig.deque.pop());
  }

  @Test
  void stealDuringPopOfTheLastItemMayReportEmpty() throws InterruptedException {
    // Documented behaviour: pop lowers bottom before its CAS, so a thief that starts in that
    // window sees no item, although the item is still returned to the owner.
    var gate = new StallTest.Gate("deque.pop.afterBottom", 1);
    var rig = new Rig(4, 16, gate);
    rig.deque.push(3);
    rig.arm();
    var popResult = new AtomicReference<Integer>();
    var owner = new Helper("owner", () -> popResult.set(rig.deque.pop()));
    try {
      assertTrue(gate.awaitFrozen(SHORT), "the owner did not reach the pause point");
      assertEquals(empty(), rig.deque.steal());
    } finally {
      gate.release();
    }
    owner.join();
    assertEquals(3, popResult.get());
  }

  @Test
  void thiefLosingToAnotherThiefIsAbortedEvenThoughItemsRemain() throws InterruptedException {
    var gate = new StallTest.Gate("deque.steal.beforeCas", 1);
    var rig = new Rig(4, 16, gate);
    rig.deque.push(0);
    rig.deque.push(1);
    rig.arm();
    var first = new AtomicReference<Steal<Integer>>();
    var slow = new Helper("slow-thief", () -> first.set(rig.deque.steal()));
    try {
      assertTrue(gate.awaitFrozen(SHORT), "the slow thief did not reach its CAS");
      // The gate only freezes its first arrival, so this second thief runs straight through.
      assertEquals(stolen(0), rig.deque.steal());
    } finally {
      gate.release();
    }
    slow.join();
    assertEquals(aborted(), first.get());
    assertEquals(1, rig.deque.size());
    assertEquals(stolen(1), rig.deque.steal());
  }

  @Test
  void slowThiefReadingTheOldBufferStillGetsItsItem() throws InterruptedException {
    var gate = new StallTest.Gate("deque.steal.afterBuffer", 1);
    var rig = new Rig(4, 64, gate);
    rig.deque.push(0);
    rig.deque.push(1);
    rig.arm();
    var result = new AtomicReference<Steal<Integer>>();
    var thief = new Helper("thief", () -> result.set(rig.deque.steal()));
    try {
      assertTrue(gate.awaitFrozen(SHORT), "the thief did not reach the pause point");
      // The thief holds the 4-slot buffer. Grow twice, so the old buffer is long replaced.
      for (int i = 2; i < 12; i++) {
        rig.deque.push(i);
      }
      assertEquals(16, rig.deque.capacity());
    } finally {
      gate.release();
    }
    thief.join();
    assertEquals(stolen(0), result.get());
    for (int i = 1; i < 12; i++) {
      assertEquals(stolen(i), rig.deque.steal());
    }
  }

  @Test
  void thiefThatReadTopBeforeGrowReadsTheNewBuffer() throws InterruptedException {
    var gate = new StallTest.Gate("deque.steal.afterTop", 1);
    var rig = new Rig(4, 64, gate);
    rig.deque.push(0);
    rig.arm();
    var result = new AtomicReference<Steal<Integer>>();
    var thief = new Helper("thief", () -> result.set(rig.deque.steal()));
    try {
      assertTrue(gate.awaitFrozen(SHORT), "the thief did not reach the pause point");
      for (int i = 1; i < 10; i++) {
        rig.deque.push(i);
      }
    } finally {
      gate.release();
    }
    thief.join();
    assertEquals(stolen(0), result.get());
    assertEquals(9, rig.deque.size());
  }

  // ---- Stall tests: a frozen thread must not stop the others ----

  @Test
  void frozenThievesDoNotStopTheOwner() {
    var gate = new StallTest.Gate("deque.steal.beforeCas", 2);
    var rig = new Rig(4, 1 << 20, gate);
    for (int i = 0; i < 10; i++) {
      rig.deque.push(i);
    }
    rig.arm();
    var ownerDone = new AtomicInteger();
    boolean ok =
        StallTest.othersFinish(
            gate,
            2,
            id -> rig.deque.steal(),
            1,
            id -> {
              // Grows the buffer several times and pops the lot, with two thieves stuck mid-steal.
              for (int i = 100; i < 20_000; i++) {
                rig.deque.push(i);
              }
              while (rig.deque.pop() != null) {
                ownerDone.incrementAndGet();
              }
            },
            STALL,
            STALL);
    assertTrue(ok, "the owner was blocked by frozen thieves");
    assertTrue(ownerDone.get() > 19_000, "the owner popped only " + ownerDone.get());
  }

  @Test
  void ownerFrozenInTheMiddleOfGrowDoesNotStopThieves() {
    var gate = new StallTest.Gate("deque.push.afterGrow", 1);
    var rig = new Rig(4, 64, gate);
    for (int i = 0; i < 4; i++) {
      rig.deque.push(i);
    }
    rig.arm();
    var stolenCount = new AtomicInteger();
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> rig.deque.push(4),
            3,
            id -> {
              for (int i = 0; i < 2_000; i++) {
                if (rig.deque.steal() instanceof Steal.Stolen<Integer>) {
                  stolenCount.incrementAndGet();
                }
              }
            },
            STALL,
            STALL);
    assertTrue(ok, "thieves were blocked by an owner frozen in push");
    // The four old items are visible to thieves; the item whose push is frozen is not.
    assertEquals(4, stolenCount.get());
  }

  @Test
  void ownerFrozenInPopDoesNotStopThievesTakingTheOtherItems() throws InterruptedException {
    var gate = new StallTest.Gate("deque.pop.afterBottom", 1);
    var rig = new Rig(8, 64, gate);
    for (int i = 0; i < 5; i++) {
      rig.deque.push(i);
    }
    rig.arm();
    var stolenCount = new AtomicInteger();
    var popResult = new AtomicReference<Integer>();
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> popResult.set(rig.deque.pop()),
            3,
            id -> {
              for (int i = 0; i < 2_000; i++) {
                if (rig.deque.steal() instanceof Steal.Stolen<Integer>) {
                  stolenCount.incrementAndGet();
                }
              }
            },
            STALL,
            STALL);
    assertTrue(ok, "thieves were blocked by an owner frozen in pop");
    // Index 4 was reserved by the frozen pop; the other four are free to take.
    assertEquals(4, stolenCount.get());
    assertEquals(4, popResult.get());
  }

  // ---- Concurrent invariants ----

  /** One round: an owner and {@code thieves} thieves, every item must be taken exactly once. */
  private static void runRound(int round, int items, int thieves) {
    var deque = new WorkStealingDeque<Integer>(4);
    var taken = new AtomicIntegerArray(items);
    var ownerDone = new AtomicBoolean();
    var ownerPops = new AtomicInteger();
    var thiefTakes = new AtomicInteger();
    Workers.run(
        thieves + 1,
        Duration.ofSeconds(30),
        id -> {
          if (id == 0) {
            Random random = Config.random("deque-owner-" + round);
            // A different push/pop mix each round: from steal-heavy to pop-heavy.
            int popOneIn = 1 + round % 5;
            for (int i = 0; i < items; i++) {
              deque.push(i);
              if (random.nextInt(popOneIn + 1) == 0) {
                Integer item = deque.pop();
                if (item != null) {
                  taken.incrementAndGet(item);
                  ownerPops.incrementAndGet();
                }
              }
            }
            for (Integer item = deque.pop(); item != null; item = deque.pop()) {
              taken.incrementAndGet(item);
              ownerPops.incrementAndGet();
            }
            ownerDone.set(true);
            return;
          }
          int previous = -1;
          while (true) {
            boolean finished = ownerDone.get();
            Steal<Integer> result = deque.steal();
            if (result instanceof Steal.Stolen<Integer> s) {
              // top only grows, so the items one thief takes come out in push order.
              assertTrue(s.item() > previous, "thief " + id + " went back to " + s.item());
              previous = s.item();
              taken.incrementAndGet(s.item());
              thiefTakes.incrementAndGet();
            } else if (result instanceof Steal.Empty<Integer> && finished) {
              return;
            } else {
              Thread.onSpinWait();
            }
          }
        });
    for (int i = 0; i < items; i++) {
      assertEquals(1, taken.get(i), "round " + round + ": item " + i + " taken " + taken.get(i));
    }
    assertEquals(items, ownerPops.get() + thiefTakes.get());
    assertEquals(0, deque.size());
  }

  @Test
  @Timeout(value = 240, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void everyItemIsTakenExactlyOnceOverManyRounds() {
    System.out.println("seed " + Config.seed());
    int thieves = Math.max(2, Config.threads() - 1);
    for (int round = 0; round < 20; round++) {
      runRound(round, 200_000, thieves);
    }
  }

  @Test
  void oneItemRacedByPopAndStealIsTakenByExactlyOne() {
    int rounds = 50_000;
    var deque = new WorkStealingDeque<Integer>(4);
    var start = new CyclicBarrier(2);
    var end = new CyclicBarrier(2);
    var popped = new AtomicReference<Integer>();
    var thiefResult = new AtomicReference<Steal<Integer>>();
    var winsByPop = new AtomicInteger();
    Workers.run(
        2,
        Duration.ofSeconds(60),
        id -> {
          for (int i = 0; i < rounds; i++) {
            if (id == 0) {
              deque.push(i);
            }
            await(start);
            if (id == 0) {
              popped.set(deque.pop());
            } else {
              thiefResult.set(deque.steal());
            }
            await(end);
            if (id == 0) {
              boolean popWon = popped.get() != null;
              boolean stealWon = thiefResult.get() instanceof Steal.Stolen<Integer>;
              assertTrue(
                  popWon ^ stealWon, "round " + i + ": pop=" + popped + " steal=" + thiefResult);
              if (popWon) {
                winsByPop.incrementAndGet();
                assertEquals(i, popped.get());
              } else {
                assertEquals(stolen(i), thiefResult.get());
              }
              assertEquals(0, deque.size());
            }
            // Nobody reads the shared results for round i+1 before both are done with round i.
            await(start);
          }
        });
    assertTrue(
        winsByPop.get() > 0 && winsByPop.get() < rounds,
        "both pop and the thief should win some rounds; pop won "
            + winsByPop.get()
            + " of "
            + rounds);
  }

  private static void await(CyclicBarrier barrier) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException | BrokenBarrierException | TimeoutException e) {
      throw new AssertionError("barrier failed: " + e, e);
    }
  }

  // ---- Linearizability against a relaxed sequential model ----

  record Push(int value) {}

  record Pop() {}

  record Steals() {}

  /**
   * The sequential model. The state is the list of items, oldest first. A pop takes the last item
   * (or answers null on an empty list), a stolen item must be the first. Empty and Aborted take
   * nothing, so they are always legal: the deque documents that a steal may report either one while
   * the owner is in a pop of the last item, or when another thief wins.
   */
  private static final LinChecker.Model<List<Integer>> MODEL =
      new LinChecker.Model<>() {
        @Override
        public List<Integer> init() {
          return List.of();
        }

        @Override
        public Optional<List<Integer>> step(List<Integer> state, Object op, Object result) {
          if (op instanceof Push p) {
            var next = new ArrayList<>(state);
            next.add(p.value());
            return Optional.of(List.copyOf(next));
          }
          if (op instanceof Pop) {
            if (state.isEmpty()) {
              return result == null ? Optional.of(state) : Optional.empty();
            }
            if (!state.get(state.size() - 1).equals(result)) {
              return Optional.empty();
            }
            return Optional.of(List.copyOf(state.subList(0, state.size() - 1)));
          }
          if (result instanceof Steal.Stolen<?> s) {
            if (state.isEmpty() || !state.get(0).equals(s.item())) {
              return Optional.empty();
            }
            return Optional.of(List.copyOf(state.subList(1, state.size())));
          }
          return Optional.of(state);
        }
      };

  @Test
  void historiesOfOwnerAndThievesAreLinearizable() {
    int histories = 2_000;
    for (int h = 0; h < histories; h++) {
      var deque = new WorkStealingDeque<Integer>(2);
      var history = new History(3);
      int round = h;
      Workers.run(
          3,
          Duration.ofSeconds(20),
          id -> {
            Random random = Config.random("lin-" + round + "-" + id);
            for (int call = 0; call < 5; call++) {
              if (id == 0) {
                int value = call;
                if (random.nextBoolean()) {
                  history.record(
                      0,
                      new Push(value),
                      () -> {
                        deque.push(value);
                        return true;
                      });
                } else {
                  history.record(0, new Pop(), deque::pop);
                }
              } else {
                history.record(id, new Steals(), deque::steal);
              }
            }
          });
      assertTrue(
          LinChecker.isLinearizable(history.calls(), MODEL),
          "history " + h + " is not linearizable: " + history.calls());
    }
  }

  private static History.Call call(int thread, Object op, Object result, long from, long to) {
    return new History.Call(thread, op, result, from, to);
  }

  @Test
  void theModelRejectsIllegalHistories() {
    // Pop returns the oldest item instead of the newest.
    var wrongEnd =
        List.of(
            call(0, new Push(1), true, 1, 2),
            call(0, new Push(2), true, 3, 4),
            call(0, new Pop(), 1, 5, 6));
    assertFalse(LinChecker.isLinearizable(wrongEnd, MODEL));
    // The same item is stolen twice.
    var twice =
        List.of(
            call(0, new Push(1), true, 1, 2),
            call(1, new Steals(), stolen(1), 3, 4),
            call(2, new Steals(), stolen(1), 5, 6));
    assertFalse(LinChecker.isLinearizable(twice, MODEL));
    // The item is both popped and stolen.
    var both =
        List.of(
            call(0, new Push(1), true, 1, 2),
            call(0, new Pop(), 1, 3, 4),
            call(1, new Steals(), stolen(1), 5, 6));
    assertFalse(LinChecker.isLinearizable(both, MODEL));
    // A legal one is accepted, so the checker is not simply rejecting everything.
    var legal =
        List.of(
            call(0, new Push(1), true, 1, 2),
            call(1, new Steals(), stolen(1), 3, 4),
            call(0, new Pop(), null, 5, 6));
    assertTrue(LinChecker.isLinearizable(legal, MODEL));
  }
}
