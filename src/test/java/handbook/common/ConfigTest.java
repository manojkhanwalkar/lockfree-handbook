package handbook.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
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

  @Test
  void neighbouringLabelsAndThreadsStartUnalike() {
    // A plain new Random(seed + i) gives nearly the same first draw for every i. Ten draws of eight
    // values are all equal by chance about once in 8^9, so not once in these 40 rounds.
    for (int round = 0; round < 20; round++) {
      Set<Integer> byLabel = new HashSet<>();
      Set<Integer> byThread = new HashSet<>();
      long seed = Config.random("round" + round).nextLong();
      for (int i = 0; i < 10; i++) {
        byLabel.add(Config.random("r" + round + "-worker-" + i).nextInt(8));
        byThread.add(Config.random(seed, i).nextInt(8));
      }
      assertTrue(byLabel.size() > 1, "every label started with the same draw");
      assertTrue(byThread.size() > 1, "every thread started with the same draw");
    }
  }

  @Test
  void sameSeedAndThreadGiveTheSameStream() {
    assertEquals(Config.random(7L, 3).nextLong(), Config.random(7L, 3).nextLong());
  }
}
