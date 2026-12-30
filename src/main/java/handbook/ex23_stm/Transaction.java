package handbook.ex23_stm;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * One attempt of an atomic block. Its whole fate is one atomic reference: {@link Status#ACTIVE},
 * then exactly one move to {@link Status#COMMITTED} or {@link Status#ABORTED}, never back.
 *
 * <p>Every object the transaction has opened points to a locator naming this transaction as its
 * owner, so the single status change makes all of those versions current (commit) or discards all
 * of them (abort) at the same instant. Any thread may abort an active transaction; only the owning
 * thread commits it. A transaction belongs to one thread: it is the "current" transaction of the
 * thread that runs its body, found through a thread-local, and the body must not hand it to other
 * threads.
 */
public final class Transaction {
  /** The three states of a transaction; the only moves are ACTIVE to COMMITTED or to ABORTED. */
  public enum Status {
    /** Still running; its new versions are not visible to anyone else. */
    ACTIVE,
    /** Finished; every new version it wrote is now the current version. */
    COMMITTED,
    /** Finished without effect; every old version it replaced is current again. */
    ABORTED
  }

  /** Holds the transaction whose body is running on this thread, if any. */
  private static final ThreadLocal<Transaction> CURRENT = new ThreadLocal<>();

  /** The owner named by every object's first locator: a transaction that committed long ago. */
  private static final Transaction GENESIS =
      new Transaction(0, new Aggressive(), Hook.NONE, true, Status.COMMITTED);

  private final long id;
  private final ContentionManager manager;
  private final Hook hook;
  private final boolean recheck;

  /**
   * The status. Written only by compareAndSet from ACTIVE (so the first writer wins and the value
   * never changes again); read by any thread, which is why it is atomic.
   */
  private final AtomicReference<Status> status;

  /**
   * Creates an active transaction.
   *
   * @param id the attempt's number
   * @param manager decides what to do when it meets another owner
   * @param hook the pause points
   * @param recheck false skips the status re-checks of open; for teaching only
   */
  Transaction(long id, ContentionManager manager, Hook hook, boolean recheck) {
    this(id, manager, hook, recheck, Status.ACTIVE);
  }

  private Transaction(
      long id, ContentionManager manager, Hook hook, boolean recheck, Status initial) {
    this.id = id;
    this.manager = manager;
    this.hook = hook;
    this.recheck = recheck;
    this.status = new AtomicReference<>(initial);
  }

  /**
   * Returns the transaction whose body runs on the calling thread, or null outside one.
   *
   * @return the current transaction, or null
   */
  public static Transaction current() {
    return CURRENT.get();
  }

  /**
   * Returns the shared committed transaction named by every object's first locator.
   *
   * @return the genesis transaction, id 0
   */
  static Transaction genesis() {
    return GENESIS;
  }

  /**
   * Returns this attempt's number; ids come from one process-wide counter, so they are unique and a
   * smaller id started earlier.
   *
   * @return the attempt's number
   */
  public long id() {
    return id;
  }

  /**
   * Returns the status. Wait-free: one volatile read, which is the linearization point.
   *
   * @return the current status; ACTIVE can change at any moment, COMMITTED and ABORTED are final
   */
  public Status status() {
    return status.get();
  }

  /**
   * Returns true while the transaction can still commit. Wait-free: one volatile read.
   *
   * @return false once it has committed or aborted
   */
  public boolean isActive() {
    return status.get() == Status.ACTIVE;
  }

  /**
   * Aborts this transaction if it is still active. Wait-free: one CAS, with no loop.
   *
   * <p>Any thread may call it; a contention manager calls it on the owner of an object it needs.
   * The linearization point is the CAS when it succeeds: from then on none of this transaction's
   * writes can ever become visible. If the transaction already committed, the CAS fails and the
   * commit stands.
   *
   * @return true if this call moved it from ACTIVE to ABORTED
   */
  public boolean abort() {
    // The CAS races with the owner's commit CAS and other aborters; exactly one of them wins.
    return status.compareAndSet(Status.ACTIVE, Status.ABORTED);
  }

  /**
   * Commits: makes every write of this transaction visible at once. Wait-free: one CAS.
   *
   * <p>Hook point {@code stm.beforeCommit} runs first, so a test can freeze the owner just before
   * its commit CAS. LINEARIZATION POINT of the whole transaction when the CAS succeeds.
   *
   * @return true if committed, false if somebody aborted this transaction first
   */
  boolean commit() {
    hook.at("stm.beforeCommit");
    // LINEARIZATION POINT: every locator this transaction owns now reads as "new version".
    return status.compareAndSet(Status.ACTIVE, Status.COMMITTED);
  }

  /**
   * Returns the policy used when this transaction meets another owner.
   *
   * @return the contention manager
   */
  ContentionManager manager() {
    return manager;
  }

  /**
   * Returns the pause points of this transaction.
   *
   * @return the hook
   */
  Hook hook() {
    return hook;
  }

  /**
   * False only in the teaching variant that skips the status re-checks of open: before asking the
   * manager and after taking ownership.
   *
   * @return whether to re-check the status
   */
  boolean recheck() {
    return recheck;
  }

  /**
   * Runs {@code body} with this transaction as the thread's current one, then restores.
   *
   * @param <T> the type of the body's result
   * @param body the code to run; not null
   * @return what {@code body} returned
   */
  <T> T within(Supplier<T> body) {
    Objects.requireNonNull(body, "body");
    Transaction previous = CURRENT.get();
    CURRENT.set(this);
    try {
      return body.get();
    } finally {
      if (previous == null) {
        CURRENT.remove();
      } else {
        CURRENT.set(previous);
      }
    }
  }
}
