package handbook.ex03_registers;

/**
 * A value tagged with the version number the writer gave it. Immutable, so a reader sees both
 * fields or neither.
 *
 * @param stamp the writer's version number; larger means written later
 * @param value the stored value
 * @param <T> the value type
 */
public record Stamped<T>(long stamp, T value) {}
