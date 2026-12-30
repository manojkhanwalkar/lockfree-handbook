package handbook.ex20_scheduler;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * A unit of work for {@link StealingPool}. Subclass it and override {@link #compute}; optionally
 * override {@link #onChildrenDone} to combine the children's results.
 *
 * <p>A task never waits for its children. {@code compute} forks children with {@link
 * Forker#fork(Task)} and returns at once; the pool counts the unfinished children, and whoever
 * finishes the last one schedules {@code onChildrenDone} (the <em>continuation</em>), which runs as
 * a unit of its own, possibly on another worker. A task with no children has no continuation.
 *
 * <p>A task object is single use: it can be forked (or invoked) once; only a fork that threw
 * because the deque was full gives it back unused. Results written by a child are visible to the
 * parent's continuation, because the last child's decrement of the parent's counter, and the deque
 * hand-over of the continuation, are ordered volatile operations.
 */
public abstract class Task {
  /** What a running task may do: fork children. Valid only during {@link Task#compute}. */
  public interface Forker {
    /**
     * Schedules {@code child} as a child of the running task and returns without waiting for it.
     *
     * <p>Progress: wait-free where the hardware provides fetch-and-add: two fetch-and-adds and one
     * deque push, no loop (the push copies the live items when the worker's deque grows, at most
     * its maximum size). Linearization point: the deque push, that is its volatile write of {@code
     * bottom}; from then on a thief can take the child, and before it the child is already counted
     * in the parent and in the run.
     *
     * @param child a task that was never forked or invoked before
     * @throws IllegalStateException if the child was used before, or the worker's deque is full
     *     ({@code maxQueuedPerWorker}); nothing is scheduled then
     * @throws NullPointerException if {@code child} is null
     */
    void fork(Task child);
  }

  /** Which part of the task a scheduled unit runs. */
  enum Phase {
    /** Run {@link Task#compute}. */
    BODY,
    /** Run {@link Task#onChildrenDone}. */
    CONTINUATION
  }

  /**
   * The task that forked this one, or null for a root. Set once, before the task becomes visible to
   * another thread (fork or invoke), then read-only, so a plain field is safe: the deque push that
   * publishes the task orders it. (A fork whose push failed resets it; nobody saw the task then.)
   */
  Task parent;

  /**
   * The run this task belongs to, or null until it is forked or invoked. Claimed with a CAS (see
   * {@link #claim}), so two threads that use the same task at once cannot both win. Volatile
   * because the claim is the one write that other threads may race with.
   */
  volatile StealingPool.Run run;

  private static final AtomicReferenceFieldUpdater<Task, StealingPool.Run> RUN =
      AtomicReferenceFieldUpdater.newUpdater(Task.class, StealingPool.Run.class, "run");

  /**
   * Unfinished parts: 1 for the body itself, plus 1 per forked child. Whoever brings it to zero
   * finishes the task. Incremented only by the task's own body before the child is visible.
   */
  final AtomicInteger pending = new AtomicInteger(1);

  /**
   * True once the body forked a child. Written by the body thread before it releases its part of
   * {@link #pending}; read by whoever brings it to zero, which is ordered after that release.
   */
  boolean forked;

  /**
   * Which part the next scheduled unit runs. Written only by the thread that brought {@link
   * #pending} to zero, before the continuation is pushed.
   */
  Phase phase = Phase.BODY;

  /**
   * Attaches the task to {@code r} if it was never used; exactly one of any racing callers wins.
   *
   * @param r the run to join
   * @return true if this call attached the task
   */
  final boolean claim(StealingPool.Run r) {
    return RUN.compareAndSet(this, null, r);
  }

  /**
   * The task's main work. Fork children here and return; do not wait for them.
   *
   * @param forker forks children; valid only on the calling thread, only until this method returns
   * @throws Exception any failure; it fails the whole run and reaches the caller of {@link
   *     StealingPool#invoke}
   */
  protected abstract void compute(Forker forker) throws Exception;

  /**
   * Runs once, after {@link #compute} returned and every forked child finished, if the task forked
   * any. Combine the children's results here. The default does nothing. It runs on whichever worker
   * takes the continuation, not necessarily the one that ran {@code compute}.
   *
   * @throws Exception any failure; it fails the whole run
   */
  protected void onChildrenDone() throws Exception {}
}
