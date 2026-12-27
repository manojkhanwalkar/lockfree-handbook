package handbook.ex23_stm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.History;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Many threads: atomicity, consistent views inside bodies, linearizability and obstruction-freedom.
 */
class ConcurrentTest {
  private static final Duration LIMIT = Duration.ofSeconds(40);

  private static TxObject<Cell> cell(long value) {
    return new TxObject<>(new Cell(value), Cell::copy);
  }

  /**
   * Transfers keep the total and every audit, checked inside its body on every attempt, sees the
   * exact total. A doomed body that saw two accounts from different moments would fail here.
   */
  @Test
  void auditsAlwaysSeeTheExactTotalUnderContention() {
    Guard.run(() -> {
      int movers = Config.threads();
      Atomically stm = new Atomically();
      Bank bank = new Bank(stm, 10, 1_000);
      AtomicLong audits = new AtomicLong();
      bankRun(bank, movers, 1_500, -1, audits);
      assertEquals(bank.total(), bank.committedTotal());
      assertEquals((long) movers * 1_500 + audits.get(), stm.commits());
      assertTrue(audits.get() >= 20L * 2);
    });
  }

  /** A mover that throws is reported with its own exception, fast, and the auditors stop. */
  @Test
  void failingMoverIsReportedWithItsOwnExceptionAndTheAuditorsStop() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      Bank bank = new Bank(stm, 10, 1_000);
      AssertionError error =
          Guard.thrown(AssertionError.class, () -> bankRun(bank, 2, 1_500, 10, new AtomicLong()));
      assertTrue(
          error.getMessage().contains("mover failed at 10"),
          "the real exception must be reported, got: " + error.getMessage());
    });
  }

  /**
   * Runs {@code movers} transferring threads and two auditing threads. Mover 0 throws at transfer
   * {@code failAt} when that is not negative. A mover counts as done even when it throws, so the
   * auditors always stop.
   */
  private static void bankRun(
      Bank bank, int movers, int transfersEach, int failAt, AtomicLong audits) {
    int auditors = 2;
    AtomicInteger moversDone = new AtomicInteger();
    Workers.run(
        movers + auditors,
        LIMIT,
        id -> {
          Random random = Config.random("stm.bank." + id);
          if (id < movers) {
            try {
              for (int i = 0; i < transfersEach; i++) {
                if (id == 0 && i == failAt) {
                  throw new IllegalStateException("mover failed at " + i);
                }
                int from = random.nextInt(10);
                int to = (from + 1 + random.nextInt(9)) % 10;
                bank.transfer(from, to, 1 + random.nextInt(50));
              }
            } finally {
              moversDone.incrementAndGet();
            }
          } else {
            // At least 20 audits, and keep auditing until every mover is done (or has failed).
            for (int i = 0; i < 20 || moversDone.get() < movers; i++) {
              assertEquals(bank.total(), bank.audit());
              audits.incrementAndGet();
            }
          }
        });
  }

  /** The same, with the more aggressive manager: it must stay correct, whatever its speed. */
  @Test
  void aggressiveManagerAlsoKeepsTotal() {
    Guard.run(() -> {
      Atomically stm = new Atomically(new Aggressive(), handbook.common.Hook.NONE, 1_000_000);
      Bank bank = new Bank(stm, 4, 100);
      Workers.run(
          4,
          LIMIT,
          id -> {
            Random random = Config.random("stm.aggr." + id);
            for (int i = 0; i < 300; i++) {
              int from = random.nextInt(4);
              bank.transfer(from, (from + 1 + random.nextInt(3)) % 4, 1 + random.nextInt(5));
              assertEquals(bank.total(), bank.audit());
            }
          });
      assertEquals(bank.total(), bank.committedTotal());
    });
  }

  /** Two cells that must always sum to 100, checked at every attempt of every body. */
  @Test
  void noBodyEverObservesTwoObjectsFromDifferentMoments() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> x = cell(60);
      TxObject<Cell> y = cell(40);
      AtomicInteger bodiesRun = new AtomicInteger();
      AtomicInteger violations = new AtomicInteger();
      Workers.run(
          4,
          LIMIT,
          id -> {
            Random random = Config.random("stm.pair." + id);
            for (int i = 0; i < 1_500; i++) {
              boolean writer = random.nextBoolean();
              long delta = random.nextInt(10);
              stm.run(() -> {
                bodiesRun.incrementAndGet();
                Cell first = x.open();
                Cell second = y.open();
                if (first.value + second.value != 100) {
                  violations.incrementAndGet();
                }
                if (writer) {
                  first.value -= delta;
                  second.value += delta;
                }
                return null;
              });
            }
          });
      assertEquals(0, violations.get(), "a body saw an inconsistent pair");
      assertTrue(bodiesRun.get() >= 4 * 1_500, "every call ran its body at least once");
      assertEquals(100, x.peek().value + y.peek().value);
      assertEquals(4L * 1_500, stm.commits());
    });
  }

  /** Bodies that fail halfway leave no trace, even under contention: the count shows it. */
  @Test
  void failingBodiesNeverLeakWritesUnderContention() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> counter = cell(0);
      AtomicInteger succeeded = new AtomicInteger();
      AtomicInteger failed = new AtomicInteger();
      Workers.run(
          4,
          LIMIT,
          id -> {
            for (int i = 0; i < 1_000; i++) {
              boolean fail = (i + id) % 3 == 0;
              try {
                stm.run(() -> {
                  counter.open().value++;
                  if (fail) {
                    throw new IllegalStateException("planned");
                  }
                  return null;
                });
                succeeded.incrementAndGet();
              } catch (IllegalStateException e) {
                failed.incrementAndGet();
              }
            }
          });
      assertEquals(4_000, succeeded.get() + failed.get());
      assertTrue(failed.get() > 0);
      assertEquals(succeeded.get(), counter.peek().value);
    });
  }

  private record Pair(long x, long y) {}

  private record Add(long delta) {}

  private record Swap() {}

  private record Read() {}

  /** Sequential specification of the two-cell object the histories run on. */
  private static final LinChecker.Model<Pair> PAIR_MODEL =
      new LinChecker.Model<>() {
        @Override
        public Pair init() {
          return new Pair(0, 0);
        }

        @Override
        public Optional<Pair> step(Pair state, Object op, Object result) {
          Pair next =
              switch (op) {
                case Add add -> new Pair(state.x() + add.delta(), state.y() + add.delta());
                case Swap swap -> new Pair(state.y(), state.x());
                default -> state;
              };
          return next.equals(result) ? Optional.of(next) : Optional.empty();
        }
      };

  /** Each operation is one transaction over two cells, so the whole must be linearizable. */
  @Test
  void transactionsOverTwoCellsAreLinearizable() {
    Guard.run(() ->
        LinChecker.stress(
            2_000,
            4,
            5,
            "stm.lin",
            () -> {
              Atomically stm = new Atomically();
              TxObject<Cell> x = cell(0);
              TxObject<Cell> y = cell(0);
              return op ->
                  stm.run(() -> {
                    Cell cx = x.open();
                    Cell cy = y.open();
                    switch (op) {
                      case Add add -> {
                        cx.value += add.delta();
                        cy.value += add.delta();
                      }
                      case Swap swap -> {
                        long t = cx.value;
                        cx.value = cy.value;
                        cy.value = t;
                      }
                      default -> {}
                    }
                    return new Pair(cx.value, cy.value);
                  });
            },
            r ->
                switch (r.nextInt(3)) {
                  case 0 -> new Add(1 + r.nextInt(5));
                  case 1 -> new Swap();
                  default -> new Read();
                },
            PAIR_MODEL));
  }

  /** The checker has teeth: two separate transactions per operation are not linearizable. */
  @Test
  void splittingAnOperationIntoTwoTransactionsIsCaughtByTheChecker() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> x = cell(0);
      TxObject<Cell> y = cell(0);
      History history = new History(2);
      // Scripted, not random: thread 1 reads x, then the other adds to both, then thread 1 reads y.
      long[] mixed = new long[2];
      history.record(
          0,
          new Read(),
          () -> {
            mixed[0] = stm.run(() -> x.open().value);
            stm.run(() -> {
              x.open().value += 1;
              y.open().value += 1;
              return null;
            });
            mixed[1] = stm.run(() -> y.open().value);
            return new Pair(mixed[0], mixed[1]);
          });
      assertEquals(new Pair(0, 1), new Pair(mixed[0], mixed[1]));
      assertTrue(
          !LinChecker.isLinearizable(history.calls(), PAIR_MODEL),
          "a Read returning (0,1) cannot be explained by any order of the operations");
    });
  }

  /**
   * Obstruction-freedom: a thread frozen right after it opened account 0 holds that account, but
   * the others abort it and finish. Every transfer here involves account 0, so none can avoid the
   * frozen owner.
   */
  @Test
  void frozenOwnerDoesNotStopOthers() {
    Guard.run(() -> {
      StallTest.Gate gate = new StallTest.Gate("stm.afterOpen", 1);
      Atomically stm = new Atomically(new Polite(), gate, Atomically.DEFAULT_MAX_ATTEMPTS);
      Bank bank = new Bank(stm, 5, 100);
      AtomicInteger victimAttempts = new AtomicInteger();
      try {
        boolean finished =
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
                  Random random = Config.random("stm.stall." + id);
                  for (int i = 0; i < 100; i++) {
                    bank.transfer(0, 1 + random.nextInt(4), 1 + random.nextInt(5));
                  }
                },
                Duration.ofSeconds(20),
                Duration.ofSeconds(20));
        assertTrue(finished, "the other threads did not finish while one owner was frozen");
      } finally {
        gate.release();
      }
      assertTrue(victimAttempts.get() >= 2, "the frozen owner must have been aborted");
      assertEquals(bank.total(), bank.committedTotal());
      assertEquals(1, gate.maxFrozen());
    });
  }

  @Test
  void historyOfSequentialCallsIsLinearizable() {
    Guard.run(() -> {
      Atomically stm = new Atomically();
      TxObject<Cell> x = cell(0);
      History history = new History(1);
      history.record(0, new Read(), () -> new Pair(stm.run(() -> x.open().value), 0));
      List<History.Call> calls = history.calls();
      assertTrue(LinChecker.isLinearizable(calls, PAIR_MODEL));
    });
  }
}
