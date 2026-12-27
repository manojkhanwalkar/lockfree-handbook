package handbook.ex24_mcas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.StallTest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Deterministic schedules: a victim thread is frozen at a hook point, the test thread plays the
 * rival, and the assertions say what the rival must see. Every gate is released in a finally block.
 */
class HelpingTest {
  private static final Duration LIMIT = Duration.ofSeconds(30);

  /** A fixture: two cells, a victim operation on both, a gate freezing the victim at one point. */
  private static final class Fixture {
    final Tag a0 = new Tag("a0");
    final Tag a1 = new Tag("a1");
    final Tag b0 = new Tag("b0");
    final Tag b1 = new Tag("b1");
    final Tag c0 = new Tag("c0");
    final Cell<Tag> cellA = new Cell<>(a0);
    final Cell<Tag> cellB = new Cell<>(b0);
    final Cell<Tag> cellC = new Cell<>(c0);
    final StallTest.Gate gate;
    final MultiCas mcas;
    final AtomicReference<Boolean> victimResult = new AtomicReference<>();
    final AtomicReference<Throwable> victimFailure = new AtomicReference<>();
    Thread victim;

    Fixture(String point) {
      gate = new StallTest.Gate(point, 1);
      mcas = new MultiCas(p -> onlyVictim(p));
    }

    private void onlyVictim(String point) {
      if ("victim".equals(Thread.currentThread().getName())) {
        gate.at(point);
      }
    }

    /** Starts the victim on the given entries and waits until it is frozen. */
    void freezeVictim(List<Update<?>> updates) throws InterruptedException {
      victim =
          Schedule.daemon(
              "victim", () -> victimResult.set(mcas.compareAndSet(updates)), victimFailure, 0);
      victim.start();
      assertTrue(gate.awaitFrozen(Duration.ofSeconds(5)), "the victim never reached the point");
    }

    /** Releases the victim and checks it finished without error. */
    void finishVictim() throws InterruptedException {
      gate.release();
      victim.join(5_000);
      assertFalse(victim.isAlive(), "the victim did not finish");
      assertEquals(null, victimFailure.get(), "the victim failed");
    }

    List<Update<?>> both() {
      return List.of(new Update<>(cellA, a0, a1), new Update<>(cellB, b0, b1));
    }
  }

