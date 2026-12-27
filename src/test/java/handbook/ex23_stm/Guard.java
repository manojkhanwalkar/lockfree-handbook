package handbook.ex23_stm;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.function.ThrowingSupplier;

/** Puts a timeout on every expectation, so a progress bug fails with a name instead of hanging. */
final class Guard {
  static final Duration LIMIT = Duration.ofSeconds(60);

  private Guard() {}

  static void run(Executable body) {
    assertTimeoutPreemptively(LIMIT, body);
  }

  static <X extends Throwable> X thrown(Class<X> type, Executable body) {
    ThrowingSupplier<X> expectation = () -> assertThrows(type, body);
    return assertTimeoutPreemptively(LIMIT, expectation);
  }
}
