package handbook.ex17_skiplist;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.StallTest;
import handbook.common.Workers;
import handbook.common.structures.LockFreeSkipList;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/**
 * Four scenarios. 1: the level structure of a small list and how few nodes a search reads compared
 * with a plain list. 2: an adder freezes between its bottom link and its upper links while a
 * remover deletes the item; the build stops. 3: a concurrent run where every key's adds minus
 * removes must equal whether it is present, and no level keeps a marked node. 4: threads drain the
 * set with the bottom-level walk that example 18's {@code deleteMin} uses.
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
    structure();
    stoppedBuild();
    concurrentRun();
    drain();
    System.out.println("OK");
  }

  /** Geometric heights from a seeded stream, so a replay builds the same shape. */
  private static IntSupplier seededHeights(Random random) {
    return () ->
        Math.min(
            LockFreeSkipList.MAX_LEVELS - 1,
            Integer.numberOfTrailingZeros(random.nextInt() | (1 << 15)));
  }

  /** Scenario 1: print the levels of a small list; compare search cost with a plain list. */
  private static void structure() {
    System.out.println("== Scenario 1: levels and search cost ==");
    var small = new LockFreeSkipList<Integer>(Hook.NONE, seededHeights(Config.random("small")));
    for (int k = 1; k <= 24; k++) {
      small.add(k);
    }
    for (int level = 3; level >= 0; level--) {
      System.out.println("level " + level + ": " + small.levelKeys(level));
    }
    check(small.levelKeys(0).size() == 24, "the bottom level must hold all 24 keys");

    int n = 1_024;
    var big = new LockFreeSkipList<Integer>(Hook.NONE, seededHeights(Config.random("big")));
    for (int k = 0; k < n; k++) {
      big.add(k);
    }
    long total = 0;
    for (int k = 0; k < n; k++) {
      total += big.searchSteps(k);
    }
    double average = (double) total / n;
    System.out.printf(
        "%d keys: a search steps over %.1f nodes on average; the plain list of example 15 steps"
            + " over about n/2 = %d%n",
        n, average, n / 2);
    check(average < n / 8.0, "searches should be far shorter than a list walk");
  }

  /** Scenario 2: freeze an adder after its bottom link; remove the item; the build stops. */
  private static void stoppedBuild() throws InterruptedException {
    System.out.println("== Scenario 2: an adder is frozen between its levels ==");
    var gate = new StallTest.Gate("skip.afterBottomLink", 1);
    var armed = new AtomicBoolean();
    Hook hook =
        point -> {
          if (armed.get()) {
            gate.at(point);
          }
        };
    var set = new LockFreeSkipList<Integer>(hook, () -> 2);
    set.add(1);
    set.add(9);
    armed.set(true);
    AtomicBoolean added = new AtomicBoolean();
    Thread adder = new Thread(() -> added.set(set.add(5)), "adder");
    adder.setDaemon(true);
    adder.start();
    try {
      check(gate.awaitFrozen(Duration.ofSeconds(5)), "adder did not reach the hook");
      System.out.println(
          "adder linked 5 at the bottom and froze: contains(5)="
              + set.contains(5)
              + ", level 1="
              + set.levelKeys(1)
              + ", level 0="
              + set.levelKeys(0));
      check(set.contains(5), "5 must already be in the set");
      check(!set.levelKeys(1).contains(5), "5 must not be linked above yet");
      check(set.remove(5), "remove(5) must succeed");
    } finally {
      gate.release();
    }
    join(adder);
    System.out.println(
        "after remove(5) and release: add returned "
            + added.get()
            + ", level 1="
            + set.levelKeys(1)
            + ", level 0="
            + set.levelKeys(0));
    check(added.get(), "the add took effect first, so it returns true");
    check(!set.contains(5), "5 must be gone");
    for (int level = 0; level < LockFreeSkipList.MAX_LEVELS; level++) {
      check(set.markedLinked(level) == 0, "level " + level + " keeps a marked node");
      check(!set.levelKeys(level).contains(5), "level " + level + " still lists 5");
    }
  }

  /** Scenario 3: random adds, removes and contains; per key, adds minus removes is 0 or 1. */
  private static void concurrentRun() {
    int threads = Config.threads();
    int keys = 64;
    int opsPerThread = 50_000;
    System.out.println("== Scenario 3: " + threads + " threads, " + keys + " keys ==");
    var set = new LockFreeSkipList<Integer>();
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
    for (int key = 0; key < keys; key++) {
      check(
          balance.get(key) == (present.contains(key) ? 1 : 0),
          "key " + key + " balance " + balance.get(key) + " but present=" + present.contains(key));
    }
    int marked = 0;
    for (int level = 0; level < LockFreeSkipList.MAX_LEVELS; level++) {
      marked += set.markedLinked(level);
    }
    System.out.println(
        threads * opsPerThread
            + " operations: every key's adds minus removes matches contains; "
            + present.size()
            + " keys present; marked nodes still linked at rest: "
            + marked);
    check(marked == 0, "a marked node is still linked at rest");
  }

  /** Scenario 4: threads drain the set smallest first with {@code bottomLevel()} and remove. */
  private static void drain() {
    int threads = Config.threads();
    int n = 2_000;
    System.out.println("== Scenario 4: " + threads + " threads drain " + n + " keys ==");
    var set = new LockFreeSkipList<Integer>();
    for (int k = 0; k < n; k++) {
      set.add(k);
    }
    AtomicInteger removedByUs = new AtomicInteger();
    AtomicIntegerArray wins = new AtomicIntegerArray(n);
    Workers.run(
        threads,
        Duration.ofSeconds(8),
        id -> {
          boolean won = true;
          while (won) {
            won = false;
            // deleteMin: the first key of the bottom level this thread manages to remove.
            for (Iterator<Integer> it = set.bottomLevel(); it.hasNext() && !won; ) {
              int key = it.next();
              if (set.remove(key)) {
                wins.incrementAndGet(key);
                removedByUs.incrementAndGet();
                won = true;
              }
            }
          }
        });
    for (int k = 0; k < n; k++) {
      check(wins.get(k) == 1, "key " + k + " was removed " + wins.get(k) + " times");
    }
    System.out.println(
        removedByUs.get()
            + " keys removed, each exactly once; the set is empty: "
            + set.toList().isEmpty());
    check(set.toList().isEmpty(), "the set must be empty");
  }

  private static void join(Thread t) throws InterruptedException {
    t.join(5_000);
    check(!t.isAlive(), t.getName() + " did not finish");
  }
}
