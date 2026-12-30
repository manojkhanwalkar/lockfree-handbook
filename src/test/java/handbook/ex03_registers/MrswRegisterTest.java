package handbook.ex03_registers;

import static handbook.ex03_registers.RegisterModel.REGISTER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.History;
import handbook.common.Hook;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import handbook.ex03_registers.RegisterModel.Read;
import handbook.ex03_registers.RegisterModel.Write;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class MrswRegisterTest {
  private static final Duration LIMIT = Duration.ofSeconds(30);

  @Test
  void everyReaderSeesInitialThenEachWrite() {
    MrswRegister<Integer> r = new MrswRegister<>(3, 7);
    for (int i = 0; i < 3; i++) {
      assertEquals(7, r.read(i));
    }
    for (int v = 1; v <= 4; v++) {
      r.write(v);
      for (int i = 0; i < 3; i++) {
        assertEquals(v, r.read(i));
      }
    }
  }

  @Test
  void rejectsBadArguments() {
    assertThrows(IllegalArgumentException.class, () -> new MrswRegister<>(0, 1));
    assertThrows(NullPointerException.class, () -> new MrswRegister<>(2, 1, null, true));
    MrswRegister<Integer> r = new MrswRegister<>(2, 0);
    assertThrows(IndexOutOfBoundsException.class, () -> r.read(2));
    assertThrows(IndexOutOfBoundsException.class, () -> r.read(-1));
  }

  @Test
  void secondWriterThreadIsRejected() {
    MrswRegister<Integer> r = new MrswRegister<>(2, 0);
    r.write(1);
    AtomicInteger rejected = new AtomicInteger();
    Thread t =
        new Thread(() -> {
          try {
            r.write(2);
          } catch (IllegalStateException e) {
            rejected.incrementAndGet();
          }
        });
    t.setDaemon(true);
    t.start();
    assertTimeoutPreemptively(LIMIT, () -> t.join());
    assertEquals(1, rejected.get());
    assertEquals(1, r.read(0), "the rejected write must not be visible");
  }

  /**
   * Counts hook calls. This shows the straight-line shape (n cell stores per write, one collect per
   * read) but it cannot prove that there is no loop that depends on other threads; that comes from
   * reading the code (every loop is bounded by n) and from the stall tests.
   */
  @Test
  void hookCountsMatchTheFixedStepShape() {
    int n = 4;
    List<String> points = new ArrayList<>();
    MrswRegister<Integer> r = new MrswRegister<>(n, 0, points::add, true);
    r.write(1);
    assertEquals(n, points.stream().filter("mrsw.write.afterCell"::equals).count());
    points.clear();
    r.read(2);
    assertEquals(List.of("mrsw.read.afterCollect"), points);
  }

  /**
   * Runs the classic inversion deterministically on one thread: the hook fires after the writer
   * stored the new value for reader 0 only. Reader 0 reads (new), then reader 1 reads, after reader
   * 0 returned. Returns {reader0's value, reader1's value}.
   */
  private static int[] inversionProbe(Function<Hook, Mrsw<Integer>> factory) {
    int[] seen = {-1, -1};
    Mrsw<Integer>[] self = newHolder();
    AtomicInteger stores = new AtomicInteger();
    self[0] =
        factory.apply(point -> {
          // Interfere once: after the first cell store, before the second.
          if (point.equals("mrsw.write.afterCell") && stores.incrementAndGet() == 1) {
            seen[0] = self[0].read(0);
            seen[1] = self[0].read(1);
          }
        });
    self[0].write(1);
    return seen;
  }

  @SuppressWarnings("unchecked")
  private static Mrsw<Integer>[] newHolder() {
    return new Mrsw[1];
  }

  @Test
  void brokenRegisterShowsNewThenOld() {
    int[] seen = inversionProbe(hook -> new BrokenMrswRegister<>(2, 0, hook));
    assertEquals(1, seen[0], "reader 0 sees the new value");
    assertEquals(0, seen[1], "reader 1, starting after reader 0 returned, sees the OLD value");
  }

  @Test
  void realRegisterNeverShowsNewThenOld() {
    int[] seen = inversionProbe(hook -> new MrswRegister<>(2, 0, hook, true));
    assertEquals(1, seen[0]);
    assertEquals(1, seen[1], "the copy step passes the new value on to reader 1");
  }

  /**
   * The same probe recorded as a timed history is rejected for the broken register and accepted for
   * the real one, which also proves the register model can tell the two apart.
   */
  @Test
  void recordedInversionIsRejectedForBrokenAndAcceptedForReal() {
    assertFalse(recordedInversionHistoryIsLinearizable(true));
    assertTrue(recordedInversionHistoryIsLinearizable(false));
  }

  private static boolean recordedInversionHistoryIsLinearizable(boolean broken) {
    History history = new History(3);
    Mrsw<Integer>[] self = newHolder();
    AtomicInteger stores = new AtomicInteger();
    Hook hook =
        point -> {
          if (point.equals("mrsw.write.afterCell") && stores.incrementAndGet() == 1) {
            history.record(1, new Read(), () -> self[0].read(0));
            history.record(2, new Read(), () -> self[0].read(1));
          }
        };
    self[0] = broken ? new BrokenMrswRegister<>(2, 0, hook) : new MrswRegister<>(2, 0, hook, true);
    history.record(
        0,
        new Write(1),
        () -> {
          self[0].write(1);
          return null;
        });
    return LinChecker.isLinearizable(history.calls(), REGISTER);
  }

  /** One writer thread (id 0) and three readers (ids 1 to 3, slots 0 to 2), 2,000 histories. */
  @Test
  void recordedHistoriesAreLinearizable() {
    for (int run = 0; run < 2_000; run++) {
      Random random = Config.random(Config.seed(), run);
      int writes = 1 + random.nextInt(5);
      MrswRegister<Integer> r = new MrswRegister<>(3, 0);
      History history = new History(4);
      Workers.run(
          4,
          LIMIT,
          id -> {
            for (int c = 0; c < (id == 0 ? writes : 5); c++) {
              if (id == 0) {
                int v = c + 1;
                history.record(
                    0,
                    new Write(v),
                    () -> {
                      r.write(v);
                      return null;
                    });
              } else {
                history.record(id, new Read(), () -> r.read(id - 1));
              }
            }
          });
      assertTrue(
          LinChecker.isLinearizable(history.calls(), REGISTER),
          "run " + run + " not linearizable: " + history.calls());
    }
  }

  /**
   * Each reader's own reads never go backwards while the writer counts up. On x86 a missing copy
   * step is not caught here (this is weaker than the history check above); a plain per-reader
   * monotonicity bug, such as comparing stamps the wrong way, is.
   */
  @Test
  void eachReaderSeesNondecreasingValuesAndTheFinalOne() {
    int readers = Config.threads() - 1;
    int writes = 20_000;
    // Owner checks off: the final reads below run on this thread after the workers finished (the
    // join orders them), so each slot is still used by one thread at a time.
    MrswRegister<Integer> r = new MrswRegister<>(readers, 0, Hook.NONE, false);
    Workers.run(
        readers + 1,
        LIMIT,
        id -> {
          if (id == 0) {
            for (int v = 1; v <= writes; v++) {
              r.write(v);
            }
            return;
          }
          int last = 0;
          for (int i = 0; i < 20_000; i++) {
            int v = r.read(id - 1);
            assertTrue(v >= last, "reader " + id + " went back from " + last + " to " + v);
            assertTrue(v <= writes);
            last = v;
          }
        });
    for (int i = 0; i < readers; i++) {
      assertEquals(writes, r.read(i), "after the writer finished, every reader sees the last");
    }
  }

  /** A reader frozen after collecting, before copying, must not stop the writer or readers. */
  @Test
  void othersFinishWhileOneReaderIsFrozenAfterCollecting() {
    var gate = new StallTest.Gate("mrsw.read.afterCollect", 1);
    var r = new MrswRegister<Integer>(4, 0, gate, true);
    // Ids: victim 0 reads slot 0; others are ids 1 (writer), 2 and 3 (readers, slots 2 and 3).
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> r.read(0),
            3,
            id -> {
              if (id == 1) {
                for (int v = 1; v <= 2_000; v++) {
                  r.write(v);
                }
              } else {
                for (int i = 0; i < 2_000; i++) {
                  r.read(id);
                }
              }
            },
            Duration.ofSeconds(20),
            Duration.ofSeconds(20));
    assertTrue(ok, "others must finish while a reader is frozen between collect and copy");
  }

  /** The writer frozen after its first cell store must not stop the readers (they may see old). */
  @Test
  void readersFinishWhileTheWriterIsFrozenMidWrite() {
    var gate = new StallTest.Gate("mrsw.write.afterCell", 1);
    var r = new MrswRegister<Integer>(3, 0, gate, true);
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> r.write(1),
            3,
            id -> {
              for (int i = 0; i < 2_000; i++) {
                r.read(id - 1);
              }
            },
            Duration.ofSeconds(20),
            Duration.ofSeconds(20));
    assertTrue(ok, "readers must finish while the writer is frozen mid-write");
  }

  @Test
  void lastReaderFinishesWhileAllOthersAreFrozen() {
    int victims = 3;
    var gate = new StallTest.Gate("mrsw.read.afterCollect", victims);
    var r = new MrswRegister<Integer>(4, 0, gate, true);
    boolean ok =
        StallTest.othersFinish(
            gate,
            victims,
            id -> r.read(id),
            1,
            id -> {
              for (int i = 0; i < 2_000; i++) {
                r.read(3);
              }
            },
            Duration.ofSeconds(20),
            Duration.ofSeconds(20));
    assertTrue(ok, "the one running reader must finish while three others are frozen");
  }
}
