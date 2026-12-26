package handbook.ex08_counters;

/**
 * A shared counter that only goes up. The four versions in this package differ in how they add and
 * in what they guarantee when threads collide.
 */
public interface Counter {
  /**
   * Adds one.
   *
   * @param me the caller's slot id {@code 0..n-1}; only the striped version uses it
   */
  void increment(int me);

  /**
   * Returns the total. Exact once all increments have returned; while increments are running the
   * striped version reads its cells one by one. With only +1 increments, as here, its result still
   * equals the total at some instant during the call, so it is linearizable; with mixed deltas
   * ({@code StripedCounter#sum}) there is no such instant in general.
   *
   * @return the current total
   */
  long sum();

  /**
   * Returns how many CAS attempts failed so far, a direct measure of contention. Versions that
   * never retry return zero. Progress: wait-free read, not linearizable while increments run, exact
   * once they stop.
   *
   * @return the number of failed CAS attempts
   */
  default long failedCas() {
    return 0;
  }

  /**
   * Returns a short name for tables and logs. Wait-free, no shared state.
   *
   * @return the version's name
   */
  String name();
}
