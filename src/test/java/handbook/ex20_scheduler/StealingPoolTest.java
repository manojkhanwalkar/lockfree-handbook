package handbook.ex20_scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class StealingPoolTest {
  private static final Duration LIMIT = Duration.ofSeconds(30);
  private static final Duration SHORT = Duration.ofSeconds(10);

  /** A task whose body runs a lambda; no children. */
  private static Task leaf(Runnable body) {
    return new Task() {
      @Override
      protected void compute(Forker forker) {
        body.run();
      }
    };
  }

  /** A task that forks {@code children} leaves running {@code body}, then runs {@code after}. */
  private static Task parentOf(int children, Runnable body, Runnable after) {
    return new Task() {
      @Override
      protected void compute(Forker forker) {
        for (int i = 0; i < children; i++) {
          forker.fork(leaf(body));
        }
      }

      @Override
      protected void onChildrenDone() {
        after.run();
      }
    };
  }

  private static void invokeOrFail(StealingPool pool, Task root) {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          pool.invoke(root, SHORT);
        });
  }

  // ---------- results match a sequential run ----------

  @Test
  void parallelSortMatchesTheSequentialSort() throws Exception {
    Random random = Config.random("pool-sort");
    int[] sizes = {
      0,
      1,
      2,
      Workloads.SORT_CUTOFF,
      Workloads.SORT_CUTOFF + 1,
      3 * Workloads.SORT_CUTOFF + 7,
      200_000
    };
    try (var pool = new StealingPool(Config.threads())) {
      for (int size : sizes) {
        int[] data = random.ints(size, -1_000, 1_000).toArray();
        int[] expected = data.clone();
        Arrays.sort(expected);
        assertTimeoutPreemptively(LIMIT, () -> Workloads.parallelSort(pool, data, SHORT));
        assertTrue(Arrays.equals(expected, data), "size " + size + " differs from Arrays.sort");
      }
    }
  }

  @Test
  void queensMatchTheKnownSolutionCounts() throws Exception {
    long[] known = {1, 0, 0, 2, 10, 4, 40, 92, 352, 724};
    try (var pool = new StealingPool(Config.threads())) {
      for (int n = 1; n <= known.length; n++) {
        int size = n;
        long solutions =
            assertTimeoutPreemptively(LIMIT, () -> Workloads.queens(pool, size, SHORT));
        assertEquals(known[n - 1], solutions, n + " queens");
      }
    }
    try (var pool = new StealingPool(1)) {
      assertThrows(IllegalArgumentException.class, () -> Workloads.queens(pool, 0, SHORT), "n = 0");
      assertThrows(
          IllegalArgumentException.class, () -> Workloads.queens(pool, 31, SHORT), "n = 31");
    }
  }

  // ---------- every task runs exactly once ----------

  /** A binary tree of tasks numbered like a heap; every body and continuation counts itself. */
  private static final class Node extends Task {
    private final int id;
    private final int size;
    private final AtomicIntegerArray bodies;
    private final AtomicIntegerArray continuations;

    Node(int id, int size, AtomicIntegerArray bodies, AtomicIntegerArray continuations) {
      this.id = id;
      this.size = size;
      this.bodies = bodies;
      this.continuations = continuations;
    }

    @Override
    protected void compute(Forker forker) {
      bodies.incrementAndGet(id);
      for (int child = 2 * id + 1; child <= 2 * id + 2 && child < size; child++) {
        forker.fork(new Node(child, size, bodies, continuations));
      }
    }

    @Override
    protected void onChildrenDone() {
      continuations.incrementAndGet(id);
    }
  }

  @Test
  void everyBodyAndContinuationRunsExactlyOnce() throws Exception {
    int size = 20_000;
    var bodies = new AtomicIntegerArray(size);
    var continuations = new AtomicIntegerArray(size);
    try (var pool = new StealingPool(Config.threads())) {
      invokeOrFail(pool, new Node(0, size, bodies, continuations));
      long units = 0;
      long stolen = 0;
      for (StealingPool.WorkerStats s : pool.stats()) {
        units += s.unitsRun();
        stolen += s.unitsStolen();
        assertTrue(s.unitsStolen() <= s.unitsRun(), "a worker cannot steal more than it ran");
      }
      int internal = size / 2;
      for (int id = 0; id < size; id++) {
        assertEquals(1, bodies.get(id), "body " + id);
        assertEquals(id < internal ? 1 : 0, continuations.get(id), "continuation " + id);
      }
      assertEquals(size + internal, units, "every unit is counted by exactly one worker");
      assertTrue(stolen <= units);
    }
  }

  // ---------- termination ----------

  @Test
  void thousandTinyJobsTerminateAndCombine() throws Exception {
    try (var pool = new StealingPool(Config.threads())) {
      for (int job = 0; job < 1_000; job++) {
        var ran = new AtomicInteger();
        var seenByContinuation = new AtomicInteger(-1);
        Task root = parentOf(3, ran::incrementAndGet, () -> seenByContinuation.set(ran.get()));
        invokeOrFail(pool, root);
        assertEquals(3, ran.get(), "job " + job);
        assertEquals(3, seenByContinuation.get(), "the continuation ran after all children");
        assertTrue(root.run.detector.isDone(), "job " + job + " must end at zero");
      }
    }
  }

  @Test
  void concurrentInvokersEachGetTheirOwnResult() throws Exception {
    int callers = 4;
    int jobsEach = 250;
    try (var pool = new StealingPool(Config.threads())) {
      Workers.run(
          callers,
          LIMIT,
          id -> {
            for (int job = 0; job < jobsEach; job++) {
              var ran = new AtomicInteger();
              var combined = new AtomicInteger();
              pool.invoke(parentOf(5, ran::incrementAndGet, () -> combined.set(ran.get())), SHORT);
              assertEquals(5, combined.get(), "caller " + id + " job " + job);
            }
          });
    }
  }

  @Test
  void idlePoolIsReusableAfterBeingIdle() throws Exception {
    try (var pool = new StealingPool(2)) {
      var ran = new AtomicInteger();
      invokeOrFail(pool, leaf(ran::incrementAndGet));
      invokeOrFail(pool, leaf(ran::incrementAndGet));
      assertEquals(2, ran.get());
      assertEquals(2, pool.workerCount());
    }
  }

  // ---------- failures reach the caller and do not hang the pool ----------

  private static Throwable failureOf(StealingPool pool, Task root) {
    return assertTimeoutPreemptively(
        LIMIT,
        () -> assertThrows(CompletionException.class, () -> pool.invoke(root, SHORT)).getCause());
  }

  @Test
  void exceptionInChildReachesTheCallerAndThePoolKeepsWorking() throws Exception {
    try (var pool = new StealingPool(Config.threads())) {
      var failing = new AtomicBoolean();
      Task root =
          new Task() {
            @Override
            protected void compute(Forker forker) {
              for (int i = 0; i < 200; i++) {
                int n = i;
                forker.fork(
                    leaf(() -> {
                      if (n == 137) {
                        failing.set(true);
                        throw new IllegalArgumentException("task 137");
                      }
                    }));
              }
            }
          };
      Throwable cause = failureOf(pool, root);
      assertTrue(failing.get());
      assertInstanceOf(IllegalArgumentException.class, cause);
      assertEquals("task 137", cause.getMessage());
      assertTrue(root.run.detector.isDone(), "accounting must still reach zero");
      assertEquals(724, assertTimeoutPreemptively(LIMIT, () -> Workloads.queens(pool, 10, SHORT)));
    }
  }

  @Test
  void exceptionInTheRootBodyReachesTheCaller() throws Exception {
    try (var pool = new StealingPool(2)) {
      Throwable cause =
          failureOf(
              pool,
              leaf(() -> {
                throw new IllegalStateException("root");
              }));
      assertInstanceOf(IllegalStateException.class, cause);
    }
  }

  @Test
  void exceptionInContinuationReachesTheCaller() throws Exception {
    try (var pool = new StealingPool(2)) {
      Throwable cause =
          failureOf(
              pool,
              parentOf(
                  3,
                  () -> {},
                  () -> {
                    throw new UnsupportedOperationException("continuation");
                  }));
      assertInstanceOf(UnsupportedOperationException.class, cause);
    }
  }

  @Test
  void errorInTaskReachesTheCallerToo() throws Exception {
    try (var pool = new StealingPool(2)) {
      Throwable cause =
          failureOf(
              pool,
              leaf(() -> {
                throw new AssertionError("error in task");
              }));
      assertInstanceOf(AssertionError.class, cause);
    }
  }

  @Test
  void whenTheRunHasFailedLaterBodiesAreSkipped() throws Exception {
    // One worker, so the order is fixed: the root forks a failing child and a second child. The
    // pool pops the newest first, so the second child, forked last, runs first and fails; the
    // first child, popped afterwards, must be skipped.
    try (var pool = new StealingPool(1)) {
      var skippedRan = new AtomicBoolean();
      Task root =
          new Task() {
            @Override
            protected void compute(Forker forker) {
              forker.fork(leaf(() -> skippedRan.set(true)));
              forker.fork(
                  leaf(() -> {
                    throw new IllegalStateException("first to run");
                  }));
            }
          };
      Throwable cause = failureOf(pool, root);
      assertEquals("first to run", cause.getMessage());
      assertFalse(skippedRan.get(), "a body after the failure must not run");
      assertTrue(root.run.detector.isDone());
    }
  }

  @Test
  void fullDequeFailsTheForkAndKeepsTheAccounting() throws Exception {
    // One worker with room for 4 queued tasks. The worker is inside the root's body, so nothing
    // leaves the deque: the root's fifth fork cannot be queued and must be taken back cleanly.
    try (var pool = new StealingPool(1, 4)) {
      var childRan = new AtomicBoolean();
      Task root =
          new Task() {
            @Override
            protected void compute(Forker forker) {
              for (int i = 0; i < 10; i++) {
                forker.fork(leaf(() -> childRan.set(true)));
              }
            }
          };
      Throwable cause = failureOf(pool, root);
      assertInstanceOf(IllegalStateException.class, cause);
      assertTrue(cause.getMessage().contains("full"), cause.getMessage());
      assertTrue(root.run.detector.isDone(), "the undone fork must not leave the count above zero");
      var ran = new AtomicInteger();
      invokeOrFail(pool, parentOf(3, ran::incrementAndGet, ran::incrementAndGet));
      assertEquals(4, ran.get(), "the pool must still work");
    }
  }

  // ---------- misuse of the API ----------

  @Test
  void taskCanBeUsedOnlyOnce() throws Exception {
    try (var pool = new StealingPool(2)) {
      Task root = leaf(() -> {});
      invokeOrFail(pool, root);
      assertThrows(IllegalStateException.class, () -> pool.invoke(root, SHORT));
      // Forking a task that was already forked fails inside the body and so fails the run.
      Task shared = leaf(() -> {});
      Task twice =
          new Task() {
            @Override
            protected void compute(Forker forker) {
              forker.fork(shared);
              forker.fork(shared);
            }
          };
      assertInstanceOf(IllegalStateException.class, failureOf(pool, twice));
    }
  }

  @Test
  void forkIsRejectedOutsideComputeAndOnOtherThreads() throws Exception {
    try (var pool = new StealingPool(2)) {
      var kept = new AtomicReference<Task.Forker>();
      var otherThread = new AtomicReference<Throwable>();
      Task root =
          new Task() {
            @Override
            protected void compute(Forker forker) throws Exception {
              kept.set(forker);
              Thread t =
                  new Thread(
                      () -> {
                        try {
                          forker.fork(leaf(() -> {}));
                        } catch (Throwable e) {
                          otherThread.set(e);
                        }
                      },
                      "forking-elsewhere");
              t.setDaemon(true);
              t.start();
              t.join(5_000);
              assertFalse(t.isAlive());
              assertThrows(NullPointerException.class, () -> forker.fork(null));
            }
          };
      invokeOrFail(pool, root);
      assertInstanceOf(IllegalStateException.class, otherThread.get());
      // The body has returned: a kept forker has no running task to attach a child to.
      assertThrows(IllegalStateException.class, () -> kept.get().fork(leaf(() -> {})));
    }
  }

  @Test
  void constructorAndInvokeRejectBadArguments() {
    assertThrows(IllegalArgumentException.class, () -> new StealingPool(0));
    assertThrows(IllegalArgumentException.class, () -> new StealingPool(1, 3));
    try (var pool = new StealingPool(1)) {
      assertThrows(NullPointerException.class, () -> pool.invoke(null, SHORT));
      assertThrows(NullPointerException.class, () -> pool.invoke(leaf(() -> {}), null));
    }
  }

  // ---------- timeouts, interrupts, close ----------

  /** A root that stops at {@code gate} until it is released. */
  private static Task blockedAt(StallTest.Gate gate) {
    return leaf(() -> gate.at("blocked"));
  }

  @Test
  void timedOutRunIsCancelledAndThePoolRecovers() throws Exception {
    try (var pool = new StealingPool(2)) {
      var gate = new StallTest.Gate("blocked", 1);
      var later = new AtomicBoolean();
      Task root =
          new Task() {
            @Override
            protected void compute(Forker forker) {
              forker.fork(leaf(() -> later.set(true)));
              gate.at("blocked");
            }
          };
      try {
        assertThrows(TimeoutException.class, () -> pool.invoke(root, Duration.ofMillis(600)));
        assertTrue(gate.awaitFrozen(SHORT));
      } finally {
        gate.release();
      }
      assertTimeoutPreemptively(LIMIT, () -> awaitZero(root));
      invokeOrFail(pool, leaf(() -> {}));
    }
  }

  private static void awaitZero(Task root) throws InterruptedException {
    while (!root.run.detector.isDone()) {
      Thread.onSpinWait();
    }
  }

  @Test
  void anInterruptedCallerStopsWaitingAndCancelsTheRun() throws Exception {
    try (var pool = new StealingPool(1)) {
      var gate = new StallTest.Gate("blocked", 1);
      Task root = blockedAt(gate);
      Thread.currentThread().interrupt();
      try {
        assertThrows(InterruptedException.class, () -> pool.invoke(root, LIMIT));
        assertFalse(Thread.currentThread().isInterrupted(), "the interrupt was consumed");
      } finally {
        Thread.interrupted();
        gate.release();
      }
      assertTimeoutPreemptively(LIMIT, () -> awaitZero(root));
    }
  }

  @Test
  void callerInterruptedWhileSleepingStopsWaiting() throws Exception {
    // A run that never finishes until released. After 400 ms the caller is certainly past its
    // spinning phase (2,000 polls of at most about 50 microseconds) and is sleeping in 1 ms steps.
    try (var pool = new StealingPool(1)) {
      var gate = new StallTest.Gate("blocked", 1);
      Task root = blockedAt(gate);
      var failure = new AtomicReference<Throwable>();
      Thread caller = daemonCaller(pool, root, failure);
      try {
        assertTrue(gate.awaitFrozen(SHORT));
        long until = System.nanoTime() + Duration.ofMillis(400).toNanos();
        while (System.nanoTime() - until < 0) {
          Thread.onSpinWait();
        }
        caller.interrupt();
        caller.join(SHORT.toMillis());
        assertFalse(caller.isAlive(), "the interrupted caller must stop waiting");
        assertInstanceOf(InterruptedException.class, failure.get());
      } finally {
        gate.release();
      }
      assertTimeoutPreemptively(LIMIT, () -> awaitZero(root));
    }
  }

  @Test
  void closingThePoolFailsWaitingCallersAndLaterInvokes() throws Exception {
    var pool = new StealingPool(1);
    var gate = new StallTest.Gate("blocked", 1);
    Task root = blockedAt(gate);
    var failure = new AtomicReference<Throwable>();
    Thread caller =
        new Thread(
            () -> {
              try {
                pool.invoke(root, LIMIT);
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "caller");
    caller.setDaemon(true);
    caller.start();
    try {
      assertTrue(gate.awaitFrozen(SHORT));
      // Close from another thread while the root body is stuck: close() joins the worker for up
      // to its limit, so it runs on its own thread and the gate is released in the finally block.
      Thread closer = new Thread(pool::close, "closer");
      closer.setDaemon(true);
      closer.start();
      caller.join(SHORT.toMillis());
      assertFalse(caller.isAlive(), "the waiting caller must notice the close");
      assertInstanceOf(IllegalStateException.class, failure.get());
    } finally {
      gate.release();
    }
    assertThrows(IllegalStateException.class, () -> pool.invoke(leaf(() -> {}), SHORT));
    pool.close();
  }

  @Test
  void closeKeepsTheInterruptFlagIfInterruptedWhileJoining() {
    var pool = new StealingPool(1);
    Thread.currentThread().interrupt();
    pool.close();
    assertTrue(Thread.interrupted(), "close must restore the interrupt flag");
    pool.close();
  }

  @Test
  void theInboxIsBounded() throws Exception {
    var gate = new StallTest.Gate("blocked", 1);
    try (var pool = new StealingPool(1, 4, Hook.NONE, false, 2)) {
      // The only worker is stuck in the first root, so the next roots stay in the inbox.
      Task first = blockedAt(gate);
      Task queued1 = leaf(() -> {});
      Task queued2 = leaf(() -> {});
      var firstFailure = new AtomicReference<Throwable>();
      Thread firstCaller =
          new Thread(
              () -> {
                try {
                  pool.invoke(first, LIMIT);
                } catch (Throwable t) {
                  firstFailure.set(t);
                }
              },
              "first-caller");
      firstCaller.setDaemon(true);
      firstCaller.start();
      try {
        assertTrue(gate.awaitFrozen(SHORT));
        assertThrows(TimeoutException.class, () -> pool.invoke(queued1, Duration.ofMillis(5)));
        assertThrows(TimeoutException.class, () -> pool.invoke(queued2, Duration.ofMillis(5)));
        assertThrows(IllegalStateException.class, () -> pool.invoke(leaf(() -> {}), SHORT));
      } finally {
        gate.release();
      }
      firstCaller.join(SHORT.toMillis());
      assertFalse(firstCaller.isAlive());
      assertEquals(null, firstFailure.get());
      // Wait until the worker drained the queued, cancelled roots, so the inbox has room again.
      assertTimeoutPreemptively(
          LIMIT,
          () -> {
            awaitZero(queued1);
            awaitZero(queued2);
          });
      invokeOrFail(pool, leaf(() -> {}));
    }
  }

  // ---------- progress: a frozen worker, pause points ----------

  @Test
  void workerFrozenInsideTaskBodyDoesNotStopTheOthers() throws Exception {
    // The root forks 300 leaves onto its worker's deque and then freezes inside its own body. The
    // other workers reach those leaves only by stealing from the frozen worker's deque, so the
    // test fails if stealing needed anything the frozen worker holds. It cannot show that a task
    // that the frozen worker is itself running makes progress: nothing can.
    int leaves = 300;
    var gate = new StallTest.Gate("root.frozen", 1);
    var leavesDone = new CountDownLatch(leaves);
    try (var pool = new StealingPool(Config.threads())) {
      Task root =
          new Task() {
            @Override
            protected void compute(Forker forker) {
              for (int i = 0; i < leaves; i++) {
                forker.fork(leaf(leavesDone::countDown));
              }
              gate.at("root.frozen");
            }
          };
      var failure = new AtomicReference<Throwable>();
      var returned = new AtomicBoolean();
      Thread caller =
          new Thread(
              () -> {
                try {
                  pool.invoke(root, LIMIT);
                  returned.set(true);
                } catch (Throwable t) {
                  failure.set(t);
                }
              },
              "caller");
      caller.setDaemon(true);
      caller.start();
      try {
        assertTrue(gate.awaitFrozen(SHORT), "the root never reached its freeze point");
        assertTrue(
            leavesDone.await(10, TimeUnit.SECONDS),
            "the other workers did not finish the frozen worker's queued tasks");
        assertFalse(returned.get(), "invoke cannot return while the root body is frozen");
      } finally {
        gate.release();
      }
      caller.join(SHORT.toMillis());
      assertFalse(caller.isAlive(), "the caller did not finish");
      assertEquals(null, failure.get());
      assertTrue(returned.get());
      List<StealingPool.WorkerStats> stats = pool.stats();
      long stolen = stats.stream().mapToLong(StealingPool.WorkerStats::unitsStolen).sum();
      assertTrue(stolen >= leaves, "all " + leaves + " leaves were stolen, got " + stolen);
    }
  }

  @Test
  void childIsCountedBeforeItBecomesVisible() throws Exception {
    // One worker frozen at the pause point between "count the child" and "push the child". The
    // count must already include both the root's body and the child.
    var gate = new StallTest.Gate("pool.fork.beforePush", 1);
    var ran = new AtomicBoolean();
    Task root =
        new Task() {
          @Override
          protected void compute(Forker forker) {
            forker.fork(leaf(() -> ran.set(true)));
          }
        };
    try (var pool = new StealingPool(1, 4, gate, false, 4)) {
      var failure = new AtomicReference<Throwable>();
      Thread caller = daemonCaller(pool, root, failure);
      try {
        assertTrue(gate.awaitFrozen(SHORT));
        assertEquals(2, root.run.detector.outstanding(), "root body + the child, not yet pushed");
        assertEquals(2, root.pending.get(), "the parent's own part plus one child");
        assertFalse(ran.get());
      } finally {
        gate.release();
      }
      caller.join(SHORT.toMillis());
      assertFalse(caller.isAlive());
      assertEquals(null, failure.get());
      assertTrue(ran.get());
    }
  }

  private static long abortedSteals(StealingPool pool) {
    return pool.stats().stream().mapToLong(StealingPool.WorkerStats::stealsAborted).sum();
  }

  private static Thread daemonCaller(
      StealingPool pool, Task root, AtomicReference<Throwable> failure) {
    Thread caller =
        new Thread(
            () -> {
              try {
                pool.invoke(root, LIMIT);
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "caller");
    caller.setDaemon(true);
    caller.start();
    return caller;
  }

  // ---------- the termination pitfall ----------

  @Test
  void countingTheContinuationBeforeReleasingKeepsTheCountAboveZero() throws Exception {
    Demo.PitfallResult result = assertTimeoutPreemptively(LIMIT, () -> Demo.pitfall(false));
    assertEquals(2, result.countAtGap(), "the finished child and the new continuation");
    assertFalse(result.callerReturnedEarly(), "invoke must not return while the gap is open");
    assertTrue(result.continuationRanBeforeReturn(), "the continuation must run first");
  }

  @Test
  void releasingBeforeCountingTouchesZeroAndInvokeReturnsTooEarly() throws Exception {
    Demo.PitfallResult result = assertTimeoutPreemptively(LIMIT, () -> Demo.pitfall(true));
    assertEquals(0, result.countAtGap(), "the count touched zero with a continuation to come");
    assertTrue(result.callerReturnedEarly(), "invoke saw zero and returned");
    assertFalse(result.continuationRanBeforeReturn(), "the continuation had not run yet");
  }

  // ---------- losing a steal race ----------

  @Test
  void thiefThatLosesTheRaceForItemCountsAbortedSteal() throws Exception {
    // The first thief to read an item freezes just before its CAS (a pause point of the deque).
    // Another thief takes that same oldest item first, so when the frozen thief resumes its CAS
    // must fail: an aborted steal, which the pool counts and survives.
    var gate = new StallTest.Gate("deque.steal.beforeCas", 1);
    var thiefsLeaf = new CountDownLatch(1);
    var holdOwner = new StallTest.Gate("owner.hold", 1);
    try (var pool = new StealingPool(3, 64, gate, false, 4)) {
      Task root =
          new Task() {
            @Override
            protected void compute(Forker forker) {
              for (int i = 0; i < 4; i++) {
                forker.fork(leaf(thiefsLeaf::countDown));
              }
              // Hold the owner here, so only thieves can take the items.
              holdOwner.at("owner.hold");
            }
          };
      var failure = new AtomicReference<Throwable>();
      Thread caller = daemonCaller(pool, root, failure);
      try {
        assertTrue(gate.awaitFrozen(SHORT), "no thief reached its CAS");
        assertTrue(
            thiefsLeaf.await(10, TimeUnit.SECONDS), "the second thief did not take the item");
      } finally {
        gate.release();
        holdOwner.release();
      }
      caller.join(SHORT.toMillis());
      assertFalse(caller.isAlive());
      assertEquals(null, failure.get());
      // The frozen thief counts its lost steal after it resumes, which can be after invoke
      // returned (it takes no part in the run's count), so wait for it, with a timeout.
      assertTimeoutPreemptively(
          SHORT,
          () -> {
            while (abortedSteals(pool) < 1) {
              Thread.onSpinWait();
            }
          });
      long aborted = abortedSteals(pool);
      assertTrue(aborted >= 1, "the frozen thief must have lost its CAS, aborted = " + aborted);
    }
  }
}
