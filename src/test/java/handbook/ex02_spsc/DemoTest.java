package handbook.ex02_spsc;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Runs the demo's scenarios; {@code main} exits non-zero when this returns false. */
class DemoTest {
  @Test
  void demoPasses() {
    Demo.main(new String[0]);
    assertTrue(Demo.run());
  }
}
