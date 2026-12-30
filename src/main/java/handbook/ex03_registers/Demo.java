package handbook.ex03_registers;

import handbook.common.Config;
import handbook.common.History;
import handbook.common.Hook;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntConsumer;

/**
 * Shows why the copy step matters. Scenario 1: with hooks, reader A returns the new value and then
 * reader B, starting after A returned, returns the old one on the broken register but not on the
 * real one. Scenario 2: many short concurrent histories of both real registers are checked for
 * linearizability. Scenario 3: a writer frozen in the middle of a write does not stop the readers.
 */
public final class Demo {
  private static final Duration LIMIT = Duration.ofSeconds(8);

  private Demo() {}

  /**
   * Runs all scenarios and exits non-zero if a check fails.
   *
   * @param args ignored
   */
  public static void main(String[] args) {
    finish(run(), System::exit);
  }

  /** Calls {@code exit} with status 1 if the demo failed; does nothing on success. */
  static void finish(boolean ok, IntConsumer exit) {
    if (!ok) {
      exit.accept(1);
    }
  }

  /**
   * Runs all scenarios.
   *
   * @return true if every check passed; a failed check is printed and returns false
   */
  static boolean run() {
    return guarded(Demo::runScenarios);
  }

  /** Runs {@code body}; a failed check is printed and reported as false instead of thrown. */
  static boolean guarded(Runnable body) {
    try {
      body.run();
      return true;
    } catch (AssertionError e) {
      System.out.println("FAILED: " + e.getMessage());
      return false;
    }
  }

  private static void runScenarios() {
    System.out.println("handbook.threads=" + Config.threads() + ", seed " + Config.seed());
    inversion();
    linearizable();
    frozenWriter();
    System.out.println("OK");
  }

  /**
   * Scenario 1: a one-thread replay of the bad interleaving. The hook runs after the writer stored
   * the new value (1) for reader 0 only. Reader 0 reads and returns 1. Reader 1 then starts, after
   * reader 0 returned, and must not return anything older than 1.
   */
  private static void inversion() {
    System.out.println("== Scenario 1: reader A sees new, then reader B must not see old ==");
    int[] broken = probe(hook -> new BrokenMrswRegister<>(2, 0, hook));
    System.out.println(
        "  broken (no copy step): A read " + broken[0] + ", then B read " + broken[1]);
    int[] real = probe(hook -> new MrswRegister<>(2, 0, hook, true));
    System.out.println("  real   (with copy)   : A read " + real[0] + ", then B read " + real[1]);
    check(broken[0] == 1 && broken[1] == 0, "the broken register should go new -> old");
    check(real[0] == 1 && real[1] == 1, "the real register must not go back to old");
  }

  /** Writes 1 into a register with initial 0; returns what readers 0 and 1 read mid-write. */
  static int[] probe(Function<Hook, Mrsw<Integer>> factory) {
    int[] seen = {-1, -1};
    Mrsw<Integer>[] self = newHolder();
    AtomicInteger stores = new AtomicInteger();
    self[0] =
        factory.apply(point -> {
          // Interfere once, right after the first cell store (reader 0's cell holds 1,
          // reader 1's still holds 0).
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

  /**
   * Scenario 2: records short concurrent histories (4 threads) of each real register and asks the
   * checker whether each has a legal sequential order that respects real time.
   */
  private static void linearizable() {
    int histories = 300;
    System.out.println("== Scenario 2: " + histories + " recorded histories per register ==");
    int bad = 0;
    for (int run = 0; run < histories; run++) {
      MrswRegister<Integer> r = new MrswRegister<>(3, 0);
      History h = new History(4);
      Workers.run(
          4,
          LIMIT,
          id -> {
            for (int c = 0; c < 4; c++) {
              if (id == 0) {
                int v = c + 1;
                h.record(0, new RegisterModel.Write(v), () -> write(r, v));
              } else {
                h.record(id, new RegisterModel.Read(), () -> r.read(id - 1));
              }
            }
          });
      bad += LinChecker.isLinearizable(h.calls(), RegisterModel.REGISTER) ? 0 : 1;
    }
    System.out.println("  MrswRegister (1 writer, 3 readers): " + bad + " bad histories");
    check(bad == 0, "MrswRegister histories must all be linearizable");
    bad = 0;
    Random seeds = Config.random("demo-mrmw");
    for (int run = 0; run < histories; run++) {
      long base = seeds.nextLong();
      MrmwRegister r = new MrmwRegister(4, 0);
      History h = new History(4);
      Workers.run(
          4,
          LIMIT,
          id -> {
            Random random = Config.random(base, id);
            for (int c = 0; c < 4; c++) {
              if (random.nextBoolean()) {
                int v = id * 10 + c + 1;
                h.record(id, new RegisterModel.Write(v), () -> write(r, id, v));
              } else {
                h.record(id, new RegisterModel.Read(), () -> r.read(id));
              }
            }
          });
      bad += LinChecker.isLinearizable(h.calls(), RegisterModel.REGISTER) ? 0 : 1;
    }
    System.out.println("  MrmwRegister (4 writers and readers): " + bad + " bad histories");
    check(bad == 0, "MrmwRegister histories must all be linearizable");
  }

  private static Object write(MrswRegister<Integer> r, int v) {
    r.write(v);
    return null;
  }

  private static Object write(MrmwRegister r, int me, int v) {
    r.write(me, v);
    return null;
  }

  /**
   * Scenario 3: the writer is frozen after storing one cell. Three readers each finish 5,000 reads
   * anyway (they may return the old value or the new one, but they return). A register guarded by a
   * lock would hold the readers here until the timeout.
   */
  private static void frozenWriter() {
    System.out.println("== Scenario 3: the writer freezes in the middle of a write ==");
    var gate = new StallTest.Gate("mrsw.write.afterCell", 1);
    // Owner checks off: main reads the slots after the worker threads used them (the join in
    // othersFinish orders the two, so the register is still used one thread at a time).
    var r = new MrswRegister<Integer>(3, 0, gate, false);
    boolean finished =
        StallTest.othersFinish(
            gate,
            1,
            id -> r.write(1),
            3,
            id -> {
              for (int i = 0; i < 5_000; i++) {
                r.read(id - 1);
              }
            },
            Duration.ofSeconds(5),
            Duration.ofSeconds(5));
    System.out.println("  readers finished while the writer was frozen: " + finished);
    check(finished, "readers must finish while the writer is frozen");
    check(r.read(0) == 1, "after the release the write is complete and visible");
    System.out.println("  after release every reader sees " + r.read(1));
  }

  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
