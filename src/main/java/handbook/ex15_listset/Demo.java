package handbook.ex15_listset;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.IntConsumer;

/**
 * Three scenarios. 1: a remover is frozen right after marking a node; {@code contains} already says
 * false and another thread's call unlinks the node. 2: the pitfall; the same interleaving loses an
 * insert in a set with a separate deleted flag and keeps it in the real set. 3: a concurrent run
 * where every key's adds minus removes must equal whether it is present at the end.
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
    frozenRemover();
    lostInsert();
    concurrentRun();
    System.out.println("OK");
  }

  /** Scenario 1: remove(2) freezes after its mark; contains is false; another call unlinks it. */
  private static void frozenRemover() throws InterruptedException {
    System.out.println("== Scenario 1: a remover freezes after marking ==");
    var gate = new StallTest.Gate("remove.afterMark", 1);
    var set = new LockFreeListSet<Integer>(gate);
    for (int k : new int[] {1, 2, 3}) {
      set.add(k);
    }
    Thread victim = new Thread(() -> set.remove(2), "victim");
    victim.setDaemon(true);
    victim.start();
    try {
      check(gate.awaitFrozen(Duration.ofSeconds(5)), "victim did not reach the hook");
      System.out.println(
          "victim marked 2 and froze: contains(2)="
              + set.contains(2)
              + ", live="
              + set.toList()
              + ", nodes still linked="
              + set.physicalLength());
      check(!set.contains(2), "contains must already be false");
      check(
          set.physicalLength() == set.toList().size() + 1,
          "the marked node should still be linked");

      // Another thread passes the marked node while looking for key 4 and unlinks it for the
      // victim.
      Thread other = new Thread(() -> set.add(4), "other");
      other.setDaemon(true);
      other.start();
      join(other);
      System.out.println(
          "another thread added 4: live="
              + set.toList()
              + ", nodes still linked="
              + set.physicalLength());
      check(
          set.physicalLength() == set.toList().size(),
          "the other thread should have unlinked the marked node");
      check(set.toList().equals(List.of(1, 3, 4)), "wrong contents " + set.toList());
    } finally {
      gate.release();
    }
    join(victim);
  }

  /** Scenario 2: an adder is frozen before its CAS while the node it hangs on is removed. */
  private static void lostInsert() throws InterruptedException {
    System.out.println("== Scenario 2: separate flag versus mark in the pointer ==");
    boolean broken = insertSurvives(false);
    boolean real = insertSurvives(true);
    System.out.println(
        "after add(7) raced with remove(5): separate flag keeps 7 = "
            + broken
            + ", marked pointer keeps 7 = "
            + real);
    check(!broken, "the separate-flag set should lose the insert");
    check(real, "the real set must keep the insert");
  }

  /** Runs add(7) frozen before its CAS against remove(5); returns whether 7 is then found. */
  private static boolean insertSurvives(boolean real) throws InterruptedException {
    var gate = new StallTest.Gate("add.beforeCas", 1);
    // The gate freezes the first thread to arrive, so keep it off while the set is being filled.
    var armed = new AtomicBoolean();
    Hook hook =
        point -> {
          if (armed.get()) {
            gate.at(point);
          }
        };
    var realSet = new LockFreeListSet<Integer>(hook);
    var brokenSet = new BrokenFlagListSet<Integer>(hook);
    if (real) {
      realSet.add(5);
    } else {
      brokenSet.add(5);
    }
    armed.set(true);
    Thread adder = new Thread(() -> addSeven(real, realSet, brokenSet), "adder");
    adder.setDaemon(true);
    adder.start();
    try {
      check(gate.awaitFrozen(Duration.ofSeconds(5)), "adder did not reach the hook");
      // The adder has chosen 5 as its predecessor. Remove 5 completely, then let it go.
      check(real ? realSet.remove(5) : brokenSet.remove(5), "remove(5)");
    } finally {
      gate.release();
    }
    join(adder);
    return real ? realSet.contains(7) : brokenSet.contains(7);
  }

  private static void addSeven(
      boolean real, LockFreeListSet<Integer> realSet, BrokenFlagListSet<Integer> brokenSet) {
    if (real) {
      realSet.add(7);
    } else {
      brokenSet.add(7);
    }
  }

  /** Scenario 3: random adds, removes and contains; per key, adds minus removes is 0 or 1. */
  private static void concurrentRun() {
    int threads = Config.threads();
    int keys = 64;
    int opsPerThread = 50_000;
    System.out.println("== Scenario 3: " + threads + " threads, " + keys + " keys ==");
    var set = new LockFreeListSet<Integer>();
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
    check(set.physicalLength() <= keys, "list longer than the key space");
    System.out.println(
        threads * opsPerThread
            + " operations: every key's adds minus removes matches contains; "
            + present.size()
            + " keys present, sorted="
            + isSorted(present));
    check(isSorted(present), "list is not sorted");
  }

  private static boolean isSorted(List<Integer> list) {
    for (int i = 1; i < list.size(); i++) {
      if (list.get(i - 1) >= list.get(i)) {
        return false;
      }
    }
    return true;
  }

  private static void join(Thread t) throws InterruptedException {
    t.join(5_000);
    check(!t.isAlive(), t.getName() + " did not finish");
  }
}
