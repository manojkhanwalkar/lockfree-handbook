package handbook.ex03_registers;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Remembers which thread plays one role (the writer or the reader of a cell) and rejects any other
 * thread. The register constructions are only correct when every cell has one writer and one
 * reader, so a violation is a programming error that this class turns into an exception instead of
 * a silently wrong answer.
 *
 * <p>The first thread to call {@link #check()} becomes the owner. With checking off the class does
 * nothing, which lets a test reuse a slot from another thread when it provides the happens-before
 * edge itself.
 */
final class Owner {
  private final String role;
  private final boolean enforce;

  /** The owning thread; set once by CAS from null, never changed afterwards. */
  private final AtomicReference<Thread> owner = new AtomicReference<>();

  /**
   * Creates a role that no thread owns yet.
   *
   * @param role the role's name, used in the error message
   * @param enforce false turns the ownership check off
   */
  Owner(String role, boolean enforce) {
    this.role = role;
    this.enforce = enforce;
  }

  /**
   * Binds the role to the calling thread on first use and fails for any other thread afterwards.
   * Wait-free: one volatile read and at most one CAS, no loop.
   *
   * @throws IllegalStateException if a different thread already owns the role
   */
  void check() {
    if (!enforce) {
      return;
    }
    Thread me = Thread.currentThread();
    // Fast path: the common case after the first call is that we already own the role.
    if (owner.get() == me) {
      return;
    }
    // Slow path: claim the role if it is free. If the CAS fails somebody else claimed it first
    // (maybe even us on another path), so the final read decides; no retry is needed.
    owner.compareAndSet(null, me);
    if (owner.get() != me) {
      throw new IllegalStateException(role + " is owned by " + owner.get() + ", not " + me);
    }
  }
}
