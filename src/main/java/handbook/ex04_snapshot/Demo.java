package handbook.ex04_snapshot;

import handbook.common.Config;
import handbook.common.StallTest;
import handbook.common.Workers;
import handbook.common.structures.AtomicSnapshot;
import handbook.common.structures.AtomicSnapshot.Scan;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/**
 * Shows why the atomic snapshot needs helping: writers that keep changing slots starve the simple
 * scan but not the helping scan, and a writer frozen before its write blocks nobody.
 *
 * <p>Run: {@code java -cp target/classes handbook.ex04_snapshot.Demo}. Exits non-zero if a check
 * fails.
 */
public final class Demo {
  /** Number of slots in the adversary scenario. */
  private static final int SLOTS = 3;

  /** Rounds in which the adversary disturbs the simple scan. */
  private static final int ROUNDS = 1_000;

  /** Writer threads in the concurrent scenario, and updates each performs. */
  private static final int WRITERS = 4;

  private static final int UPDATES = 20_000;

  /** Writes {@code value} to slot {@code me} of whichever structure is under test. */
  private interface Update {
    void apply(int me, int value);
  }

  private Demo() {}

  /**
   * Runs the demo.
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
    adversary();
    concurrentWriters();
    frozenWriter();
    System.out.println("OK");
  }

  /** Throws if {@code ok} is false, so {@link #guarded} can report it. */
  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  /**
   * Scenario 1, deterministic: an adversary writes one slot after every collect of a scan, always
   * the next slot in turn, so every pair of collects differs. The simple scan makes no progress for
   * as long as that lasts (here {@value #ROUNDS} rounds), then finishes the moment the adversary
   * stops. The helping scan stops after the same slot has moved twice, which is at most {@code n +
   * 2} collects however long the adversary would carry on.
   */
  private static void adversary() {
    System.out.println("== A writer disturbs every collect (" + SLOTS + " slots) ==");
    // The simple scan: the adversary writes through the hook, on the scanning thread.
    SimpleSnapshot<Integer>[] simple = newSimple();
    AtomicInteger rounds = new AtomicInteger();
    simple[0] =
        new SimpleSnapshot<>(
            SLOTS,
            0,
            point -> {
              int r = rounds.incrementAndGet();
              if (r <= ROUNDS) {
                simple[0].update(r % SLOTS, r);
              }
            });
    Scan<Integer> s = simple[0].scanCounted();
    System.out.println(
        "  SimpleSnapshot: "
            + s.collects()
            + " collects, returned "
            + s.values()
            + " (writer quit)");
    check(s.collects() > ROUNDS, "simple scan should have retried while the adversary wrote");

    // The helping scan: same adversary. update() calls scan() itself, which would call the hook
    // again, so the adversary ignores calls made from inside its own update.
    AtomicSnapshot<Integer>[] atomic = newAtomic();
    AtomicInteger atomicRounds = new AtomicInteger();
    AtomicBoolean inside = new AtomicBoolean();
    atomic[0] =
        new AtomicSnapshot<>(
            SLOTS,
            0,
            point -> {
              if (point.equals("snap.afterCollect") && inside.compareAndSet(false, true)) {
                try {
                  int r = atomicRounds.incrementAndGet();
                  if (r <= ROUNDS) {
                    atomic[0].update(r % SLOTS, r);
                  }
                } finally {
                  inside.set(false);
                }
              }
            });
    Scan<Integer> a = atomic[0].scanCounted();
    System.out.println(
        "  AtomicSnapshot: "
            + a.collects()
            + " collects, returned "
            + a.values()
            + " (the writer had "
            + ROUNDS
            + " rounds in it)");
    check(a.collects() <= SLOTS + 2, "helping scan exceeded n + 2 collects: " + a.collects());
  }

