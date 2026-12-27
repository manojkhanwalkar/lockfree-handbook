package handbook.ex23_stm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Hook;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** One thread, no conflicts: the contracts and the plain commit, abort and exception paths. */
class SequentialTest {
  private static TxObject<Cell> cell(long value) {
    return new TxObject<>(new Cell(value), Cell::copy);
  }

  @Test
  void committedWriteIsVisibleToPeek() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> a = cell(5);
      long result =
          stm.run(() -> {
            Cell draft = a.open();
            draft.value += 1;
            return draft.value;
          });
      assertEquals(6, result);
      assertEquals(6, a.peek().value);
      assertEquals(1, stm.commits());
      assertEquals(0, stm.aborts());
    });
  }

  @Test
  void reopeningReturnsTheSameDraftAndPeekDoesNotSeeIt() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> a = cell(5);
      stm.run(() -> {
        Cell first = a.open();
        first.value = 9;
        assertSame(first, a.open());
        // The draft is private until commit: even this transaction's peek sees the old one.
        assertEquals(5, a.peek().value);
        return null;
      });
      assertEquals(9, a.peek().value);
    });
  }

  @Test
  void initialValueIsCopiedAndPeekReturnsCopies() {
    Guard.run(() -> {
      Cell initial = new Cell(1);
      TxObject<Cell> a = new TxObject<>(initial, Cell::copy);
      initial.value = 100;
      Cell seen = a.peek();
      assertEquals(1, seen.value);
      seen.value = 200;
      assertEquals(1, a.peek().value);
      assertNotSame(seen, a.peek());
    });
  }

  @Test
  void userExceptionAbortsAndPropagatesWithoutRetry() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> a = cell(5);
      AtomicInteger attempts = new AtomicInteger();
      Transaction[] seen = new Transaction[1];
      IllegalArgumentException boom = new IllegalArgumentException("boom");
      IllegalArgumentException thrown =
          Guard.thrown(
              IllegalArgumentException.class,
              () ->
                  stm.run(() -> {
                    attempts.incrementAndGet();
                    a.open().value = 99;
                    seen[0] = Transaction.current();
                    throw boom;
                  }));
      assertEquals(
          Transaction.Status.ABORTED, seen[0].status(), "the failed attempt must be aborted");
      assertSame(boom, thrown);
      assertEquals(1, attempts.get(), "a user exception must not be retried");
      assertEquals(5, a.peek().value, "the write of the failed body must not be visible");
      assertNull(Transaction.current(), "the thread must not keep a finished transaction");
      assertEquals(0, stm.commits());
      // The thread and the object are both still usable.
      assertEquals(6L, (long) stm.run(() -> ++a.open().value));
    });
  }

  @Test
  void userErrorAlsoAbortsAndPropagates() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> a = cell(5);
      AssertionError boom = new AssertionError("boom");
      AssertionError thrown =
          Guard.thrown(
              AssertionError.class,
              () ->
                  stm.run(() -> {
                    a.open().value = 99;
                    throw boom;
                  }));
      assertSame(boom, thrown);
      assertEquals(5, a.peek().value);
    });
  }

  @Test
  void hookSeesAfterOpenThenBeforeCommit() {
    Guard.run(() -> {
      List<String> points = new ArrayList<>();
      Atomically stm = new Atomically(new Polite(), points::add, 10);
      TxObject<Cell> a = cell(0);
      TxObject<Cell> b = cell(0);
      stm.run(() -> {
        a.open();
        b.open();
        a.open(); // reopening reaches the hook too
        return null;
      });
      assertEquals(
          List.of("stm.afterOpen", "stm.afterOpen", "stm.afterOpen", "stm.beforeCommit"), points);
    });
  }

  @Test
  void throwingHookAbortsAndPropagates() {
    Guard.run(() -> {
      Hook failing =
          point -> {
            if (point.equals("stm.beforeCommit")) {
              throw new IllegalStateException("hook failed");
            }
          };
      Atomically stm = new Atomically(new Polite(), failing, 10);
      TxObject<Cell> a = cell(5);
      IllegalStateException e =
          Guard.thrown(
              IllegalStateException.class,
              () ->
                  stm.run(() -> {
                    a.open().value = 7;
                    return null;
                  }));
      assertEquals("hook failed", e.getMessage());
      assertEquals(5, a.peek().value);
      assertNull(Transaction.current());
    });
  }

  @Test
  void openOutsideTransactionIsRejected() {
    Guard.run(() -> {
      TxObject<Cell> a = cell(1);
      IllegalStateException e = Guard.thrown(IllegalStateException.class, a::open);
      assertTrue(e.getMessage().contains("inside Atomically.run"));
    });
  }

  @Test
  void nestedRunIsRejectedAndTheOuterTransactionAborts() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> a = cell(1);
      Transaction[] outer = new Transaction[1];
      Guard.thrown(
          IllegalStateException.class,
          () ->
              stm.run(() -> {
                a.open().value = 50;
                outer[0] = Transaction.current();
                return stm.run(() -> 1);
              }));
      assertEquals(
          Transaction.Status.ABORTED, outer[0].status(), "the outer transaction must be aborted");
      assertEquals(1, a.peek().value);
      assertNull(Transaction.current());
    });
  }

  @Test
  void idsAreUniqueAcrossInstances() {
    Guard.run(() -> {
      Transaction first = new Atomically().begin();
      Transaction second = new Atomically().begin();
      assertTrue(first.id() < second.id(), "ids come from one process-wide counter");
    });
  }

  @Test
  void constructorsRejectBadArguments() {
    Guard.run(() -> {
      assertThrows(NullPointerException.class, () -> new TxObject<Cell>(null, Cell::copy));
      assertThrows(NullPointerException.class, () -> new TxObject<>(new Cell(1), null));
      assertThrows(NullPointerException.class, () -> new TxObject<>(new Cell(1), c -> null));
      assertThrows(NullPointerException.class, () -> new Atomically(null));
      assertThrows(NullPointerException.class, () -> new Atomically(new Polite(), null, 1));
      assertThrows(
          IllegalArgumentException.class, () -> new Atomically(new Polite(), Hook.NONE, 0));
      assertThrows(IllegalArgumentException.class, () -> new Polite(-1, n -> {}));
      assertThrows(NullPointerException.class, () -> new Polite(1, null));
      assertThrows(NullPointerException.class, () -> new Atomically().run(null));
      assertThrows(IllegalArgumentException.class, () -> new Bank(new Atomically(), 1, 5));
      Bank bank = new Bank(new Atomically(), 2, 5);
      assertThrows(IllegalArgumentException.class, () -> bank.transfer(1, 1, 1));
    });
  }

  @Test
  void copyFunctionReturningNullIsReportedOnOpen() {
    Guard.run(() -> {
      AtomicInteger calls = new AtomicInteger();
      // The first call (the constructor's) is fine; the next one, inside open, returns null.
      TxObject<Cell> a =
          new TxObject<>(new Cell(1), c -> calls.getAndIncrement() == 0 ? new Cell(c.value) : null);
      Atomically stm = new Atomically();
      NullPointerException e =
          Guard.thrown(NullPointerException.class, () -> stm.run(() -> a.open()));
      assertTrue(e.getMessage().contains("copy function returned null"));
      assertNull(Transaction.current());
    });
  }

  @Test
  void transactionStatusIsOneWayAndAbortReportsWhoWon() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      Transaction first = stm.begin();
      Transaction second = stm.begin();
      assertTrue(first.id() < second.id());
      assertTrue(first.isActive());
      assertTrue(first.abort());
      assertFalse(first.abort(), "only the first abort changes anything");
      assertEquals(Transaction.Status.ABORTED, first.status());
      assertFalse(first.commit(), "an aborted transaction cannot commit");
      assertTrue(second.commit());
      assertFalse(second.abort(), "a committed transaction cannot be aborted");
      assertEquals(Transaction.Status.COMMITTED, second.status());
      assertFalse(second.isActive());
      assertThrows(NullPointerException.class, () -> second.within(null));
    });
  }

  @Test
  void withinRestoresThePreviousTransaction() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      Transaction outer = stm.begin();
      Transaction inner = stm.begin();
      outer.within(() -> {
        assertSame(inner, inner.within(Transaction::current));
        assertSame(outer, Transaction.current());
        return null;
      });
      assertNull(Transaction.current());
    });
  }

  @Test
  void bankTransferAndAuditOnOneThread() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      Bank bank = new Bank(stm, 3, 100);
      bank.transfer(0, 2, 30);
      bank.transfer(2, 1, 5);
      assertEquals(70, bank.account(0).peek().value);
      assertEquals(105, bank.account(1).peek().value);
      assertEquals(125, bank.account(2).peek().value);
      assertEquals(300, bank.audit());
      assertEquals(300, bank.committedTotal());
      assertEquals(300, bank.total());
    });
  }
}
