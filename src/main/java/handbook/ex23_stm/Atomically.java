package handbook.ex23_stm;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * Runs transaction bodies atomically, retrying aborted attempts.
 *
 * <p>An instance fixes the contention manager and the hook, so tests can use several at once; the
 * spec's {@code Atomically.run(...)} is {@code atomically.run(...)} here. All instances share one
 * set of transactional objects safely, because the policy lives in each transaction.
 *
 * <p><b>Progress: obstruction-free.</b> A transaction that runs alone finishes. Two transactions
 * can keep aborting each other, so progress is not guaranteed under contention; the contention
 * manager makes that unlikely, not impossible. To avoid retrying forever, {@link #run} gives up
 * after {@code maxAttempts} aborted attempts with {@link ContentionException}. The bound counts
 * attempts, not time: it does not help if one {@link ContentionManager#abortOther} call keeps
 * answering false for the same owner (see that method).
 *
 * <p>The guide is {@code docs/ex23_stm.md}.
 */
public final class Atomically {
  /** The default bound on attempts per call. */
  public static final int DEFAULT_MAX_ATTEMPTS = 10_000;

  /** Thrown when a body was aborted {@code maxAttempts} times in a row. */
  public static final class ContentionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param attempts how many aborted attempts were made
     */
    ContentionException(int attempts) {
      super("gave up after " + attempts + " aborted attempts");
    }
  }

  private final ContentionManager manager;
  private final Hook hook;
  private final int maxAttempts;
  private final boolean recheck;

  /** One counter for every instance, so transaction ids are unique in the process and ordered. */
  private static final AtomicLong IDS = new AtomicLong();

  private final LongAdder commits = new LongAdder();
  private final LongAdder aborts = new LongAdder();

  /** Creates an instance with {@link Polite}, no hook and {@link #DEFAULT_MAX_ATTEMPTS}. */
  public Atomically() {
    this(new Polite(), Hook.NONE, DEFAULT_MAX_ATTEMPTS);
  }

  /**
   * Creates an instance with {@code manager}, no hook and the default attempt bound.
   *
   * @param manager decides conflicts
   * @throws NullPointerException if {@code manager} is null
   */
  public Atomically(ContentionManager manager) {
    this(manager, Hook.NONE, DEFAULT_MAX_ATTEMPTS);
  }

  /**
   * Creates an instance.
   *
   * @param manager decides conflicts
   * @param hook receives {@code stm.afterOpen} and {@code stm.beforeCommit}
   * @param maxAttempts the most attempts one call makes before giving up
   * @throws NullPointerException if {@code manager} or {@code hook} is null
   * @throws IllegalArgumentException if {@code maxAttempts} is less than 1
   */
  public Atomically(ContentionManager manager, Hook hook, int maxAttempts) {
    this(manager, hook, maxAttempts, true);
  }

  /**
   * As above; {@code recheck} false is the teaching variant that omits the status re-check of open,
   * both the one before asking the manager (step 2) and the one after taking ownership (step 4).
   *
   * @param manager decides conflicts
   * @param hook the pause points
   * @param maxAttempts the most attempts one call makes, at least 1
   * @param recheck false skips the status re-checks; for teaching only
   */
  Atomically(ContentionManager manager, Hook hook, int maxAttempts, boolean recheck) {
    this.manager = Objects.requireNonNull(manager, "manager");
    this.hook = Objects.requireNonNull(hook, "hook");
    if (maxAttempts < 1) {
      throw new IllegalArgumentException("maxAttempts must be at least 1: " + maxAttempts);
    }
    this.maxAttempts = maxAttempts;
    this.recheck = recheck;
  }

  /**
   * Runs {@code body} as one atomic step and returns its result. The body may run several times
   * (once per attempt), so it must have no effects outside transactional objects, or only
   * repeatable ones. Obstruction-free; the linearization point of a call that returns normally is
   * the successful commit CAS of its last attempt.
   *
   * <p>If the body throws, that attempt is aborted, nothing it wrote becomes visible, and the
   * exception propagates unchanged without a retry.
   *
   * <p>A body that has been aborted notices at its next {@link TxObject#open} or at commit. A body
   * that loops without opening anything keeps running on a stale but consistent view until then; it
   * must not loop forever on that view.
   *
   * @param body the transaction; reads and writes shared state only through {@link TxObject#open}
   * @param <T> the type of the body's result
   * @return what the committed attempt of {@code body} returned
   * @throws NullPointerException if {@code body} is null
   * @throws IllegalStateException if called from inside a transaction (no nesting)
   * @throws ContentionException if every one of {@code maxAttempts} attempts was aborted
   */
  public <T> T run(Supplier<T> body) {
    Objects.requireNonNull(body, "body");
    if (Transaction.current() != null) {
      throw new IllegalStateException("Atomically.run cannot be nested");
    }
    for (int attempt = 0; attempt < maxAttempts; attempt++) {
      Transaction tx = begin();
      try {
        T result = tx.within(body);
        if (tx.commit()) {
          commits.increment();
          return result;
        }
      } catch (TransactionAbortedException e) {
        // Aborted by a rival and noticed by the body: nothing to undo, drafts are private.
      } catch (Throwable t) {
        // The user's code failed: abort so none of its writes can ever be seen, and propagate.
        tx.abort();
        throw t;
      }
      // Reaching here means this attempt was aborted (by the CAS failing or by the exception).
      tx.abort();
      aborts.increment();
      if (attempt + 1 < maxAttempts) {
        manager.beforeRetry(attempt);
      }
    }
    throw new ContentionException(maxAttempts);
  }

  /**
   * Starts an attempt without running a body; tests drive transactions by hand with it.
   *
   * @return a new active transaction; it is not the thread's current one
   */
  Transaction begin() {
    return new Transaction(IDS.incrementAndGet(), manager, hook, recheck);
  }

  /**
   * Returns the number of committed transactions.
   *
   * @return how many {@link #run} calls on this instance committed
   */
  public long commits() {
    return commits.sum();
  }

  /**
   * Returns the number of aborted attempts (retries).
   *
   * @return how many attempts of {@link #run} ended aborted; an attempt whose body threw another
   *     exception is not counted
   */
  public long aborts() {
    return aborts.sum();
  }
}
