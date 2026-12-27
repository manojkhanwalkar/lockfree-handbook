package handbook.ex23_stm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Hook;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Scripted conflicts on one thread. A transaction is begun by hand and left active, which is what
 * "another thread frozen in the middle of its transaction" looks like to everyone else, so every
 * schedule here is exact and repeatable.
 */
class ConflictTest {
  private static TxObject<Cell> cell(long value) {
    return new TxObject<>(new Cell(value), Cell::copy);
  }

  /** Opens {@code a} inside {@code tx} and sets it, leaving {@code tx} active. */
  private static void write(Transaction tx, TxObject<Cell> a, long value) {
    tx.within(() -> {
      a.open().value = value;
      return null;
    });
  }

  @Test
  void aggressiveManagerAbortsAnActiveOwnerAtOnce() {
    Guard.run(() -> {
      Atomically stm = new Atomically(new Aggressive());
      TxObject<Cell> a = cell(1);
      Transaction rival = stm.begin();
      write(rival, a, 50);
      long seen = stm.run(() -> a.open().value);
      assertEquals(1, seen, "the rival's uncommitted 50 must not be seen");
      assertEquals(Transaction.Status.ABORTED, rival.status());
      assertFalse(rival.commit(), "the aborted rival cannot commit its 50 afterwards");
      assertEquals(1, a.peek().value);
    });
  }

  @Test
  void politeManagerWaitsAndLetsTheOwnerFinishWithoutAbortingIt() {
    Guard.run(() -> {
      Atomically[] box = new Atomically[1];
      TxObject<Cell> a = cell(1);
      List<Integer> waits = new ArrayList<>();
      Transaction[] rival = new Transaction[1];
      // The wait stands for time passing: the rival finishes during the first wait.
      ContentionManager polite =
          new Polite(
              3,
              n -> {
                waits.add(n);
                if (n == 0) {
                  assertTrue(rival[0].commit());
                }
              });
      box[0] = new Atomically(polite);
      rival[0] = box[0].begin();
      write(rival[0], a, 50);
      long seen = box[0].run(() -> ++a.open().value);
      assertEquals(51, seen, "the waiter saw the rival's committed 50 and added one");
      assertEquals(List.of(0), waits, "one wait was enough; nobody was aborted");
      assertEquals(Transaction.Status.COMMITTED, rival[0].status());
      assertEquals(0, box[0].aborts());
    });
  }

  @Test
  void politeManagerAbortsAFrozenOwnerAfterExactlyMaxWaits() {
    Guard.run(() -> {
      List<Integer> waits = new ArrayList<>();
      Atomically stm = new Atomically(new Polite(3, waits::add));
      TxObject<Cell> a = cell(1);
      Transaction frozen = stm.begin();
      write(frozen, a, 50);
      long seen = stm.run(() -> ++a.open().value);
      assertEquals(2, seen);
      assertEquals(List.of(0, 1, 2), waits, "bounded patience: three waits, then abort");
      assertEquals(Transaction.Status.ABORTED, frozen.status());
    });
  }

  @Test
  void politeWithZeroPatienceBehavesLikeAggressive() {
    Guard.run(() -> {
      List<Integer> waits = new ArrayList<>();
      Atomically stm = new Atomically(new Polite(0, waits::add));
      TxObject<Cell> a = cell(1);
      Transaction rival = stm.begin();
      write(rival, a, 50);
      stm.run(() -> a.open().value);
      assertTrue(waits.isEmpty());
      assertEquals(Transaction.Status.ABORTED, rival.status());
    });
  }

