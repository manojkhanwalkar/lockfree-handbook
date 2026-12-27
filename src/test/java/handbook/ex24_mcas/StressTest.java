package handbook.ex24_mcas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.History;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Atomicity under contention, linearizability, and progress with frozen threads. */
class StressTest {
  private static final Duration LIMIT = Duration.ofSeconds(90);
  private static final int CELLS = 6;
  private static final long TOTAL = 6_000;

  /** A count; every write makes a new object, so a cell never returns to an old reference. */
  private record Units(long n) {}

  private static List<Cell<Units>> newCells() {
    List<Cell<Units>> cells = new ArrayList<>();
    for (int i = 0; i < CELLS; i++) {
      cells.add(new Cell<>(new Units(TOTAL / CELLS)));
    }
    return cells;
  }

  /** Moves one unit from one cell to another; the entries are listed in a random order. */
  private static boolean move(MultiCas m, List<Cell<Units>> cells, int from, int to, Random r) {
    Units a = m.read(cells.get(from));
    Units b = m.read(cells.get(to));
    if (a.n() == 0) {
      return false;
    }
    List<Update<?>> list = new ArrayList<>();
    list.add(new Update<>(cells.get(from), a, new Units(a.n() - 1)));
    list.add(new Update<>(cells.get(to), b, new Units(b.n() + 1)));
    Collections.shuffle(list, r);
    return m.compareAndSet(list);
  }

  /** Tries to read all cells at one instant by "changing" each to the value it holds. */
  private static long audit(MultiCas m, List<Cell<Units>> cells) {
    List<Update<?>> snap = new ArrayList<>();
    long sum = 0;
    for (Cell<Units> c : cells) {
      Units v = m.read(c);
      sum += v.n();
      snap.add(new Update<>(c, v, v));
    }
    return m.compareAndSet(snap) ? sum : -1;
  }

  private static void assertClean(MultiCas m, List<Cell<Units>> cells) {
    long sum = 0;
    for (Cell<Units> c : cells) {
      assertTrue(c.holdsPlainValue(), "a descriptor was left in " + c);
      sum += m.read(c).n();
    }
    assertEquals(TOTAL, sum, "units were created or destroyed");
  }

  @Test
  void totalIsConservedAndEverySuccessfulAuditSeesIt() {
    int threads = Config.threads();
    var m = new MultiCas();
    var cells = newCells();
    var audits = new AtomicLong();
    var moves = new AtomicLong();
    assertTimeoutPreemptively(
        LIMIT,
        () ->
            Workers.run(
                threads,
                Duration.ofSeconds(60),
                id -> {
                  Random r = Config.random("mcas" + id);
                  for (int i = 0; i < 20_000; i++) {
                    if (id % 4 == 3 && i % 10 == 0) {
                      long sum = audit(m, cells);
                      if (sum >= 0) {
                        audits.incrementAndGet();
                        assertEquals(TOTAL, sum, "a torn read: an audit saw a partial move");
                      }
                      continue;
                    }
                    int from = r.nextInt(CELLS);
                    int to = (from + 1 + r.nextInt(CELLS - 1)) % CELLS;
                    if (move(m, cells, from, to, r)) {
                      moves.incrementAndGet();
                    }
                  }
                }));
    assertTrue(moves.get() > 0, "no move ever succeeded");
    assertTrue(audits.get() > 0, "no audit ever succeeded (seed " + Config.seed() + ")");
    assertClean(m, cells);
  }

  // ---- linearizability with a two-cell model ----

  private record Val(int n) {}

  private record ReadOp(int cell) {}

  /** Change (A, B) from (ea, eb) to (na, nb), listing the entries in B-then-A order if flipped. */
  private record CasOp(int ea, int eb, int na, int nb, boolean flipped) {}

  private record Pair(int a, int b) {}

  private static final LinChecker.Model<Pair> MODEL =
      new LinChecker.Model<>() {
        @Override
        public Pair init() {
          return new Pair(0, 0);
        }

        @Override
        public Optional<Pair> step(Pair s, Object op, Object result) {
          if (op instanceof ReadOp r) {
            return (r.cell() == 0 ? s.a() : s.b()) == (int) result
                ? Optional.of(s)
                : Optional.empty();
          }
          CasOp c = (CasOp) op;
          boolean matches = s.a() == c.ea() && s.b() == c.eb();
          if (matches != (boolean) result) {
            return Optional.empty();
          }
          return Optional.of(matches ? new Pair(c.na(), c.nb()) : s);
        }
      };

  @Test
  void twoCellHistoriesAreLinearizable() {
    assertTimeoutPreemptively(
        Duration.ofMinutes(2),
        () ->
            LinChecker.stress(
                2_000,
                3,
                4,
                "mcas-lin",
                () -> {
                  var m = new MultiCas();
                  var a = new Cell<>(new Val(0));
                  var b = new Cell<>(new Val(0));
                  return op -> {
                    if (op instanceof ReadOp r) {
                      return m.read(r.cell() == 0 ? a : b).n();
                    }
                    CasOp c = (CasOp) op;
                    Val va = m.read(a);
                    Val vb = m.read(b);
                    if (va.n() != c.ea() || vb.n() != c.eb()) {
                      return false;
                    }
                    // A write of the value already held keeps the same object: identity changes
                    // only with value.
                    var ua = new Update<>(a, va, c.na() == va.n() ? va : new Val(c.na()));
                    var ub = new Update<>(b, vb, c.nb() == vb.n() ? vb : new Val(c.nb()));
                    return m.compareAndSet(c.flipped() ? List.of(ub, ua) : List.of(ua, ub));
                  };
                },
                r ->
                    r.nextInt(3) == 0
                        ? new ReadOp(r.nextInt(2))
                        : new CasOp(
                            r.nextInt(2),
                            r.nextInt(2),
                            r.nextInt(2),
                            r.nextInt(2),
                            r.nextBoolean()),
                MODEL));
  }

  @Test
  void theModelRejectsAnImpossibleHistory() {
    // Thread 0 reads 5 from a cell that nothing ever wrote: no legal order exists.
    var history = new History(1);
    history.record(0, new ReadOp(0), () -> 5);
    assertFalse(LinChecker.isLinearizable(history.calls(), MODEL));
    var ok = new History(1);
    ok.record(0, new CasOp(0, 0, 1, 1, false), () -> true);
    ok.record(0, new ReadOp(1), () -> 1);
    assertTrue(LinChecker.isLinearizable(ok.calls(), MODEL));
  }
}
