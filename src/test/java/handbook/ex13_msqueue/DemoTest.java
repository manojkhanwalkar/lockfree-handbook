package handbook.ex13_msqueue;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class DemoTest {
  @Test
  void demoRunsAndPasses() {
    // The timeout matters: without helping, the demo waits for ever for its frozen enqueuer.
    assertTimeoutPreemptively(Duration.ofSeconds(60), () -> Demo.main(new String[0]));
  }
}
