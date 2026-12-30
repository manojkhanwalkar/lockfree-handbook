package handbook.ex24_mcas;

import handbook.common.Hook;
import handbook.ex24_mcas.Descriptor.Status;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Multi-word compare-and-set: change several {@link Cell}s together, all or nothing, without locks.
 *
 * <p>The idea, after Harris, Fraser and Pratt: an operation writes a <em>descriptor</em> (the list
 * of cells, expected values and new values, plus a status) into each cell in turn, in order of cell
 * id. A thread that finds someone else's descriptor does not wait: it finishes that operation first
 * (helping), then carries on. One CAS of the status from {@code UNDECIDED} to {@code SUCCEEDED}
 * makes every change visible at once; then the descriptors are swapped for the new values.
 *
 * <pre>
 * cell A: [ a0 ] -> [ Install ] -> [ Descriptor ] ----------------------> [ a1 ]
 * cell B: [ b0 ] ---------------> [ Install ] -> [ Descriptor ] ---------> [ b1 ]
 *                                                       status: UNDECIDED -> SUCCEEDED  (the LP)
 * </pre>
 *
 * <p>Two details make it correct. The fixed id order means helping chains cannot go in circles. The
 * small {@code Install} object (the "conditional install") means a slow helper cannot put the
 * descriptor of a finished operation back into a cell. Values are compared by identity.
 *
 * <p>Progress: {@link #compareAndSet} and {@link #read} are lock-free, not wait-free: a thread may
 * retry or help more than once, but each retry means another operation made progress. Link: {@code
 * docs/ex24_mcas.md}.
 *
 * <p><b>Hook points</b> (for stall tests): {@code mcas.beforePlace.<i>} (about to place an {@code
 * Install} in the i-th cell of the sorted list), {@code mcas.afterPlace} (an {@code Install} is in
 * a cell, not yet completed), {@code mcas.afterInstall} (the descriptor is in a cell), {@code
 * mcas.beforeSettle} (an {@code Install} is being settled; the status was read, the CAS not yet),
 * {@code mcas.beforeStatus} (about to decide), {@code mcas.afterStatus} (decided, descriptors still
 * in cells).
 *
 * <p>The class is not final only so that the broken variants in this package can override {@link
 * #installOrder} and {@link #place}.
 */
public class MultiCas {
  /** Most entries in one call; a limit so one call cannot make an unbounded descriptor. */
  public static final int MAX_CELLS = 256;

  private static final Comparator<Update<?>> BY_ID =
      Comparator.comparingLong((Update<?> u) -> u.cell().id());

  /** Hook names for "about to place the i-th entry", built once so the hot path allocates none. */
  private static final String[] BEFORE_PLACE = new String[MAX_CELLS];

  static {
    for (int i = 0; i < MAX_CELLS; i++) {
      BEFORE_PLACE[i] = "mcas.beforePlace." + i;
    }
  }

  /** How one pass over a cell ended, from the point of view of the descriptor being helped. */
  private enum Step {
    /** The cell holds this descriptor (placed by us or a helper). */
    INSTALLED,
    /** The cell holds a plain value other than the expected one. The operation must fail. */
    MISMATCH,
    /** The operation was decided by someone else while we were working. */
    DECIDED
  }

  /** Written once in the constructor; read-only afterwards, so it is not volatile. */
  private final Hook hook;

  /** Creates a multi-word CAS with no hook. */
  public MultiCas() {
    this(Hook.NONE);
  }

  /**
   * Creates a multi-word CAS.
   *
   * @param hook called at the points listed in the class comment; pass {@link Hook#NONE} normally
   */
  public MultiCas(Hook hook) {
    this.hook = Objects.requireNonNull(hook, "hook");
  }

  /**
   * Changes every cell from its expected reference to its new one, atomically, or changes none.
   *
   * <p>Returns true if, at one instant, every cell held its expected reference; all new values then
   * appear together. Returns false if some cell held a different value at some instant during the
   * call; then nothing changes. The caller's list is not modified or kept. An empty list returns
   * true and touches nothing. The order of the list does not matter.
   *
   * <p><b>Progress:</b> lock-free. A step is retried only after a CAS failed or after this thread
   * finished another operation's work, which means another operation made progress. It is not
   * wait-free: a thread that keeps meeting new rivals can help for a long time.
   *
   * <p><b>Linearization point:</b> a successful call linearizes at the CAS of the descriptor's
   * status to {@code SUCCEEDED}, which may be executed by a helper thread, always between this
   * call's invocation and return. A failed call linearizes at the mismatch read (a cell seen
   * holding a plain value different from its expected one) of the thread whose CAS of the status to
   * {@code FAILED} wins; the mismatch read of a thread whose CAS loses is not a linearization
   * point, because the status was already decided by another thread, and the call then returns what
   * that decision says. If another operation's descriptor is in a cell, the cell logically holds
   * that operation's expected value until it is decided, and its new value (if it succeeded)
   * afterwards.
   *
   * <p><b>Cleanup:</b> when the call returns, the status is decided and this thread has made one
   * pass replacing the descriptor in every cell with the final value. That is not a promise that no
   * internal object of this operation is left: a stale helper may still hold an {@code Install} in
   * a cell, or may put the descriptor back after this pass; the helper undoes it itself, so the
   * cells are plain once every helper has finished.
   *
   * @param updates the entries; no cell may appear twice
   * @return true if all cells changed, false if none did
   * @throws NullPointerException if {@code updates} or an element is null
   * @throws IllegalArgumentException if the same cell appears twice (even with identical values),
   *     or the list has more than {@link #MAX_CELLS} entries; nothing is changed
   */
  public boolean compareAndSet(List<Update<?>> updates) {
    Objects.requireNonNull(updates, "updates");
    // Take the array once: a shared list may grow or shrink between size() and toArray(), and every
    // check below must be about the very entries the descriptor will be built from.
    Update<?>[] given = updates.toArray(new Update<?>[0]);
    int n = given.length;
    if (n == 0) {
      return true; // vacuously true: no cell is touched, so any instant in the call is a valid LP
    }
    if (n > MAX_CELLS) {
      throw new IllegalArgumentException("at most " + MAX_CELLS + " cells, got " + n);
    }
    for (Update<?> u : given) {
      Objects.requireNonNull(u, "updates must not contain null");
    }
    // Step 1: sort by the unique cell id. Two operations that share cells now meet them in the
    // same order, which is what makes helping terminate. Equal cells end up next to each other.
    Update<?>[] byId = given.clone();
    Arrays.sort(byId, BY_ID);
    for (int i = 1; i < n; i++) {
      if (byId[i].cell() == byId[i - 1].cell()) {
        throw new IllegalArgumentException("the same cell appears twice: " + byId[i].cell());
      }
    }
    Descriptor d = new Descriptor(installOrder(given, byId));
    // Steps 2 to 4: the same code a helper runs; whoever runs it, the outcome is the same.
    help(d);
    return d.status.get() == Status.SUCCEEDED;
  }

  /**
   * Returns the value the cell holds, never an internal object.
   *
   * <p>If the cell holds an {@code Install} or a descriptor, this thread helps that operation to
   * completion and reads again.
   *
   * <p><b>Progress:</b> lock-free, with no bound on the steps (one read when no operation is in
   * flight in the cell; otherwise it helps and reads again, and keeps going while the cell keeps
   * showing new operations). <b>Linearization point:</b> the read of the slot that returned a plain
   * value; that value is the cell's value at that instant.
   *
   * @param cell the cell to read; not null
   * @param <T> the value type
   * @return the exact reference last stored; pass it back as {@code expected}
   */
  public <T> T read(Cell<T> cell) {
    Objects.requireNonNull(cell, "cell");
    while (true) {
      // One volatile read. A plain value is the answer: no operation in flight covers this cell.
      Object seen = cell.slot.get();
      if (seen instanceof Install a) {
        complete(a); // HELPING: finish the tentative placement, then look again
      } else if (seen instanceof Descriptor d) {
        help(d); // HELPING: decide and clean up that operation, then look again
      } else {
        // LINEARIZATION POINT: the read above returned a plain value.
        @SuppressWarnings("unchecked") // only values of type T are ever stored by the callers
        T value = (T) seen;
        return value;
      }
    }
  }

  /**
   * Decides the operation if it is undecided, then replaces its descriptor in every cell. Any
   * number of threads may run this for the same descriptor at once.
   */
  private void help(Descriptor d) {
    if (d.status.get() == Status.UNDECIDED) {
      Status verdict = Status.SUCCEEDED;
      for (int i = 0; i < d.entries.length; i++) {
        Step step = install(d, i);
        if (step == Step.DECIDED) {
          verdict = null; // someone else decided; nothing for us to write
          break;
        }
        if (step == Step.MISMATCH) {
          verdict = Status.FAILED;
          break;
        }
      }
      if (verdict != null) {
        // Every cell holds d (descriptors leave a cell only after the status is decided), or one
        // holds a mismatch. One CAS decides for everybody; if it fails, someone decided first.
        hook.at("mcas.beforeStatus");
        // LINEARIZATION POINT of a successful call (verdict SUCCEEDED). For verdict FAILED this CAS
        // picks the winner: the mismatch read of the thread whose CAS wins is the call's point.
        d.status.compareAndSet(Status.UNDECIDED, verdict);
      }
    }
    hook.at("mcas.afterStatus");
    // The status is decided now (by us or another thread). Swap the descriptor out of each cell.
    boolean won = d.status.get() == Status.SUCCEEDED;
    for (Update<?> u : d.entries) {
      Object finalValue = won ? u.next() : u.expected();
      // Fails if another helper already swapped it, or if the cell never held d; both are fine.
      u.cell().slot.compareAndSet(d, finalValue);
    }
  }

  /** Makes sure the cell of {@code d.entries[index]} holds {@code d}, helping others on the way. */
  @SuppressWarnings("ReferenceEquality") // identity is the point: the very reference we expect
  private Step install(Descriptor d, int index) {
    Update<?> u = d.entries[index];
    AtomicReference<Object> slot = u.cell().slot;
    Object expected = u.expected();
    while (true) {
      // The status check on every pass is what lets a helper that was slow stop at once.
      if (d.status.get() != Status.UNDECIDED) {
        return Step.DECIDED;
      }
      Object seen = slot.get();
      if (seen == d) {
        return Step.INSTALLED; // a helper already placed our descriptor here
      }
      if (seen instanceof Install other) {
        complete(other); // HELPING: someone's tentative placement; settle it, then look again
        continue;
      }
      if (seen instanceof Descriptor other) {
        help(other); // HELPING: another operation owns this cell; finish it, then retry
        continue;
      }
      if (seen != expected) {
        return Step.MISMATCH; // a plain value that is not the expected reference
      }
      // The cell holds the expected reference. Try to claim it conditionally.
      hook.at(BEFORE_PLACE[index]);
      if (place(new Install(d, u.cell(), expected))) {
        hook.at("mcas.afterInstall");
      }
      // Whether or not the CAS won, look again: the cell now says what happened.
    }
  }

  /**
   * Puts the {@code Install} in the cell if it still holds the expected reference, then completes
   * it. Overridden only by the broken variant that skips the conditional install.
   *
   * @param a the placement attempt, which names the cell and the expected reference
   * @return true if this thread's CAS placed the attempt
   */
  boolean place(Install a) {
    // The CAS compares identity: the cell must still hold the very reference we read earlier. A
    // fresh Install per attempt means a stale helper can never reuse an old placement.
    if (!a.cell.slot.compareAndSet(a.expected, a)) {
      return false; // another thread changed the cell first; the caller looks again
    }
    hook.at("mcas.afterPlace");
    complete(a);
    return true;
  }

  /**
   * Settles an {@code Install}: it becomes the descriptor if the operation is still undecided, and
   * goes back to the expected value if not. Any thread may call it, any number of times.
   */
  private void complete(Install a) {
    boolean open = a.descriptor.status.get() == Status.UNDECIDED;
    hook.at("mcas.beforeSettle"); // a stall here makes the status we just read stale
    // If the status was decided before we read it, the operation is over and must not come back:
    // restore what the cell held. If it was open when we read it, place the descriptor. The CAS
    // fails if another thread already settled this very Install (it never matches a newer one).
    a.cell.slot.compareAndSet(a, open ? a.descriptor : a.expected);
  }

  /**
   * Chooses the order in which cells are installed. Correct code returns the entries sorted by cell
   * id; the broken variant in this package returns them as given.
   *
   * @param given the entries in the caller's order
   * @param byId the same entries sorted by cell id
   * @return the entries in the order to install them
   */
  Update<?>[] installOrder(Update<?>[] given, Update<?>[] byId) {
    return byId;
  }
}
