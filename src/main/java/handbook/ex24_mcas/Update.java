package handbook.ex24_mcas;

import java.util.Objects;

/**
 * One entry of a multi-word compare-and-set: change {@code cell} from {@code expected} to {@code
 * next}.
 *
 * <p>{@code expected} is compared by <em>identity</em> ({@code ==}), as with {@code
 * AtomicReference}. Pass the exact reference that {@link MultiCas#read} returned, never a re-boxed
 * number: {@code Integer.valueOf(1000)} twice gives two different objects. {@code null} is allowed
 * for {@code expected} and {@code next}.
 *
 * @param cell the cell to change; not null
 * @param expected the reference the cell must hold
 * @param next the reference to store if every entry of the call matches
 * @param <T> the cell's value type
 */
public record Update<T>(Cell<T> cell, T expected, T next) {
  /** Rejects a null cell. */
  public Update {
    Objects.requireNonNull(cell, "cell");
  }
}
