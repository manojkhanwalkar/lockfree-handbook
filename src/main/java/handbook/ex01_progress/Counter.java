package handbook.ex01_progress;

/**
 * A shared counter that starts at zero and only goes up by one at a time. The three implementations
 * give the same answers; they differ only in what happens when a thread stalls inside them.
 *
 * <p>Guide: {@code docs/ex01_progress.md}. AMP chapter 3.
 */
public interface Counter {

  /**
   * Adds one and returns the new value. Every call in a run gets a different return value.
   *
   * @return the value after this increment
   */
  long increment();

  /**
   * Reads the current value.
   *
   * @return the number of increments that have taken effect so far
   */
  long get();
}
