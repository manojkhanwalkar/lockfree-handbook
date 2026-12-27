package handbook.ex24_mcas;

import handbook.common.Config;
import handbook.common.Workers;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

/**
 * Runs multi-word CAS: units moved between random pairs of six cells with an all-cells audit, a
 * frozen thread whose operation another thread completes, and the two broken variants on the
 * schedules that expose them.
 */
public final class Demo {
  /** A unit count with identity, so every write is a fresh reference and nothing can ABA. */
  private record Units(long n) {}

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

  private static void runScenarios() {
    System.out.println("== Scenario 1: a frozen thread, and a rival that completes its call ==");
    var h = Schedule.helping(line -> System.out.println("  " + line));
    check(h.rivalSaw().toString().equals("a1"), "the rival should read a1, got " + h.rivalSaw());
    check(h.rivalSecond() && h.victimResult(), "both calls should succeed");
    check(h.second().toString().equals("b2"), "B should end as b2, got " + h.second());
    check(h.installs() == 3, "two descriptors by the rival and the victim's first: expected 3");

    System.out.println(
        "== Scenario 2: the slow helper, without and with the conditional install ==");
    var bad =
        Schedule.slowHelper(UnconditionalMultiCas::new, l -> System.out.println("  [broken] " + l));
    check(
        !bad.second().equals(bad.secondExpected()),
        "the broken variant should lose the rival's write");
    var good = Schedule.slowHelper(MultiCas::new, l -> System.out.println("  [correct] " + l));
    check(good.second().equals(good.secondExpected()), "the correct variant should keep b0");

    System.out.println("== Scenario 3: opposite orders, without and with sorting by id ==");
    var unsorted =
        Schedule.crossed(UnsortedMultiCas::new, l -> System.out.println("  [broken] " + l));
    check(
        unsorted.secondFailure() instanceof StackOverflowError, "unsorted should recurse forever");
    var sorted = Schedule.crossed(MultiCas::new, l -> System.out.println("  [correct] " + l));
    check(Boolean.FALSE.equals(sorted.secondResult()), "sorted: the second call fails cleanly");
    check(Boolean.TRUE.equals(sorted.firstResult()), "sorted: the first call succeeds");

    moveUnits();
    System.out.println("OK");
  }

  /** Scenario 4: threads move units between random pairs of six cells while auditors sum all. */
  private static void moveUnits() {
    int threads = Config.threads();
    int cellCount = 6;
    long total = 6_000;
    int perThread = 20_000;
    System.out.println(
        "== Scenario 4: " + threads + " threads, " + cellCount + " cells, seed " + Config.seed());
    var mcas = new MultiCas();
    @SuppressWarnings("unchecked")
    Cell<Units>[] cells = new Cell[cellCount];
    for (int i = 0; i < cellCount; i++) {
      cells[i] = new Cell<>(new Units(total / cellCount));
    }
    var audits = new AtomicLong();
    var moves = new AtomicLong();
    Duration took =
        Workers.run(
            threads,
            Duration.ofSeconds(8),
            id -> {
              Random random = Config.random("demo" + id);
              for (int i = 0; i < perThread; i++) {
                if (id % 4 == 3 && i % 10 == 0) {
                  // Audit: change nothing, but only succeed if all six cells held these values at
                  // one instant. A successful audit is an atomic snapshot of every cell.
                  Update<?>[] snap = new Update<?>[cellCount];
                  long sum = 0;
                  for (int c = 0; c < cellCount; c++) {
                    Units v = mcas.read(cells[c]);
                    sum += v.n();
                    snap[c] = new Update<>(cells[c], v, v);
                  }
                  if (mcas.compareAndSet(List.of(snap))) {
                    audits.incrementAndGet();
                    check(sum == total, "an atomic snapshot summed to " + sum);
                  }
                  continue;
                }
                int from = random.nextInt(cellCount);
                int to = (from + 1 + random.nextInt(cellCount - 1)) % cellCount;
                Units a = mcas.read(cells[from]);
                Units b = mcas.read(cells[to]);
                if (a.n() > 0
                    && mcas.compareAndSet(
                        List.of(
                            new Update<>(cells[from], a, new Units(a.n() - 1)),
                            new Update<>(cells[to], b, new Units(b.n() + 1))))) {
                  moves.incrementAndGet();
                }
              }
            });
    long sum = 0;
    for (Cell<Units> c : cells) {
      check(c.holdsPlainValue(), "a descriptor was left in " + c);
      sum += mcas.read(c).n();
    }
    check(sum == total, "the total changed: " + sum);
    System.out.println(
        "  "
            + moves.get()
            + " moves and "
            + audits.get()
            + " all-cell audits in "
            + took.toMillis()
            + " ms; total still "
            + sum
            + ", no descriptor left in any cell");
  }
}
