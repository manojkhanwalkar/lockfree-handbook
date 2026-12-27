package handbook.ex24_mcas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * A stale helper: it read the status while the operation was open, stalled, and acts after the
 * operation was decided and its owner returned. Two threads are frozen, the test thread is the
 * rival; every latch is opened in a finally block.
 */
class StaleHelperTest {
  private static final Duration LIMIT = Duration.ofSeconds(30);

  @Test
  void staleHelperUndoesItsInstallAfterTheOwnerHasReturned() {
    var a0 = new Tag("a0");
    var v = new Tag("v");
    var j0 = new Tag("j0");
    var k0 = new Tag("k0");
    var cellA = new Cell<Tag>(a0);
    var cellJ = new Cell<Tag>(v); // not the owner's expected value: the owner will see a mismatch
    var cellK = new Cell<Tag>(k0);
    var ownerAt = new CountDownLatch(1);
    var ownerGo = new CountDownLatch(1);
    var helperAt = new CountDownLatch(1);
    var helperGo = new CountDownLatch(1);
    var helperSettles = new AtomicInteger();
    var mcas =
        new MultiCas(point -> {
          String thread = Thread.currentThread().getName();
          if ("owner".equals(thread) && "mcas.beforeStatus".equals(point)) {
            freeze(ownerAt, ownerGo);
          }
          // The helper's second settle is its Install in K (the first is the one in J).
          if ("helper".equals(thread)
              && "mcas.beforeSettle".equals(point)
              && helperSettles.incrementAndGet() == 2) {
            freeze(helperAt, helperGo);
          }
        });
    var ownerResult = new AtomicReference<Boolean>();
    var ownerFailure = new AtomicReference<Throwable>();
    var helperFailure = new AtomicReference<Throwable>();
    Thread owner =
        Schedule.daemon(
            "owner",
            () ->
                ownerResult.set(
                    mcas.compareAndSet(
                        List.of(
                            new Update<>(cellA, a0, new Tag("a1")),
                            new Update<>(cellJ, j0, new Tag("j1")),
                            new Update<>(cellK, k0, new Tag("k1"))))),
            ownerFailure,
            0);
    Thread helper = Schedule.daemon("helper", () -> mcas.read(cellA), helperFailure, 0);
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          try {
            owner.start();
            assertTrue(ownerAt.await(5, TimeUnit.SECONDS), "the owner never reached the decision");
            // The owner has seen the mismatch in J and is about to write FAILED. J goes back to the
            // owner's expected value, so a helper now finds the operation applicable.
            assertTrue(mcas.compareAndSet(List.of(new Update<>(cellJ, v, j0))));
            helper.start();
            assertTrue(helperAt.await(5, TimeUnit.SECONDS), "the helper never reached K");
            assertInstanceOf(Install.class, cellK.slot.get(), "the helper's Install sits in K");
            ownerGo.countDown();
            owner.join(5_000);
            assertFalse(owner.isAlive(), "the owner did not finish");
            assertNull(ownerFailure.get(), "the owner failed");
            assertEquals(false, ownerResult.get(), "the owner's decision FAILED came first");
            assertInstanceOf(
                Install.class,
                cellK.slot.get(),
                "the owner has returned, yet K still holds an Install of its operation");
            assertTrue(cellA.holdsPlainValue() && cellJ.holdsPlainValue(), "the owner's pass");
          } finally {
            ownerGo.countDown();
            helperGo.countDown();
          }
          helper.join(5_000);
          assertFalse(helper.isAlive(), "the helper did not finish");
          assertNull(helperFailure.get(), "the helper failed");
          // The helper acted on a stale status: it put the descriptor back into K, then cleaned up.
          assertTrue(cellK.holdsPlainValue(), "no descriptor may stay in K");
          assertSame(k0, mcas.read(cellK));
          assertSame(a0, mcas.read(cellA));
          assertSame(j0, mcas.read(cellJ));
        });
  }

  private static void freeze(CountDownLatch reached, CountDownLatch go) {
    reached.countDown();
    try {
      go.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
