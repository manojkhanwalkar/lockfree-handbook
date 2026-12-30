package handbook.ex20_scheduler;

import handbook.common.Backoff;
import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.structures.WorkStealingDeque;
import handbook.common.structures.WorkStealingDeque.Steal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A small fork/join pool. Every worker owns a {@link WorkStealingDeque}: it runs its newest task
 * first and, when idle, steals the oldest task of a random victim. A task never waits for its
 * children; the last child to finish schedules the parent's continuation (see {@link Task}).
 *
 * <pre>
 *   caller --invoke(root)--> inbox ---+
 *                                     v
 *   worker 0: [deque] pop/push    worker 1: [deque]  ...   idle workers steal from the top
 *        run a unit, then: count the next unit, push it, THEN release this unit
 *                                     |
 *                      TerminationDetector (one per run): zero = the run is finished
 * </pre>
 *
 * <p><b>Termination.</b> Each run has a {@link TerminationDetector}. A unit (a task body or a
 * continuation) is counted before it becomes visible and released after it finished, and the
 * release comes <em>after</em> the unit it caused (the parent's continuation) was counted. The
 * wrong order, release first, lets the count touch zero while the continuation is still to be
 * scheduled, and {@link #invoke} would return too early; a test shows it with a deliberately broken
 * pool.
 *
 * <p><b>Progress.</b> Scheduling is lock-free: workers use no locks, a worker frozen inside a task
 * body holds only that body (everything in its deque stays stealable), and the pieces are wait-free
 * (one detector fetch-and-add, one deque push or steal attempt). Task bodies are arbitrary code and
 * may block or loop; a continuation cannot run before all its children did, so one stuck child
 * holds back its ancestors, which is inherent to fork/join. Idle workers back off and pause for a
 * few microseconds at a time; after about {@value #IDLE_ROUNDS_BEFORE_SLEEP} fruitless rounds a
 * worker sleeps 1 ms at a time (so a sleeping worker notices new work up to a millisecond late, and
 * an idle pool costs little CPU, see the guide for the measured number).
 *
 * <p><b>Limits.</b> Each worker's deque holds at most {@code maxQueuedPerWorker} tasks; a {@link
 * Task.Forker#fork} beyond that throws. At most {@value #INBOX_LIMIT} invocations wait to be picked
 * up. A failure in any task fails the run (the first failure wins, the rest of the run's bodies are
 * skipped) and reaches the caller of {@link #invoke}; the pool stays usable.
 */
public final class StealingPool implements AutoCloseable {
  /**
   * Per-worker counters; exact when the pool is quiescent, approximate while it runs. {@code
   * stealsAborted} counts steal attempts that lost a race for the same item.
   *
   * @param worker the worker's index, from 0
   * @param unitsRun task bodies and continuations the worker took, including those skipped after a
   *     failure
   * @param unitsStolen how many units it stole from other workers
   * @param stealsAborted how many of its steal attempts lost a race
   */
  public record WorkerStats(int worker, long unitsRun, long unitsStolen, long stealsAborted) {}

  /** The most invocations that may wait in the inbox, so the inbox is bounded. */
  static final int INBOX_LIMIT = 1024;

  /**
   * How many times the caller of {@code invoke} polls with backoff before it sleeps 1 ms a time.
   */
  private static final int POLLS_BEFORE_SLEEP = 2_000;

  /**
   * How many fruitless rounds (nothing to pop, steal or take) a worker backs off for before it
   * sleeps 1 ms a time.
   */
  static final int IDLE_ROUNDS_BEFORE_SLEEP = 1_000;

  /** The longest wait honoured, so deadline arithmetic cannot overflow (about 146 years). */
  private static final long MAX_WAIT_NANOS = Long.MAX_VALUE / 2;

  /** How long {@link #close()} waits for each worker thread. */
  private static final long CLOSE_JOIN_MILLIS = 5_000L;

  /** The state of one {@link #invoke}: its termination count, first failure and waiting caller. */
  static final class Run {
    /** Counts the run's unfinished units; the run is over when it reaches zero. */
    final TerminationDetector detector = new TerminationDetector();

    /** The first failure of the run, or null while nothing failed. */
    final AtomicReference<Throwable> failure = new AtomicReference<>();

    /**
     * Records the first failure; later ones are dropped.
     *
     * @param t what a task or the caller failed with
     */
    void fail(Throwable t) {
      failure.compareAndSet(null, t);
    }
  }

  private final Worker[] workers;
  private final Thread[] threads;
  // Roots waiting for a worker. Lock-free (a JDK queue); bounded by inboxSize.
  private final ConcurrentLinkedQueue<Task> inbox = new ConcurrentLinkedQueue<>();
  private final AtomicInteger inboxSize = new AtomicInteger();
  private final Hook hook;
  // Teaching switch: release a unit before counting the one it caused. Never set in production.
  private final boolean brokenOrder;
  private final int inboxLimit;
  private volatile boolean closed;
  // Counts the 1 ms sleeps of waiting callers; lets a test see that the sleeping phase was reached.
  private final AtomicLong callerSleeps = new AtomicLong();

  /**
   * Creates a pool and starts its daemon worker threads.
   *
   * @param workerCount the number of workers, at least 1
   */
  public StealingPool(int workerCount) {
    this(workerCount, 1 << 20);
  }

  /**
   * Creates a pool and starts its daemon worker threads.
   *
   * @param workerCount the number of workers, at least 1
   * @param maxQueuedPerWorker the most tasks one worker's deque may hold; a power of two, at least
   *     2
   */
  public StealingPool(int workerCount, int maxQueuedPerWorker) {
    this(workerCount, maxQueuedPerWorker, Hook.NONE, false, INBOX_LIMIT);
  }

  /**
   * Creates a pool with pause points, and optionally the wrong release order (package-private, for
   * the tests and the demo). The hook is also given to the deques, so their pause points work.
   * Pause points: {@code pool.fork.beforePush} (child counted, not yet visible), {@code
   * pool.finish.between} (only when a continuation is being scheduled: between counting it and
   * releasing the finished unit, or, in the broken order, between the release and the counting) and
   * {@code pool.finish.beforePush} (the continuation is counted, not yet pushed; a throwing hook
   * stands for a failing push) and {@code pool.invoke.beforeClaim} (a root is about to be attached
   * to its run).
   *
   * @param workerCount the number of worker threads, at least 1
   * @param maxQueuedPerWorker the most tasks one worker's deque may hold; a power of two, at least
   *     2
   * @param hook the pause points
   * @param brokenOrder true releases a unit before counting the one it caused; for teaching only
   * @param inboxLimit the most invocations that may wait to be picked up
   */
  StealingPool(
      int workerCount, int maxQueuedPerWorker, Hook hook, boolean brokenOrder, int inboxLimit) {
    if (workerCount < 1) {
      throw new IllegalArgumentException("workerCount must be at least 1");
    }
    this.hook = Objects.requireNonNull(hook, "hook");
    this.brokenOrder = brokenOrder;
    this.inboxLimit = inboxLimit;
    this.workers = new Worker[workerCount];
    this.threads = new Thread[workerCount];
    // Build every worker before starting any thread: a thief reads the whole array.
    for (int i = 0; i < workerCount; i++) {
      workers[i] = new Worker(i, maxQueuedPerWorker);
    }
    for (int i = 0; i < workerCount; i++) {
      threads[i] = new Thread(workers[i], "steal-worker-" + i);
      workers[i].thread = threads[i];
      threads[i].setDaemon(true);
    }
    for (Thread t : threads) {
      t.start();
    }
  }

  /**
   * Runs {@code root} and every task it forks, and returns when all of them finished.
   *
   * <p>Progress: blocking for the caller by design (it polls the count, with backoff and then 1 ms
   * sleeps). Submitting is lock-free, not wait-free: one fetch-and-add on the inbox size, then the
   * JDK's {@code ConcurrentLinkedQueue.add}, a CAS retry loop. Linearization point of "the run is
   * finished": the release that brings the run's count to zero.
   *
   * @param root the first task; never forked or invoked before
   * @param timeout how long to wait; on expiry the run is cancelled (its remaining bodies are
   *     skipped) but a body already running cannot be stopped
   * @throws InterruptedException if the caller is interrupted; the run is cancelled
   * @throws TimeoutException if the run did not finish within {@code timeout}
   * @throws CompletionException if a task failed; the cause is the first failure
   * @throws IllegalStateException if the pool is closed, the inbox is full, or the task was used
   */
  public void invoke(Task root, Duration timeout) throws InterruptedException, TimeoutException {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(timeout, "timeout");
    if (closed) {
      throw new IllegalStateException("pool is closed");
    }
    // Before anything is counted or enqueued: a huge timeout must not fail after the run started.
    final long deadline = System.nanoTime() + waitNanos(timeout);
    if (inboxSize.incrementAndGet() > inboxLimit) {
      inboxSize.decrementAndGet();
      throw new IllegalStateException("too many invocations are waiting");
    }
    Run run = new Run();
    hook.at("pool.invoke.beforeClaim");
    // One CAS decides who may use the task: two threads that invoke the same root at once cannot
    // both pass (a check followed by a write would let both through and count the root twice).
    if (!root.claim(run)) {
      inboxSize.decrementAndGet();
      throw new IllegalStateException("task was already forked or invoked");
    }
    // Count the root BEFORE it is visible: the count is 1 from here until the run finishes.
    run.detector.beforeVisible();
    inbox.add(root);
    await(run, timeout, deadline);
    Throwable failure = run.failure.get();
    if (failure != null) {
      throw new CompletionException(failure);
    }
  }

  /** The wait in nanoseconds, capped; a negative or unrepresentable huge negative one is 0. */
  private static long waitNanos(Duration timeout) {
    try {
      return Math.max(0L, Math.min(timeout.toNanos(), MAX_WAIT_NANOS));
    } catch (ArithmeticException tooBig) {
      return timeout.isNegative() ? 0L : MAX_WAIT_NANOS;
    }
  }

  private void await(Run run, Duration timeout, long deadline)
      throws InterruptedException, TimeoutException {
    var backoff = new Backoff(16, 1024);
    int polls = 0;
    // The caller polls the count: spinning and short pauses at first, so a small run returns at
    // once, then 1 ms sleeps, so a long run costs the caller almost nothing.
    while (!run.detector.isDone()) {
      if (Thread.interrupted()) {
        run.fail(new CancellationException("caller interrupted"));
        throw new InterruptedException("interrupted while waiting for the run");
      }
      if (closed) {
        run.fail(new CancellationException("pool closed"));
        throw new IllegalStateException("pool closed during the run");
      }
      if (deadline - System.nanoTime() <= 0) {
        run.fail(new CancellationException("timed out"));
        throw new TimeoutException("run did not finish within " + timeout);
      }
      if (polls++ < POLLS_BEFORE_SLEEP) {
        backoff.backoff();
      } else {
        try {
          callerSleeps.incrementAndGet();
          TimeUnit.MILLISECONDS.sleep(1);
        } catch (InterruptedException e) {
          // Cancel the run and report the interrupt, as the check above does for the other phase.
          run.fail(new CancellationException("caller interrupted"));
          throw e;
        }
      }
    }
  }

  /**
   * Returns each worker's counters: units (task bodies and continuations) handled and units stolen.
   * A unit skipped because its run had already failed counts as handled. The numbers are exact once
   * {@link #invoke} has returned and nothing else runs; while work is running they are approximate
   * (plain fields, each written by one worker). The lost-steal count is atomic, because a thief
   * that lost a race may count it after the run ended.
   *
   * <p>Progress: wait-free (plain reads, no loop over anything but the worker array). No
   * linearization point: a diagnostic, not part of the pool's contract.
   *
   * @return one entry per worker, in worker order
   */
  public List<WorkerStats> stats() {
    List<WorkerStats> result = new ArrayList<>();
    for (Worker w : workers) {
      result.add(new WorkerStats(w.id, w.unitsRun, w.unitsStolen, w.stealsAborted.get()));
    }
    return result;
  }

  /**
   * Returns how many 1 ms sleeps waiting callers made (for tests).
   *
   * @return the total over all {@link #invoke} calls on this pool
   */
  long callerSleeps() {
    return callerSleeps.get();
  }

  /**
   * Returns how many 1 ms idle sleeps the workers made in total (for tests).
   *
   * @return the sum over all workers
   */
  long idleSleeps() {
    long sum = 0;
    for (Worker w : workers) {
      sum += w.idleSleeps.get();
    }
    return sum;
  }

  /**
   * Returns the number of workers. Wait-free, a constant; it has no linearization point.
   *
   * @return the worker count given at construction
   */
  public int workerCount() {
    return workers.length;
  }

  /**
   * Stops the workers and waits briefly for them; a worker inside a long task body may linger.
   * Blocking by design (it joins the worker threads, at most 5 s each). Linearization point: the
   * volatile write of {@code closed}; from then on {@link #invoke} refuses new runs and waiting
   * callers fail.
   */
  @Override
  public void close() {
    closed = true;
    for (Thread t : threads) {
      try {
        t.join(CLOSE_JOIN_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /** One worker thread, its deque, and the {@link Task.Forker} its tasks use. */
  private final class Worker implements Runnable, Task.Forker {
    final int id;
    // Only this worker calls push and pop; every other worker only steals.
    final WorkStealingDeque<Task> deque;
    final Random random;
    final Backoff backoff = new Backoff(16, 1024);
    Thread thread;
    // Plain fields with one writer (this worker); see stats().
    long unitsRun;
    long unitsStolen;
    // Atomic, unlike the two counters above: a lost steal can be counted after the run ended (a
    // thief resumes late), so no ordering through the detector would make a plain read see it.
    final AtomicLong stealsAborted = new AtomicLong();
    // The task whose body is running on this worker, or null. Only this worker touches it.
    private Task current;
    private boolean sawAbort;
    // Consecutive fruitless rounds; past IDLE_ROUNDS_BEFORE_SLEEP the worker sleeps 1 ms a time.
    private int idleRounds;
    final AtomicLong idleSleeps = new AtomicLong();

    Worker(int id, int maxQueued) {
      this.id = id;
      this.deque = new WorkStealingDeque<>(Math.min(32, maxQueued), maxQueued, hook);
      this.random = Config.random("steal-worker-" + id);
    }

    @Override
    public void run() {
      while (!closed) {
        // Own work first: the newest task, which is the one whose data is still in the cache.
        Task unit = deque.pop();
        if (unit == null) {
          unit = findWork();
        }
        if (unit == null) {
          // Nothing anywhere. If a steal only lost a race, work exists: retry at once.
          if (!sawAbort) {
            idle();
          }
          continue;
        }
        backoff.reset();
        idleRounds = 0;
        runUnit(unit);
      }
    }

    /** One fruitless round: back off at first, after sustained idleness sleep 1 ms. */
    private void idle() {
      if (idleRounds < IDLE_ROUNDS_BEFORE_SLEEP) {
        idleRounds++;
        backoff.backoff();
        return;
      }
      idleSleeps.incrementAndGet();
      try {
        TimeUnit.MILLISECONDS.sleep(1);
      } catch (InterruptedException e) {
        // Nobody interrupts a worker on purpose (close() uses the flag); the loop re-checks it.
      }
    }

    /** Looks for a unit outside the own deque: the inbox first, then one pass over the victims. */
    private Task findWork() {
      sawAbort = false;
      Task root = inbox.poll();
      if (root != null) {
        inboxSize.decrementAndGet();
        return root;
      }
      int n = workers.length;
      int start = random.nextInt(n);
      for (int k = 0; k < n; k++) {
        Worker victim = workers[(start + k) % n];
        if (victim == this) {
          continue;
        }
        switch (victim.deque.steal()) {
          case Steal.Stolen<Task> stolen -> {
            unitsStolen++;
            return stolen.item();
          }
          // Someone else took the item we aimed at: work exists, so do not back off afterwards.
          case Steal.Aborted<Task> aborted -> {
            stealsAborted.incrementAndGet();
            sawAbort = true;
          }
          case Steal.Empty<Task> empty -> {}
        }
      }
      return null;
    }

    /** Runs one unit and does its accounting. */
    private void runUnit(Task unit) {
      Run run = unit.run;
      unitsRun++;
      boolean continuation = unit.phase == Task.Phase.CONTINUATION;
      // After a failure the rest of the run's bodies are skipped, but the accounting below still
      // happens: the count must reach zero or the caller would wait for ever.
      if (run.failure.get() == null) {
        try {
          if (continuation) {
            unit.onChildrenDone();
          } else {
            current = unit;
            unit.compute(this);
          }
        } catch (Throwable t) {
          // Throwable on purpose: an Error in a task must not kill the worker and hang the run.
          run.fail(t);
        } finally {
          current = null;
          // A body that caught an interrupt and restored the flag must not leak it: the flag would
          // make the idle sleep fail at once (a busy loop) and break the next run's sleeps.
          Thread.interrupted();
        }
      }
      // The accounting must not kill the worker or skip the release, whatever is thrown: the
      // failure is recorded for the caller and the worker carries on.
      // (bodyFinished and completed only touch atomics and fields, so they cannot throw.)
      Task next = continuation ? completed(unit) : bodyFinished(unit);
      try {
        release(run, next);
      } catch (Throwable t) {
        run.fail(t);
      }
    }

    /** The body returned: release its part of {@code pending}; maybe schedule the continuation. */
    private Task bodyFinished(Task task) {
      // LINEARIZATION POINT of "the body is over": this decrement. If children are still running
      // the last of them will finish the task, so there is nothing more to do here.
      if (task.pending.decrementAndGet() != 0) {
        return null;
      }
      if (!task.forked) {
        // A leaf: nothing to combine, so the task is complete.
        return completed(task);
      }
      // Every child finished before the body did, and this thread is the last one to look.
      task.phase = Task.Phase.CONTINUATION;
      return task;
    }

    /** The task is complete: tell its parent; the child that brings the parent to zero wins. */
    private Task completed(Task task) {
      Task parent = task.parent;
      if (parent == null) {
        // The root: the run ends when the detector reaches zero.
        return null;
      }
      // Hand-over: exactly one decrement of the parent's count sees zero (a child, or the parent's
      // own body); that thread becomes responsible for scheduling the parent's continuation.
      if (parent.pending.decrementAndGet() != 0) {
        return null;
      }
      parent.phase = Task.Phase.CONTINUATION;
      return parent;
    }

    /**
     * Counts {@code next} (if any), makes it visible, then releases the finished unit. The order is
     * the whole point: the count must never touch zero while {@code next} is still to come.
     *
     * <p>The push cannot find the deque full. This unit came from the own deque (a pop freed one
     * slot), from a steal or from the inbox (the own deque was empty then). If its body forked
     * children, {@code next} exists only when all of them finished; thieves take the oldest item
     * first, so by then everything older in this deque is gone too and the deque is empty.
     */
    private void release(Run run, Task next) {
      if (brokenOrder) {
        // WRONG ORDER (teaching only): release first, schedule second.
        run.detector.afterFinished();
        if (next != null) {
          hook.at("pool.finish.between");
          run.detector.beforeVisible();
          deque.push(next);
        }
      } else {
        try {
          if (next != null) {
            // Count the continuation before it is visible, so a thief cannot finish it uncounted.
            run.detector.beforeVisible();
            try {
              hook.at("pool.finish.beforePush");
              deque.push(next);
            } catch (Throwable t) {
              // Not scheduled: take the count back (this unit still holds the run above zero).
              run.detector.afterFinished();
              throw t;
            }
            hook.at("pool.finish.between");
          }
        } catch (Throwable t) {
          // Record the failure BEFORE the release below can bring the count to zero, or the caller
          // could return normally while the failure is still on its way.
          run.fail(t);
        } finally {
          // Only now release the finished unit, even if scheduling threw: the count is at least 1
          // until the run is done. The caller polls the detector, so there is nobody to signal.
          run.detector.afterFinished();
        }
      }
    }

    @Override
    public void fork(Task child) {
      Objects.requireNonNull(child, "child");
      Task parent = current;
      if (parent == null || Thread.currentThread() != thread) {
        throw new IllegalStateException("fork is only valid inside compute, on the worker thread");
      }
      Run run = parent.run;
      if (!child.claim(run)) {
        throw new IllegalStateException("task was already forked or invoked");
      }
      child.parent = parent;
      parent.forked = true;
      // Count the child twice over BEFORE it is visible: in its parent's pending count (so the
      // parent cannot finish without it) and in the run's detector (so the run cannot end).
      parent.pending.incrementAndGet();
      run.detector.beforeVisible();
      hook.at("pool.fork.beforePush");
      try {
        // The push publishes the child; a thief may run and finish it at once.
        deque.push(child);
      } catch (Throwable failed) {
        // Not scheduled (deque full, or any Error): take the counts back. Neither can reach zero,
        // because the parent's body still holds its own part of both.
        run.detector.afterFinished();
        parent.pending.decrementAndGet();
        // The run last: once it is null another thread may claim the child and set its parent.
        child.parent = null;
        child.run = null;
        throw failed;
      }
    }
  }
}
