package handbook.ex03_registers;

import handbook.common.LinChecker;
import java.util.Optional;

/** The sequential specification of a register, used by the demo and the tests of both registers. */
final class RegisterModel {
  private RegisterModel() {}

  /**
   * A write of {@code value}; it returns nothing.
   *
   * @param value the value written
   */
  record Write(int value) {}

  /** A read; it must return the value of the latest write before it. */
  record Read() {}

  /** State = the current value (immutable, value equality), starting at {@code 0}. */
  static final LinChecker.Model<Integer> REGISTER =
      new LinChecker.Model<>() {
        @Override
        public Integer init() {
          return 0;
        }

        @Override
        public Optional<Integer> step(Integer state, Object op, Object result) {
          if (op instanceof Write w) {
            return Optional.of(w.value());
          }
          // A read is legal only if it returns the current value; it does not change the state.
          return state.equals(result) ? Optional.of(state) : Optional.empty();
        }
      };
}
