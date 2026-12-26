package handbook.ex07_universal_wf;

import handbook.common.Config;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/**
 * Wraps an {@link ArrayDeque} and a {@link TreeMap} with no extra code, then runs the deque with
 * one deliberately slow thread and prints the most loop iterations any call needed (it never
 * exceeds {@code n + 1}).
 *
 * <p>Run: {@code java -cp target/classes handbook.ex07_universal_wf.Demo}. Exits non-zero if a
 * check fails.
 */
public final class Demo {
  private static final int PER_THREAD = 2_000;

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
   * @return true if every check passed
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

  /** Throws if {@code ok} is false, so {@link #guarded} can report it. */
  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static void runScenarios() {
    int threads = Math.max(4, Config.threads());
    System.out.println("handbook.threads=" + threads + ", seed " + Config.seed());
    treeMap(threads);
    slowThread(threads);
    System.out.println("OK");
  }

  /** Scenario 1: a sequential {@code TreeMap} becomes concurrent; every thread's keys survive. */
  private static void treeMap(int threads) {
    System.out.println("== A TreeMap, made concurrent with no extra code ==");
    var map = new WaitFreeUniversal<TreeMap<Integer, Integer>, Integer>(threads, TreeMap::new);
    Workers.run(
        threads,
        Duration.ofSeconds(20),
        id -> {
          for (int i = 0; i < PER_THREAD; i++) {
            int key = id * PER_THREAD + i;
            map.apply(id, m -> m.put(key, key));
          }
        });
    int size = map.apply(0, TreeMap::size);
    System.out.println(threads + " threads put " + threads * PER_THREAD + " keys; size " + size);
    check(size == threads * PER_THREAD, "keys lost: " + size);
  }

  /**
   * Scenario 2: thread 0 spins after every consensus call, so it is always behind. Its calls are
   * finished by helpers or by itself within {@code n + 1} iterations anyway.
   */
  private static void slowThread(int threads) {
    System.out.println("== An ArrayDeque with one slow thread ==");
    var slowName = "slow";
    var deque =
        new WaitFreeUniversal<ArrayDeque<Integer>, Integer>(
            threads,
            ArrayDeque::new,
            point -> {
              if (point.equals("universal.afterDecide")
                  && Thread.currentThread().getName().equals(slowName)) {
                for (int i = 0; i < 500; i++) {
                  Thread.onSpinWait();
                }
              }
            });
    var worst = new AtomicInteger();
    var worstSlow = new AtomicInteger();
    Workers.run(
        threads,
        Duration.ofSeconds(20),
        id -> {
          if (id == 0) {
            Thread.currentThread().setName(slowName);
          }
          for (int i = 0; i < PER_THREAD; i++) {
            int item = i;
            deque.apply(
                id,
                d -> {
                  d.add(item);
                  return item;
                });
            int loops = deque.lastIterations(id);
            worst.accumulateAndGet(loops, Math::max);
            if (id == 0) {
              worstSlow.accumulateAndGet(loops, Math::max);
            }
          }
        });
    System.out.println(
        "most iterations any call needed: "
            + worst
            + " (slow thread: "
            + worstSlow
            + "; bound n + 1 = "
            + (threads + 1)
            + ")");
    check(worst.get() <= threads + 1, "a call needed more than n + 1 iterations");
    int size = deque.apply(0, ArrayDeque::size);
    check(size == threads * PER_THREAD, "items lost: " + size);
  }
}
