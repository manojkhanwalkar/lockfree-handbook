package handbook.ex23_stm;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * A shared object whose value changes only through transactions.
 *
 * <pre>
 *   TxObject --locator--&gt; [ owner | old version | new version ]
 *
 *   owner COMMITTED: the current value is "new"     owner ABORTED: the current value is "old"
 *   owner ACTIVE:    the current value is still "old", and "new" is the owner's private draft
 * </pre>
 *
 * <p>The locator is immutable and replaced whole by CAS, so the pair (owner, versions) can never be
 * seen half changed. The value type must be a mutable object with a copy function that returns a
 * fully independent copy: a transaction edits its private copy in place and the copy function is
 * what keeps drafts apart from committed values.
 *
 * <p><b>Simplification: reads open exclusively.</b> There is no read-only open. Reading an object
 * takes ownership of it exactly like writing, so two transactions that only read the same object
 * still abort or wait for each other (no read parallelism). In exchange there is no read set and no
 * validation pass: once a transaction owns an object, nobody else can change it without first
 * aborting that transaction. Production STMs pay for validation to let readers share.
 *
 * <p>The guide is {@code docs/ex23_stm.md}.
 *
 * @param <T> the value type; must be mutable and copyable by the supplied function
 */
public final class TxObject<T> {
  /**
   * The immutable record of who last opened the object. {@code oldVersion} is the last committed
   * value before the owner opened it; {@code newVersion} is the owner's draft. Neither version is
   * changed after the owner finishes.
   */
  private record Locator<T>(Transaction owner, T oldVersion, T newVersion) {}

  private final UnaryOperator<T> copy;

  /** The only mutable field: replaced by CAS, never edited. Many threads read and CAS it. */
  private final AtomicReference<Locator<T>> locator;

  /**
   * Creates an object holding a copy of {@code initial}.
   *
   * @param initial the first committed value; copied, so later changes to it do not leak in
   * @param copy returns an independent copy of a value; must not return null
   * @throws NullPointerException if an argument is null or {@code copy} returns null
   */
  public TxObject(T initial, UnaryOperator<T> copy) {
    this.copy = Objects.requireNonNull(copy, "copy");
    T first = Objects.requireNonNull(copy.apply(Objects.requireNonNull(initial, "initial")));
    this.locator = new AtomicReference<>(new Locator<>(Transaction.genesis(), null, first));
  }

  /**
   * Opens the object for the calling thread's transaction and returns its private draft, which the
   * body may read and edit in place. Opening again returns the same draft.
   *
   * <p>Obstruction-free: a thread that runs alone finishes in a bounded number of steps, but a
   * conflicting transaction can make it abort or retry. Every iteration of the loop that fails was
   * caused by another thread changing this object's locator or finishing its transaction. The
   * linearization point of taking ownership is the successful locator CAS; re-opening has none (it
   * only reads this transaction's own draft). Hook points: {@code stm.afterOpen}, after the version
   * is in hand and before the status re-check.
   *
   * @return the draft, valid until the transaction ends; do not keep it afterwards
   * @throws IllegalStateException if the calling thread is not inside {@link Atomically#run}
   * @throws TransactionAbortedException if the transaction has been aborted, in which case no value
   *     from this open reaches the body
   */
  public T open() {
    Transaction me = Transaction.current();
    if (me == null) {
      throw new IllegalStateException("open() must be called inside Atomically.run");
    }
    ContentionManager manager = me.manager();
    int attempt = 0;
    while (true) {
      // Step 1: read the locator. It may be replaced the moment after, which the CAS in step 3
      // detects.
      Locator<T> seen = locator.get();
      T version;
      if (seen.owner() == me) {
        // Reopening an object this transaction already owns: its draft is the current version.
        version = seen.newVersion();
      } else {
        Transaction.Status ownerStatus = seen.owner().status();
        if (ownerStatus == Transaction.Status.ACTIVE) {
          // Step 2: somebody else is mid-transaction on this object. Ask the contention manager
          // whether to wait or to abort that owner; either way re-read afterwards.
          if (me.recheck() && !me.isActive()) {
            throw new TransactionAbortedException();
          }
          if (manager.abortOther(me, seen.owner(), attempt++)) {
            // A failed abort means the owner committed first; the re-read then sees that.
            seen.owner().abort();
          }
          continue;
        }
        // The owner is finished, so its status will not change again: COMMITTED means its draft
        // is current, ABORTED means the value it replaced is.
        T current =
            ownerStatus == Transaction.Status.COMMITTED ? seen.newVersion() : seen.oldVersion();
        T draft = Objects.requireNonNull(copy.apply(current), "copy function returned null");
        // Step 3: take ownership by CAS. It fails if anyone replaced the locator since step 1,
        // in which case our "current" may be stale and we start over with a fresh read.
        // LINEARIZATION POINT of taking ownership: no other transaction can change this object
        // without first aborting this one.
        if (!locator.compareAndSet(seen, new Locator<>(me, current, draft))) {
          continue;
        }
        version = draft;
      }
      me.hook().at("stm.afterOpen");
      // Step 4: re-check our own status. If another thread aborted us earlier, the objects we
      // opened before may have changed and this one may belong to a newer moment, so the body
      // would see a mix of times. Throwing here means it never sees this version.
      if (me.recheck() && !me.isActive()) {
        throw new TransactionAbortedException();
      }
      return version;
    }
  }

  /**
   * Reads the last committed value outside any transaction. Wait-free: no loop, one read of the
   * locator and one of the owner's status; the locator read is the linearization point (or the
   * owner's commit CAS, when the owner commits between the two reads).
   *
   * <p>It is atomic for this one object only: two calls on two objects need not see one moment. An
   * owner that has not committed yet is not seen, even when it is the calling transaction.
   *
   * @return an independent copy of the value
   */
  public T peek() {
    Locator<T> seen = locator.get();
    // LINEARIZATION POINT: the locator read above (if the owner commits before the status read,
    // the owner's commit CAS). The status read only picks the version of that moment: an owner
    // aborted in between still means the old version was the value at the locator read.
    boolean committed = seen.owner().status() == Transaction.Status.COMMITTED;
    return copy.apply(committed ? seen.newVersion() : seen.oldVersion());
  }
}
