package handbook.ex05_consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.ex05_consensus.InterleavingExplorer.Result;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Tests of the explorer applied to the protocols. These run on one thread and are exact, so the
 * counts below are the same on every machine and every seed.
 */
class ProtocolsTest {
  /** Input pairs, including the same value twice and both orders. */
  private static final int[][] INPUTS = {{100, 200}, {200, 100}, {7, 7}, {0, 1}, {5, 3}};

  @Test
  void adoptingProtocolFailsInFourOfSixSchedules() {
    Result r = Protocols.readWriteAdopt(100, 200);
    assertEquals(6, r.total());
    assertEquals(4, r.violations());
    // The first failing schedule has both threads write before either reads: they swap.
    assertEquals(List.of(0, 1, 0, 1), r.firstViolation());
    assertEquals(
        List.of(
            "T0: write prop[0]",
            "T1: write prop[1]",
            "T0: read prop[1], decide",
            "T1: read prop[0], decide"),
        r.trace());
  }

  @Test
  void minimumProtocolFailsOnlyWhenThreadOneRunsCompletelyFirst() {
    Result r = Protocols.readWriteMin(100, 200);
    assertEquals(6, r.total());
    assertEquals(1, r.violations());
    assertEquals(List.of(1, 1, 0, 0), r.firstViolation());
    assertEquals("prop=[100,200] cell=-1 decisions=[100,200]", r.finalState());
  }

  @Test
  void minimumProtocolAgreesWhenBothProposalsAreEqual() {
    assertTrue(Protocols.readWriteMin(7, 7).holdsForAll());
  }

  @Test
  void readWriteProtocolsFailForEveryDistinctInputPair() {
    for (int[] in : INPUTS) {
      if (in[0] == in[1]) {
        continue;
      }
      assertTrue(
          Protocols.readWriteAdopt(in[0], in[1]).violations() > 0, "adopt " + in[0] + "," + in[1]);
      assertTrue(
          Protocols.readWriteMin(in[0], in[1]).violations() > 0, "min " + in[0] + "," + in[1]);
    }
  }

  @Test
  void casProtocolAgreesInEverySchedule() {
    for (int[] in : INPUTS) {
      Result r = Protocols.cas(in[0], in[1]);
      assertEquals(70, r.total());
      assertTrue(r.holdsForAll(), "cas " + in[0] + "," + in[1] + ": " + r.trace());
    }
  }

  @Test
  void swapProtocolAgreesInEverySchedule() {
    for (int[] in : INPUTS) {
      Result r = Protocols.swap(in[0], in[1]);
      assertEquals(20, r.total());
      assertTrue(r.holdsForAll(), "swap " + in[0] + "," + in[1] + ": " + r.trace());
    }
  }

  @Test
  void queueProtocolAgreesInEverySchedule() {
    for (int[] in : INPUTS) {
      Result r = Protocols.queue(in[0], in[1]);
      assertEquals(20, r.total());
      assertTrue(r.holdsForAll(), "queue " + in[0] + "," + in[1] + ": " + r.trace());
    }
  }

  /** The explorer is not rigged to pass CAS: reorder two steps and it finds the bug. */
  @Test
  void publishingAfterTheRaceIsCaught() {
    Result r = Protocols.casPublishTooLate(100, 200);
    assertEquals(70, r.total());
    assertEquals(2, r.violations());
    assertFalse(r.holdsForAll());
    // The loser reads the winner's slot before the winner has published: it decides nothing (-1).
    assertTrue(r.finalState().contains("decisions=[-1,") || r.finalState().contains(",-1]"));
  }
}
