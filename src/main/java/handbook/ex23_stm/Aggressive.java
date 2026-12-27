package handbook.ex23_stm;

/**
 * Always aborts the rival at once and never waits. Simple and quick when there is no contention,
 * and the textbook way to livelock: two transactions can abort each other indefinitely. The tests
 * and the demo script exactly that schedule.
 */
public final class Aggressive implements ContentionManager {
  /** Creates the manager. */
  public Aggressive() {}

  @Override
  public boolean abortOther(Transaction me, Transaction other, int attempt) {
    return true;
  }
}
