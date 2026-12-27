package handbook.ex23_stm;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/**
 * Runs the STM: transfers with auditors, a scripted livelock and how a polite manager avoids it, a
 * thread frozen mid-transaction, and the zombie pitfall.
 */
public final class Demo {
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

  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("Check failed: " + message);
    }
  }

  private static TxObject<Cell> cell(long value) {
    return new TxObject<>(new Cell(value), Cell::copy);
  }

  private static void write(Transaction tx, TxObject<Cell> a, long value) {
    tx.within(() -> {
      a.open().value = value;
      return null;
    });
  }

  private static void runScenarios() {
    System.out.println("seed " + Config.seed());
    bank();
    livelock();
    frozen();
    zombie();
  }

  private static void bank() {
    System.out.println("== Scenario 1: transfers while auditors add up all balances ==");
    int movers = Config.threads();
    Atomically stm = new Atomically();
    Bank bank = new Bank(stm, 10, 1_000);
    AtomicInteger done = new AtomicInteger();
    AtomicInteger audits = new AtomicInteger();
    Workers.run(
        movers + 1,
        Duration.ofSeconds(30),
        id -> {
          Random random = Config.random("stm.demo." + id);
          if (id < movers) {
            try {
              for (int i = 0; i < 1_000; i++) {
                int from = random.nextInt(10);
                bank.transfer(from, (from + 1 + random.nextInt(9)) % 10, 1 + random.nextInt(50));
              }
            } finally {
              // Counted even on failure, so the auditors always stop and the real error shows.
              done.incrementAndGet();
            }
          } else {
            for (int i = 0; i < 20 || done.get() < movers; i++) {
              check(bank.audit() == bank.total(), "an audit saw the wrong total");
              audits.incrementAndGet();
            }
          }
        });
    System.out.println(
        "  commits "
            + stm.commits()
            + ", aborted attempts "
            + stm.aborts()
            + ", audits "
            + audits.get()
            + ", total "
            + bank.committedTotal()
            + " (expected "
            + bank.total()
            + ")");
    check(bank.committedTotal() == bank.total(), "the total changed");
  }

  private static void livelock() {
    System.out.println("== Scenario 2: two transactions abort each other (scripted) ==");
    int attempts = 20;
    TxObject<Cell> a = cell(0);
    Atomically[] box = new Atomically[1];
    // Just before our commit, a rival opens the same object and aborts us.
    Hook rivalStrikes =
        point -> {
          if (point.equals("stm.beforeCommit")) {
            write(box[0].begin(), a, 100);
          }
        };
    box[0] = new Atomically(new Aggressive(), rivalStrikes, attempts);
    boolean gaveUp = false;
    try {
      box[0].run(() -> ++a.open().value);
    } catch (Atomically.ContentionException e) {
      gaveUp = true;
    }
    System.out.println(
        "  aggressive: "
            + box[0].aborts()
            + " aborted attempts, "
            + box[0].commits()
            + " commits, gave up: "
            + gaveUp);
    check(gaveUp && box[0].commits() == 0, "the scripted livelock should commit nothing");

    TxObject<Cell> b = cell(0);
    Transaction[] rival = new Transaction[1];
    Atomically polite =
        new Atomically(
            new Polite(
                4,
                n -> {
                  if (rival[0].isActive()) {
                    rival[0].commit();
                  }
                }));
    rival[0] = polite.begin();
    write(rival[0], b, 100);
    long result = polite.run(() -> ++b.open().value);
    System.out.println(
        "  polite: waited, the rival committed first, then we committed "
            + result
            + " with "
            + polite.aborts()
            + " aborts");
    check(result == 101 && polite.aborts() == 0, "polite should let the rival finish");
  }

  private static void frozen() {
    System.out.println("== Scenario 3: a thread frozen mid-transaction ==");
    StallTest.Gate gate = new StallTest.Gate("stm.afterOpen", 1);
    Atomically stm = new Atomically(new Polite(), gate, Atomically.DEFAULT_MAX_ATTEMPTS);
    Bank bank = new Bank(stm, 5, 100);
    AtomicInteger victimAttempts = new AtomicInteger();
    boolean finished;
    try {
      finished =
          StallTest.othersFinish(
              gate,
              1,
              id ->
                  stm.run(() -> {
                    victimAttempts.incrementAndGet();
                    bank.account(0).open().value -= 1;
                    bank.account(1).open().value += 1;
                    return null;
                  }),
              3,
              id -> {
                Random random = Config.random("stm.demo.stall." + id);
                for (int i = 0; i < 100; i++) {
                  bank.transfer(0, 1 + random.nextInt(4), 1 + random.nextInt(5));
                }
              },
              Duration.ofSeconds(20),
              Duration.ofSeconds(20));
    } finally {
      gate.release();
    }
    System.out.println(
        "  others finished while one owner was frozen: "
            + finished
            + "; the frozen transaction ran "
            + victimAttempts.get()
            + " attempts (aborted, then retried after release)");
    check(finished, "others should finish while an owner is frozen");
    check(victimAttempts.get() >= 2, "the frozen owner should have been aborted");
    check(bank.committedTotal() == bank.total(), "the total changed");
  }

  private static void zombie() {
    System.out.println("== Scenario 4: the pitfall, no status re-check after open ==");
    long broken = zombieSum(false);
    System.out.println("  without the re-check the body saw a sum of " + broken + " (never 100)");
    check(broken == 110, "the broken variant should see 110");
    boolean stopped = false;
    try {
      zombieSum(true);
    } catch (TransactionAbortedException e) {
      stopped = true;
    }
    System.out.println("  with the re-check the body was stopped before it saw y: " + stopped);
    check(stopped, "the re-check should stop the body");
  }

  /**
   * Opens x and y (which sum to 100) while a rival moves 10 across between the two opens.
   *
   * @param recheck whether open re-checks its status
   * @return the sum the body saw
   */
  static long zombieSum(boolean recheck) {
    Atomically stm = new Atomically(new Aggressive(), Hook.NONE, 5, recheck);
    TxObject<Cell> x = cell(60);
    TxObject<Cell> y = cell(40);
    Transaction slow = stm.begin();
    Cell oldX = slow.within(x::open);
    Transaction fast = stm.begin();
    fast.within(() -> {
      x.open().value -= 10;
      y.open().value += 10;
      return null;
    });
    check(fast.commit(), "the rival should commit");
    Cell newY = slow.within(y::open);
    return oldX.value + newY.value;
  }
}