  @Test
  void openingAnObjectOwnedByACommittedOrAbortedTransactionTakesTheRightVersion() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> a = cell(1);
      Transaction committed = stm.begin();
      write(committed, a, 7);
      assertTrue(committed.commit());
      assertEquals(7L, (long) stm.run(() -> a.open().value));
      Transaction aborted = stm.begin();
      write(aborted, a, 99);
      assertTrue(aborted.abort());
      assertEquals(7L, (long) stm.run(() -> a.open().value), "an aborted draft is ignored");
      assertEquals(7, a.peek().value);
    });
  }

  @Test
  void peekDuringAnActiveTransactionShowsTheLastCommittedValue() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> a = cell(1);
      Transaction active = stm.begin();
      write(active, a, 50);
      assertEquals(1, a.peek().value);
      assertTrue(active.commit());
      assertEquals(50, a.peek().value);
    });
  }

  /**
   * The pitfall. Objects x and y always sum to 100. A transaction opens x, is aborted and overtaken
   * by a transaction that moves 10 from x to y and commits, then opens y. With the status re-check
   * it is stopped at y; without it the body would hold the old x (60) and the new y (50) and see
   * 110.
   */
  private static long zombieSum(boolean recheck) {
    Atomically stm = new Atomically(new Aggressive(), Hook.NONE, 5, recheck);
    TxObject<Cell> x = cell(60);
    TxObject<Cell> y = cell(40);
    Transaction slow = stm.begin();
    Cell oldX = slow.within(x::open);
    // The rival aborts "slow" by opening x, moves 10 across and commits.
    Transaction fast = stm.begin();
    fast.within(() -> {
      x.open().value -= 10;
      y.open().value += 10;
      return null;
    });
    assertTrue(fast.commit());
    assertEquals(Transaction.Status.ABORTED, slow.status());
    Cell newY = slow.within(y::open);
    return oldX.value + newY.value;
  }

  @Test
  void recheckStopsTheBodyBeforeItSeesAnInconsistentPair() {
    Guard.run(() -> {
      Atomically stm = new Atomically(new Aggressive(), Hook.NONE, 5);
      TxObject<Cell> x = cell(60);
      TxObject<Cell> y = cell(40);
      Transaction slow = stm.begin();
      slow.within(x::open);
      Transaction fast = stm.begin();
      fast.within(() -> {
        x.open().value -= 10;
        y.open().value += 10;
        return null;
      });
      assertTrue(fast.commit());
      Guard.thrown(TransactionAbortedException.class, () -> slow.within(y::open));
      assertEquals(100, x.peek().value + y.peek().value);
    });
  }

  @Test
  void withoutTheRecheckTheBodyHoldsAnInconsistentPair() {
    Guard.run(() -> {
      // Teaching variant only: 60 (old x) + 50 (new y) is a total that never existed.
      assertEquals(110, zombieSum(false));
      Guard.thrown(TransactionAbortedException.class, () -> zombieSum(true));
    });
  }

  @Test
  void anAbortedBodyThatOpensNothingMoreKeepsAConsistentButStaleView() {
    Guard.run(() -> {
      Atomically stm = new Atomically(new Aggressive());
      TxObject<Cell> x = cell(60);
      TxObject<Cell> y = cell(40);
      Transaction slow = stm.begin();
      Cell heldX = slow.within(x::open);
      Cell heldY = slow.within(y::open);
      Transaction fast = stm.begin();
      fast.within(() -> {
        x.open().value = 0;
        y.open().value = 100;
        return null;
      });
      assertTrue(fast.commit());
      // Doomed, but what it holds is still one moment: 60 + 40, not a mixture.
      assertEquals(100, heldX.value + heldY.value);
      assertEquals(0, x.peek().value);
      assertFalse(slow.commit(), "the stale view can never be committed");
    });
  }

  /**
   * The livelock, scripted. At the moment our transaction is about to commit, a rival opens the
   * same object, which aborts us (Aggressive); our retry opens it again and aborts the rival; the
   * script then starts a new rival, and so on. Nobody ever commits.
   */
  @Test
  void aggressiveManagersLivelockOnAScriptedSchedule() {
    Guard.run(() -> {
      int maxAttempts = 25;
      TxObject<Cell> a = cell(0);
      List<Transaction> rivals = new ArrayList<>();
      Atomically[] box = new Atomically[1];
      Hook rivalAbortsUsJustBeforeCommit =
          point -> {
            // Skip the hook calls caused by the rival's own open.
            if (point.equals("stm.beforeCommit")) {
              Transaction rival = box[0].begin();
              rivals.add(rival);
              write(rival, a, 100);
            }
          };
      box[0] = new Atomically(new Aggressive(), rivalAbortsUsJustBeforeCommit, maxAttempts);
      Atomically.ContentionException e =
          Guard.thrown(
              Atomically.ContentionException.class, () -> box[0].run(() -> ++a.open().value));
      assertTrue(e.getMessage().contains("25"));
      assertEquals(0, box[0].commits(), "nobody committed");
      assertEquals(maxAttempts, box[0].aborts());
      assertEquals(maxAttempts, rivals.size());
      // Each rival except the last was aborted by our next attempt: both sides were aborted.
      long abortedRivals =
          rivals.stream().filter(r -> r.status() == Transaction.Status.ABORTED).count();
      assertEquals(maxAttempts - 1, abortedRivals);
      assertEquals(0, a.peek().value, "no value ever committed");
      assertNull(Transaction.current());
    });
  }

  @Test
  void theSameRivalLetsUsThroughUnderAPoliteManager() {
    Guard.run(() -> {
      // The same collision as above, but the waiting gives the rival time to commit first.
      TxObject<Cell> a = cell(0);
      Transaction[] rival = new Transaction[1];
      List<Integer> waits = new ArrayList<>();
      Atomically stm =
          new Atomically(
              new Polite(
                  4,
                  n -> {
                    waits.add(n);
                    if (rival[0].isActive()) {
                      rival[0].commit();
                    }
                  }));
      rival[0] = stm.begin();
      write(rival[0], a, 100);
      assertEquals(101L, (long) stm.run(() -> ++a.open().value));
      assertEquals(1, stm.commits());
      assertEquals(0, stm.aborts());
      assertEquals(Transaction.Status.COMMITTED, rival[0].status());
      assertEquals(List.of(0), waits);
    });
  }

  @Test
  void aTransactionAbortedWhileWaitingStopsInsteadOfWaitingOn() {
    Guard.run(() -> {
      TxObject<Cell> a = cell(0);
      int[] waits = {0};
      // Our own abort arrives during the first wait; the next loop must notice and stop.
      ContentionManager abortsSelfWhileWaiting =
          new ContentionManager() {
            @Override
            public boolean abortOther(Transaction me, Transaction other, int attempt) {
              waits[0]++;
              me.abort();
              return false;
            }
          };
      Atomically stm = new Atomically(abortsSelfWhileWaiting);
      write(stm.begin(), a, 1);
      Transaction victim = stm.begin();
      Guard.thrown(TransactionAbortedException.class, () -> victim.within(a::open));
      assertEquals(1, waits[0], "no second wait after the abort");
    });
  }

  @Test
  void retriesStopAtTheBoundAndWaitBetweenAttempts() {
    Guard.run(() -> {
      List<Integer> retryDelays = new ArrayList<>();
      Atomically stm = new Atomically(new Polite(2, retryDelays::add), Hook.NONE, 4);
      TxObject<Cell> a = cell(0);
      AtomicInteger bodies = new AtomicInteger();
      Guard.thrown(
          Atomically.ContentionException.class,
          () ->
              stm.run(() -> {
                bodies.incrementAndGet();
                Transaction.current().abort(); // doomed: a rival got here first
                return a.open();
              }));
      assertEquals(4, bodies.get());
      assertEquals(List.of(0, 1, 2), retryDelays, "a delay between attempts, none after the last");
      assertEquals(4, stm.aborts());
    });
  }

  @Test
  void anAbortedCommitIsRetriedAndThenSucceeds() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> a = cell(0);
      AtomicInteger bodies = new AtomicInteger();
      long result =
          stm.run(() -> {
            Cell draft = a.open();
            if (bodies.incrementAndGet() == 1) {
              // Aborted after the last open, so only the commit CAS can find out.
              Transaction.current().abort();
              draft.value = 1000;
            } else {
              draft.value = 5;
            }
            return draft.value;
          });
      assertEquals(5, result);
      assertEquals(2, bodies.get());
      assertEquals(1, stm.aborts());
      assertEquals(5, a.peek().value);
    });
  }

  @Test
  void interruptFlagSurvivesPoliteWaits() {
    Guard.run(() -> {
      Polite polite = new Polite();
      Thread.currentThread().interrupt();
      try {
        polite.beforeRetry(3);
        assertTrue(Thread.currentThread().isInterrupted(), "the wait must not clear the flag");
      } finally {
        assertTrue(Thread.interrupted(), "clear it so later tests are unaffected");
      }
      // Without the flag the real waiter spins briefly.
      polite.beforeRetry(30);
      assertTrue(polite.abortOther(null, null, Polite.DEFAULT_MAX_WAITS));
      assertFalse(polite.abortOther(null, null, 0));
      assertTrue(new Aggressive().abortOther(null, null, 0));
    });
  }
}
