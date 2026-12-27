package handbook.ex23_stm;

/**
 * Decides what a transaction does when an object it needs is owned by another active transaction.
 *
 * <p>The choice is policy, not correctness: either answer keeps the memory consistent. It matters
 * for progress. A transaction that always aborts its rival can be aborted right back by that rival,
 * forever (a livelock), so a good manager waits a little first and adds randomness.
 */
public interface ContentionManager {
  /**
   * Called each time {@code me} finds {@code other} active as owner of the object {@code me} is
   * opening. Must return in bounded time, otherwise a frozen owner would block {@code me}. It must
   * also eventually return true for the same owner: {@code open} loops inside one attempt while the
   * owner stays active, and {@code maxAttempts} does not bound that loop. A manager that always
   * answers false for a frozen owner can hang {@code open} for as long as that owner stays active.
   *
   * @param me the transaction trying to open the object
   * @param other the active owner
   * @param attempt 0 the first time during this open, then 1, 2, ...
   * @return true to abort {@code other} (the caller does it); false after waiting, so the caller
   *     re-reads the object, which may by then have been committed or aborted
   */
  boolean abortOther(Transaction me, Transaction other, int attempt);

  /**
   * Called between two attempts of the same atomic block, after an abort. A random delay here is
   * what breaks the symmetry of two transactions that keep aborting each other.
   *
   * @param attempt 0 after the first failed attempt, 1 after the second, ...
   */
  default void beforeRetry(int attempt) {}
}
