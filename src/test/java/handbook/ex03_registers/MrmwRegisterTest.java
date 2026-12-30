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
import handbook.ex03_registers.MrmwRegister.Label;
import handbook.ex03_registers.RegisterModel.Read;
import handbook.ex03_registers.RegisterModel.Write;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.junit.jupiter.api.Test;

class MrmwRegisterTest {
  private static final Duration LIMIT = Duration.ofSeconds(30);

  @Test
  void readsInitialThenTheLatestWriteFromAnySlot() {
    MrmwRegister r = new MrmwRegister(3, 9);
    assertEquals(9, r.read(0));
    r.write(2, 5);
    for (int i = 0; i < 3; i++) {
      assertEquals(5, r.read(i));
    }
    r.write(0, 6);
    r.write(1, 7);
    assertEquals(7, r.read(2));
    r.write(0, 8);
    assertEquals(8, r.read(1), "a later write wins whichever slot wrote earlier");
  }

  @Test
  void rejectsBadArguments() {
    assertThrows(IllegalArgumentException.class, () -> new MrmwRegister(0, 1));
    assertThrows(NullPointerException.class, () -> new MrmwRegister(2, 1, null, true));
    MrmwRegister r = new MrmwRegister(2, 0);
    assertThrows(IndexOutOfBoundsException.class, () -> r.read(2));
    assertThrows(IndexOutOfBoundsException.class, () -> r.write(2, 1));
  }

  @Test
  void labelOrderIsStampThenWriterId() {
    assertTrue(new Label(2, 0, 0).after(new Label(1, 9, 0)));
    assertFalse(new Label(1, 9, 0).after(new Label(2, 0, 0)));
    assertTrue(new Label(1, 2, 0).after(new Label(1, 1, 0)));
    assertFalse(new Label(1, 1, 0).after(new Label(1, 2, 0)));
    assertFalse(new Label(1, 1, 0).after(new Label(1, 1, 0)));
  }

  /**
   * Two writes overlap: writer 0 collects, then writer 1 writes completely, then writer 0 stores.
   * Both pick stamp 1, and the id decides: writer 1's value is the later one in the register's
   * order, so it is what a read returns.
   */
  @Test
  void equalStampsAreBrokenByWriterId() {
    MrmwRegister[] self = new MrmwRegister[1];
    AtomicInteger collects = new AtomicInteger();
    self[0] =
        new MrmwRegister(
            2,
            0,
            point -> {
              if (point.equals("mrmw.write.afterCollect") && collects.incrementAndGet() == 1) {
                self[0].write(1, 22); // nested: also sees stamp 0, so also picks stamp 1
              }
            },
            true);
    self[0].write(0, 11);
    assertEquals(22, self[0].read(0), "(1, writer 1) beats (1, writer 0)");
    assertEquals(22, self[0].read(1));
  }

  /** The mirror image: the lower id writes second, and loses the tie as well. */
  @Test
  void theLowerIdLosesTheTieEvenWhenItWritesLast() {
    MrmwRegister[] self = new MrmwRegister[1];
    AtomicInteger collects = new AtomicInteger();
    self[0] =
        new MrmwRegister(
            2,
            0,
            point -> {
              if (point.equals("mrmw.write.afterCollect") && collects.incrementAndGet() == 1) {
                self[0].write(0, 11);
              }
            },
            true);
    self[0].write(1, 22);
    assertEquals(22, self[0].read(0));
  }

  /** Four threads each write and read, 2,000 recorded histories checked against the model. */
  @Test
  void recordedHistoriesAreLinearizable() {
    for (int run = 0; run < 2_000; run++) {
      long base = Config.seed() + run;
      MrmwRegister r = new MrmwRegister(4, 0);
      History history = new History(4);
      Workers.run(
          4,
          LIMIT,
          id -> {
            Random random = Config.random(base * 31, id);
            for (int c = 0; c < 5; c++) {
              if (random.nextBoolean()) {
                int v = id * 10 + c + 1; // distinct across calls, so a wrong value shows up
                history.record(
                    id,
                    new Write(v),
                    () -> {
                      r.write(id, v);
                      return null;
                    });
              } else {
                history.record(id, new Read(), () -> r.read(id));
              }
            }
          });
      assertTrue(
          LinChecker.isLinearizable(history.calls(), REGISTER),
          "run " + run + " not linearizable: " + history.calls());
    }
  }

