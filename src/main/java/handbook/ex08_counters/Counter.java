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
   * striped version may mix values from different moments (see {@code StripedCounter#sum}).
   *
   * @return the current total
   */
  long sum();

  /**
   * Returns how many CAS attempts failed so far, a direct measure of contention. Versions that
   * never retry return zero.
   *
   * @return the number of failed CAS attempts
   */
  default long failedCas() {
    return 0;
  }

  /**
   * Returns a short name for tables and logs.
   *
   * @return the version's name
   */
  String name();
}
