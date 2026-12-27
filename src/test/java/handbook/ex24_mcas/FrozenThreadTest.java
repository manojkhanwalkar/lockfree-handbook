package handbook.ex24_mcas;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.StallTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Progress: threads frozen at a hook point must not stop the others. The others begin with moves on
 * the victims' own pair of cells, so they meet the frozen operation and have to help it.
 */
class FrozenThreadTest {
  private static final Duration LIMIT = Duration.ofSeconds(60);
  private static final int CELLS = 6;

  private record Units(long n) {}

  private static List<Cell<Units>> newCells() {
    List<Cell<Units>> cells = new ArrayList<>();
    for (int i = 0; i < CELLS; i++) {
      cells.add(new Cell<>(new Units(1_000)));
    }
    return cells;
  }

  private static boolean move(MultiCas m, List<Cell<Units>> cells, int from, int to, Random r) {
    Units a = m.read(cells.get(from));
    Units b = m.read(cells.get(to));
    if (a.n() == 0) {
      return false;
    }
    List<Update<?>> list = new ArrayList<>();
    list.add(new Update<>(cells.get(from), a, new Units(a.n() - 1)));
    list.add(new Update<>(cells.get(to), b, new Units(b.n() + 1)));
    Collections.shuffle(list, r);
    return m.compareAndSet(list);
  }

  private static void assertClean(MultiCas m, List<Cell<Units>> cells) {
    long sum = 0;
    for (Cell<Units> c : cells) {
      assertTrue(c.holdsPlainValue(), "a descriptor was left in " + c);
      sum += m.read(c).n();
    }
    org.junit.jupiter.api.Assertions.assertEquals(CELLS * 1_000L, sum, "units were lost");
  }

  /** The progress test: freeze threads at one point, the others must still finish. */
  private static void othersFinishWhileFrozen(String point, int victims, int others) {
    var gate = new StallTest.Gate(point, victims);
    var m = new MultiCas(gate);
    var cells = newCells();
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          boolean finished =
              StallTest.othersFinish(
                  gate,
                  victims,
                  id -> {
                    // A victim whose move fails (a rival finished the other's operation first and
                    // changed the cells) tries again until the gate has frozen all the victims.
                    Random r = new Random(id);
                    while (gate.arrivals() < victims) {
                      move(m, cells, 0, 1, r);
                    }
                  },
                  others,
                  id -> {
                    Random r = Config.random("stall" + id);
                    // The first moves use the victims' own pair, so the others must help them.
                    for (int i = 0; i < 3_000; i++) {
                      int from = i < 100 ? 0 : r.nextInt(CELLS);
                      int to = i < 100 ? 1 : (from + 1 + r.nextInt(CELLS - 1)) % CELLS;
                      move(m, cells, from, to, r);
                    }
                  },
                  Duration.ofSeconds(10),
                  Duration.ofSeconds(10));
          assertTrue(finished, "the others did not finish while a thread was frozen at " + point);
        });
    assertClean(m, cells);
  }

  @Test
  void othersFinishWhileOneThreadIsFrozenAfterPlacingDescriptor() {
    othersFinishWhileFrozen("mcas.afterInstall", 1, 3);
  }

  @Test
  void othersFinishWhileOneThreadIsFrozenHoldingAnInstall() {
    othersFinishWhileFrozen("mcas.afterPlace", 1, 3);
  }

  @Test
  void othersFinishWhileOneThreadIsFrozenJustBeforeTheDecision() {
    othersFinishWhileFrozen("mcas.beforeStatus", 1, 3);
  }

  @Test
  void othersFinishWhileOneThreadIsFrozenJustAfterTheDecision() {
    othersFinishWhileFrozen("mcas.afterStatus", 1, 3);
  }

  @Test
  void loneThreadFinishesWhileThreeAreFrozen() {
    othersFinishWhileFrozen("mcas.afterInstall", 3, 1);
  }
}