  /** After all writers finish, every slot reads the same value, and it is one that was written. */
  @Test
  void allSlotsAgreeOnSomeWrittenValueAfterContention() {
    int threads = Config.threads();
    // Owner checks off: the final reads run on this thread after the workers finished.
    MrmwRegister r = new MrmwRegister(threads, 0, Hook.NONE, false);
    AtomicIntegerArray lastWritten = new AtomicIntegerArray(threads);
    Workers.run(
        threads,
        LIMIT,
        id -> {
          int v = 0;
          for (int i = 1; i <= 5_000; i++) {
            v = id * 100_000 + i;
            r.write(id, v);
            assertTrue(r.read(id) != 0, "a read after a write never returns the initial value");
          }
          lastWritten.set(id, v);
        });
    int agreed = r.read(0);
    for (int i = 1; i < threads; i++) {
      assertEquals(agreed, r.read(i));
    }
    boolean isSomeLastWrite = false;
    for (int i = 0; i < threads; i++) {
      isSomeLastWrite |= lastWritten.get(i) == agreed;
    }
    assertTrue(isSomeLastWrite, "the final value must be some thread's last write");
  }

  @Test
  void frozenWriterAfterCollectingDoesNotStopOthers() {
    var gate = new StallTest.Gate("mrmw.write.afterCollect", 1);
    var r = new MrmwRegister(4, 0, gate, true);
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> r.write(0, -1),
            3,
            id -> {
              for (int i = 1; i <= 1_000; i++) {
                r.write(id, i);
                r.read(id);
              }
            },
            Duration.ofSeconds(20),
            Duration.ofSeconds(20));
    assertTrue(ok, "others must finish while one writer is frozen between collect and store");
  }

  @Test
  void frozenWriterInsideInnerRegisterDoesNotStopOthers() {
    var gate = new StallTest.Gate("mrsw.write.afterCell", 1);
    var r = new MrmwRegister(4, 0, gate, true);
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> r.write(0, -1),
            3,
            id -> {
              for (int i = 1; i <= 1_000; i++) {
                r.write(id, i);
                r.read(id);
              }
            },
            Duration.ofSeconds(20),
            Duration.ofSeconds(20));
    assertTrue(ok, "others must finish while one writer is frozen mid-store");
  }

  @Test
  void lastThreadFinishesWhileAllOthersAreFrozen() {
    int victims = 3;
    var gate = new StallTest.Gate("mrmw.write.afterCollect", victims);
    var r = new MrmwRegister(4, 0, gate, true);
    boolean ok =
        StallTest.othersFinish(
            gate,
            victims,
            id -> r.write(id, -1),
            1,
            id -> {
              for (int i = 1; i <= 1_000; i++) {
                r.read(3);
              }
            },
            Duration.ofSeconds(20),
            Duration.ofSeconds(20));
    assertTrue(ok, "the one running thread must finish while three writers are frozen");
  }

  @Test
  void slotUsedByTwoThreadsIsRejected() {
    MrmwRegister r = new MrmwRegister(2, 0);
    r.write(0, 1); // this thread owns slot 0
    AtomicInteger rejected = new AtomicInteger();
    Thread t =
        new Thread(() -> {
          try {
            r.write(0, 2);
          } catch (IllegalStateException e) {
            rejected.incrementAndGet();
          }
        });
    t.setDaemon(true);
    t.start();
    assertTimeoutPreemptively(LIMIT, () -> t.join());
    assertEquals(1, rejected.get());
  }
}
