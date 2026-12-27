package handbook.ex25_pipeline;

/**
 * How a pipeline thread waits when it has nothing to do: a few spins, then yields, then short
 * sleeps. It never spins for long, so it works on a single core (where a spinning thread would keep
 * the very thread it waits for off the CPU) and does not burn a core while a worker is frozen. One
 * instance per waiting thread.
 */
final class Waiter {
  private static final int SPINS = 32;
  private static final int YIELDS = 256;
  private int misses;

  /** Waits a little; each call in a row waits longer, up to a 1 ms sleep. */
  // Thread.yield is flagged as relying on the scheduler; that is exactly the point here: on one
  // core
  // the only way for the waiter to let its peer run is to hand the CPU over.
  @SuppressWarnings("ThreadPriorityCheck")
  void await() {
    misses++;
    if (misses <= SPINS) {
      Thread.onSpinWait();
    } else if (misses <= SPINS + YIELDS) {
      // Gives the CPU to the thread we are waiting for.
      Thread.yield();
    } else {
      try {
        Thread.sleep(1);
      } catch (InterruptedException e) {
        // Keep the flag so the caller (submit) can see it and stop; sleeping again is pointless.
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Forgets earlier misses after a success, so the next wait starts short again. */
  void reset() {
    misses = 0;
  }
}
