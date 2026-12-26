package handbook.ex16_hashset;

import handbook.common.Config;
import handbook.common.StallTest;
import handbook.common.Workers;
import handbook.common.structures.SplitOrderedSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.IntConsumer;

/**
 * Three scenarios. 1: the list printed with its sentinels at table sizes 2, 4 and 8; items keep
 * their order, only sentinels appear. 2: a thread frozen right before the resize CAS holds nobody
 * up. 3: a concurrent run with many resizes; every key's adds minus removes must equal whether it
 * is present at the end.
 */
public final class Demo {
  private Demo() {}

  /**
   * Runs the demo; exits with status 1 if a check failed.
   *
   * @param args ignored
   * @throws InterruptedException if interrupted while waiting for a thread
   */
  public static void main(String[] args) throws InterruptedException {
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
   * @return true if every check passed
   * @throws InterruptedException if interrupted while waiting for a thread
   */
  static boolean run() throws InterruptedException {
    return guarded(Demo::runScenarios);
  }

  /** Runs {@code body}; a failed check is printed and reported as false instead of thrown. */
  static boolean guarded(Steps body) throws InterruptedException {
    try {
      body.run();
      return true;
    } catch (AssertionError e) {
      System.out.println("FAILED: " + e.getMessage());
      return false;
    }
  }

  /** Scenario steps; they may wait, so they may be interrupted. */
  @FunctionalInterface
  interface Steps {
    void run() throws InterruptedException;
  }

  /** Throws if {@code ok} is false, so {@link #guarded} can report it. */
  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static void runScenarios() throws InterruptedException {
    System.out.println("handbook.threads=" + Config.threads() + ", seed " + Config.seed());
    splitting();
    frozenResizer();
    concurrentRun();
    System.out.println("OK");
  }

  /** Scenario 1: print the list at sizes 2, 4 and 8; the items' order never changes. */
  private static void splitting() {
    System.out.println("== Scenario 1: doubling the table moves no item ==");
    var set = new SplitOrderedSet<Integer>(x -> x);
    for (int i = 0; i < 8; i++) {
      set.add(i);
    }
    final List<String> at2 = show(set);
    // The 9th and 17th items double the table; later adds land in the new buckets and link their
    // sentinels in place.
    for (int i = 8; i < 12; i++) {
      set.add(i);
    }
    List<String> at4 = show(set);
    for (int i = 12; i < 24; i++) {
      set.add(i);
    }
    List<String> at8 = show(set);
    check(set.tableSize() == 8, "table size should be 8, was " + set.tableSize());
    check(isSubsequence(withoutSentinels(at2), withoutSentinels(at4)), "items moved at size 4");
    check(isSubsequence(withoutSentinels(at4), withoutSentinels(at8)), "items moved at size 8");
    System.out.println(
        "each line's items appear in the next line in the same order: nothing moved");
  }

  /** Prints the list and returns it. */
  private static List<String> show(SplitOrderedSet<Integer> set) {
    List<String> nodes = set.describe();
    System.out.println("size " + set.tableSize() + ": " + String.join(" ", nodes));
    return nodes;
  }

  private static List<String> withoutSentinels(List<String> nodes) {
    var out = new ArrayList<>(nodes);
    out.removeIf(s -> s.startsWith("S"));
    return out;
  }

  /** True if {@code small} is {@code big} with some entries left out, in the same order. */
  private static boolean isSubsequence(List<String> small, List<String> big) {
    int at = 0;
    for (String s : small) {
      int offset = big.subList(at, big.size()).indexOf(s);
      if (offset < 0) {
        return false;
      }
      at += offset + 1;
    }
    return true;
  }

  /** Scenario 2: the adder that decided to resize freezes; others finish and double the table. */
  private static void frozenResizer() throws InterruptedException {
    System.out.println("== Scenario 2: a thread freezes before the resize CAS ==");
    var gate = new StallTest.Gate("resize.beforeCas", 1);
    var set = new SplitOrderedSet<Integer>(x -> x, gate);
    for (int i = 0; i < 8; i++) {
      set.add(i);
    }
    Thread victim = new Thread(() -> set.add(8), "victim");
    victim.setDaemon(true);
    victim.start();
    try {
      check(gate.awaitFrozen(Duration.ofSeconds(5)), "victim did not reach the hook");
      System.out.println("victim froze before doubling: table size " + set.tableSize());
      Workers.run(
          2,
          Duration.ofSeconds(8),
          id -> {
            for (int i = 0; i < 100; i++) {
              set.add(100 + id * 100 + i);
            }
          });
      System.out.println(
          "two other threads added 200 items: table size "
              + set.tableSize()
              + ", items present "
              + set.toList().size()
              + " of 209");
      check(set.toList().size() == 209, "items lost: " + set.toList().size());
      check(set.tableSize() > 2, "the others should have doubled the table");
    } finally {
      gate.release();
    }
    victim.join(5_000);
    check(!victim.isAlive(), "victim did not finish");
    check(set.contains(8), "the victim's item is missing");
  }

  /** Scenario 3: random adds, removes and contains; per key, adds minus removes is 0 or 1. */
  private static void concurrentRun() {
    int threads = Config.threads();
    int keys = 4_096;
    int opsPerThread = 50_000;
    System.out.println("== Scenario 3: " + threads + " threads, " + keys + " keys ==");
    var set = new SplitOrderedSet<Integer>(x -> x);
    var balance = new AtomicIntegerArray(keys);
    Workers.run(
        threads,
        Duration.ofSeconds(8),
        id -> {
          var random = Config.random("demo" + id);
          for (int i = 0; i < opsPerThread; i++) {
            int key = random.nextInt(keys);
            switch (random.nextInt(3)) {
              case 0 -> {
                if (set.add(key)) {
                  balance.incrementAndGet(key);
                }
              }
              case 1 -> {
                if (set.remove(key)) {
                  balance.decrementAndGet(key);
                }
              }
              default -> set.contains(key);
            }
          }
        });
    List<Integer> present = set.toList();
    var seen = new HashSet<>(present);
    check(seen.size() == present.size(), "a key is linked twice");
    for (int key = 0; key < keys; key++) {
      check(
          balance.get(key) == (seen.contains(key) ? 1 : 0),
          "key " + key + " balance " + balance.get(key) + " but present=" + seen.contains(key));
    }
    System.out.println(
        threads * opsPerThread
            + " operations: every key's adds minus removes matches contains; "
            + present.size()
            + " keys present, table size "
            + set.tableSize());
  }
}