  /** Runs the body on the test thread under a timeout; the fixture's gate is released after. */
  private static void scenario(Fixture f, ThrowingBody body) {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          try {
            body.run();
          } finally {
            f.gate.release();
          }
        });
  }

  @FunctionalInterface
  private interface ThrowingBody {
    void run() throws Exception;
  }

  @Test
  void readHelpsDescriptorAndReturnsThePlainValue() {
    var f = new Fixture("mcas.afterInstall");
    scenario(
        f,
        () -> {
          f.freezeVictim(f.both());
          assertInstanceOf(Descriptor.class, f.cellA.slot.get(), "A holds the descriptor");
          assertSame(f.a1, f.mcas.read(f.cellA)); // helps, never shows the descriptor
          assertSame(f.b1, f.mcas.read(f.cellB));
          assertTrue(f.cellA.holdsPlainValue() && f.cellB.holdsPlainValue());
          f.finishVictim();
          assertEquals(true, f.victimResult.get());
          assertEquals(1, f.gate.arrivals(), "only the victim thread is counted by the gate");
        });
  }

  @Test
  void readHelpsAnInstallThatHasNotBeenCompleted() {
    var f = new Fixture("mcas.afterPlace");
    scenario(
        f,
        () -> {
          f.freezeVictim(f.both());
          assertInstanceOf(Install.class, f.cellA.slot.get(), "A holds the tentative Install");
          assertSame(f.a1, f.mcas.read(f.cellA));
          assertSame(f.b1, f.mcas.read(f.cellB));
          f.finishVictim();
          assertEquals(true, f.victimResult.get());
          assertSame(f.a1, f.mcas.read(f.cellA)); // the victim's late completion changed nothing
        });
  }

  @Test
  void rivalOperationOnTheSameCellHelpsThenSucceeds() {
    var f = new Fixture("mcas.afterInstall");
    scenario(
        f,
        () -> {
          f.freezeVictim(f.both());
          var a2 = new Tag("a2");
          // The rival expects the victim's NEW value. It can only succeed by finishing the
          // victim's operation first and then retrying on the plain value.
          assertTrue(f.mcas.compareAndSet(List.of(new Update<>(f.cellA, f.a1, a2))));
          assertSame(f.b1, f.mcas.read(f.cellB));
          f.finishVictim();
          assertSame(a2, f.mcas.read(f.cellA));
        });
  }

  @Test
  void rivalOperationSettlesAnInstallBeforeItsOwnPlacement() {
    var f = new Fixture("mcas.afterPlace");
    scenario(
        f,
        () -> {
          f.freezeVictim(f.both());
          var a2 = new Tag("a2");
          assertTrue(f.mcas.compareAndSet(List.of(new Update<>(f.cellA, f.a1, a2))));
          f.finishVictim();
          assertSame(a2, f.mcas.read(f.cellA));
          assertSame(f.b1, f.mcas.read(f.cellB));
        });
  }

  @Test
  void helperDecidesFailureAndRestoresEveryCell() {
    var f = new Fixture("mcas.afterInstall");
    scenario(
        f,
        () -> {
          var wrong = new Tag("wrong");
          f.freezeVictim(
              List.of(
                  new Update<>(f.cellA, f.a0, f.a1),
                  new Update<>(f.cellB, f.b0, f.b1),
                  new Update<>(f.cellC, wrong, new Tag("c1"))));
          assertSame(f.a0, f.mcas.read(f.cellA)); // helps, decides FAILED, restores A and B
          assertSame(f.b0, f.mcas.read(f.cellB));
          assertSame(f.c0, f.mcas.read(f.cellC));
          f.finishVictim();
          assertEquals(false, f.victimResult.get());
          assertTrue(
              f.cellA.holdsPlainValue() && f.cellB.holdsPlainValue() && f.cellC.holdsPlainValue());
        });
  }

  @Test
  void frozenBeforeTheDecisionIsStillFinishedByReader() {
    var f = new Fixture("mcas.beforeStatus");
    scenario(
        f,
        () -> {
          f.freezeVictim(f.both());
          assertInstanceOf(Descriptor.class, f.cellB.slot.get(), "every cell holds the descriptor");
          assertSame(f.b1, f.mcas.read(f.cellB));
          f.finishVictim();
          assertEquals(true, f.victimResult.get());
        });
  }

  @Test
  void frozenAfterTheDecisionLeavesNothingBlocked() {
    var f = new Fixture("mcas.afterStatus");
    scenario(
        f,
        () -> {
          f.freezeVictim(f.both());
          assertSame(f.a1, f.mcas.read(f.cellA));
          assertSame(f.b1, f.mcas.read(f.cellB));
          f.finishVictim();
          assertEquals(true, f.victimResult.get());
          assertTrue(f.cellA.holdsPlainValue() && f.cellB.holdsPlainValue());
        });
  }

  /**
   * Linearization point of a failed call: the status CAS decides for everybody. The victim saw a
   * mismatch and is about to write FAILED; a rival makes the call applicable and a reader decides
   * SUCCEEDED first. The victim's late FAILED must lose, so it returns true.
   */
  @Test
  void lateFailedVerdictLosesToTheDecisionOfAnotherThread() {
    var f = new Fixture("mcas.beforeStatus");
    scenario(
        f,
        () -> {
          var x = new Tag("x");
          assertTrue(f.mcas.compareAndSet(List.of(new Update<>(f.cellB, f.b0, x)))); // B mismatches
          f.freezeVictim(f.both()); // the victim saw x in B and holds verdict FAILED
          assertTrue(f.mcas.compareAndSet(List.of(new Update<>(f.cellB, x, f.b0))));
          assertSame(f.a1, f.mcas.read(f.cellA)); // a helper installs B and decides SUCCEEDED
          f.finishVictim();
          assertSame(f.a1, f.mcas.read(f.cellA));
          assertSame(f.b1, f.mcas.read(f.cellB));
          assertEquals(true, f.victimResult.get(), "the operation took effect, so it returns true");
        });
  }
}