  /**
   * Scenario 2: {@value #WRITERS} threads each update their own slot {@value #UPDATES} times with a
   * rising counter while one thread scans in a loop. Every snapshot must be at least as new as the
   * one before in every slot (a rising counter cannot go backwards in an instant-in-time view). The
   * most collects any scan needed is printed for each structure.
   */
  private static void concurrentWriters() {
    System.out.println("== " + WRITERS + " writers update constantly, one thread scans ==");
    AtomicSnapshot<Integer> atomic = new AtomicSnapshot<>(WRITERS, 0);
    int atomicMax = scanWhileWriting(atomic::update, atomic::scanCounted);
    System.out.println(
        "  AtomicSnapshot: most collects one scan needed = "
            + atomicMax
            + " (bound n + 2 = "
            + (WRITERS + 2)
            + ")");
    check(atomicMax <= WRITERS + 2, "helping scan exceeded the bound: " + atomicMax);
    SimpleSnapshot<Integer> simple = new SimpleSnapshot<>(WRITERS, 0);
    int simpleMax = scanWhileWriting(simple::update, simple::scanCounted);
    System.out.println(
        "  SimpleSnapshot: most collects one scan needed = " + simpleMax + " (no bound)");
  }

  /**
   * Runs writers and one scanner; returns the most collects a scan needed. Every wait has a
   * timeout, and the scanner is told to stop in a finally block, so a failed check cannot leave it
   * spinning.
   */
  private static int scanWhileWriting(Update update, Supplier<Scan<Integer>> scan) {
    AtomicInteger writersLeft = new AtomicInteger(WRITERS);
    int[] max = {0};
    Workers.run(
        WRITERS + 1,
        Duration.ofSeconds(8),
        id -> {
          if (id < WRITERS) {
            try {
              for (int v = 1; v <= UPDATES; v++) {
                update.apply(id, v);
              }
            } finally {
              writersLeft.decrementAndGet();
            }
            return;
          }
          // The scanner: keep scanning until every writer is done, then once more.
          List<Integer> last = List.of(0, 0, 0, 0);
          boolean more = true;
          while (more) {
            more = writersLeft.get() > 0;
            Scan<Integer> s = scan.get();
            max[0] = Math.max(max[0], s.collects());
            for (int i = 0; i < WRITERS; i++) {
              check(s.values().get(i) >= last.get(i), "slot " + i + " went backwards");
            }
            last = s.values();
          }
          check(last.equals(List.of(UPDATES, UPDATES, UPDATES, UPDATES)), "final view: " + last);
        });
    return max[0];
  }

  /**
   * Scenario 3: freeze one writer after its embedded scan and before its write, then let three
   * other threads do 1,000 updates and scans each. A frozen writer holds no lock and blocks nobody,
   * so they finish.
   */
  private static void frozenWriter() {
    System.out.println("== Freeze one writer just before its write ==");
    var gate = new StallTest.Gate("snap.beforeWrite", 1);
    AtomicSnapshot<Integer> snapshot = new AtomicSnapshot<>(4, 0, gate);
    boolean finished =
        StallTest.othersFinish(
            gate,
            1,
            id -> snapshot.update(0, 1),
            3,
            id -> {
              for (int i = 1; i <= 1_000; i++) {
                snapshot.update(id, i);
                snapshot.scan();
              }
            },
            Duration.ofSeconds(10),
            Duration.ofSeconds(10));
    System.out.println(
        "  other threads finished while it was frozen: " + (finished ? "YES" : "NO"));
    check(finished, "other threads must finish while one writer is frozen");
    check(snapshot.scan().equals(List.of(1, 1_000, 1_000, 1_000)), "state after the release");
  }

  /** Generic array creation helper for the self-referencing hooks above. */
  @SuppressWarnings("unchecked")
  private static SimpleSnapshot<Integer>[] newSimple() {
    return (SimpleSnapshot<Integer>[]) new SimpleSnapshot<?>[1];
  }

  @SuppressWarnings("unchecked")
  private static AtomicSnapshot<Integer>[] newAtomic() {
    return (AtomicSnapshot<Integer>[]) new AtomicSnapshot<?>[1];
  }
}
