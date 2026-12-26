package handbook.ex08_counters;

import org.junit.jupiter.api.Test;

class DemoTest {
  /**
   * The demo checks its own results and calls System.exit(1) on failure, so returning is a pass.
   */
  @Test
  void demoRunsAndItsChecksPass() {
    Demo.main(new String[0]);
  }
}
