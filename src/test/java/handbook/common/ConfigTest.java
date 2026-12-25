package handbook.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ConfigTest {
  @Test
  void threadsDefaultsToAtLeastFour() {
    assertTrue(Config.threads() >= 4 || System.getProperty("handbook.threads") != null);
  }

  @Test
  void sameLabelGivesSameStreamAndSeedIsStable() {
    assertEquals(Config.seed(), Config.seed());
    assertEquals(Config.random("x").nextLong(), Config.random("x").nextLong());
    assertNotNull(Config.random("y"));
  }
}
