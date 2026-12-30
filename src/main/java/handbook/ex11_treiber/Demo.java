package handbook.ex11_treiber;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.Hook;
import handbook.common.Stopwatch;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/** Runs the Treiber stack: one forced CAS failure and retry, then a mixed multi-thread load. */
public final class Demo {
  private Demo() {}

  /**
   * Runs both scenarios and exits non-zero if a check fails.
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
   * Runs both scenarios.
   *
   * @return true if every check passed; a failed check is printed and returns false
   */
  static boolean run() {
    return guarded(() -> {
      forcedRetry();
      mixedLoad();
      System.out.println("OK");
    });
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

  /**
   * Scenario 1: force one CAS failure on a single thread. The hook fires after push(1) has read the
   * top but before its CAS, and pushes 99 itself. That moves the top, so the CAS must fail and
   * push(1) retries on top of 99. Expect pop order 1, 99.
   */
  private static void forcedRetry() {
    System.out.println("== Scenario 1: one forced CAS failure and retry ==");
    AtomicInteger casAttempts = new AtomicInteger();
    AtomicBoolean interfered = new AtomicBoolean();
    TreiberStack<Integer>[] holder = newHolder();
    Hook hook =
        point -> {
          if (point.equals("push.beforeCas")) {
            int attempt = casAttempts.incrementAndGet();
            System.out.println("  push attempt " + attempt + ": about to CAS");
            if (interfered.compareAndSet(false, true)) {
              System.out.println("  (rival pushes 99 now, so the top changes under us)");
              holder[0].push(99); // nested call: its own hook call is attempt 2, no rival again
            }
          }
        };
    holder[0] = new TreiberStack<>(hook);
    holder[0].push(1);
    // Attempts: 1 (outer, fails), 2 (rival's push, succeeds), 3 (outer retry, succeeds).
    check(casAttempts.get() == 3, "expected 3 CAS attempts, saw " + casAttempts.get());
    Integer first = holder[0].pop();
    Integer second = holder[0].pop();
    System.out.println("  pops: " + first + ", " + second + ", then " + holder[0].pop());
    check(first == 1 && second == 99, "retry should land 1 on top of 99");
    check(holder[0].pop() == null, "stack should be empty");
  }

  @SuppressWarnings("unchecked")
  private static TreiberStack<Integer>[] newHolder() {
    return new TreiberStack[1];
  }

  /** Scenario 2: threads push distinct values and pop at random; nothing may be lost or doubled. */
  private static void mixedLoad() {
    int threads = Config.threads();
    int perThread = 20_000;
    System.out.println("== Scenario 2: mixed load, " + threads + " threads, seed " + Config.seed());
    TreiberStack<Integer> stack = new TreiberStack<>();
    Conservation<Integer> conservation = new Conservation<>();
    ConcurrentLinkedQueue<Integer> popped = new ConcurrentLinkedQueue<>();
    Stopwatch watch = new Stopwatch();
    Workers.run(
        threads,
        Duration.ofSeconds(8),
        id -> {
          var random = Config.random("demo" + id);
          for (int i = 0; i < perThread; i++) {
            int value = id * perThread + i; // distinct across threads
            conservation.in(value);
            stack.push(value);
            if (random.nextBoolean()) {
              Integer v = stack.pop();
              if (v != null) {
                conservation.out(v);
                popped.add(v);
              }
            }
          }
        });
    // One push per loop, plus a pop only when the coin came up heads: count what really ran.
    watch.report("treiber push/pop", (long) threads * perThread + popped.size());
    List<Integer> leftover = new ArrayList<>();
    for (Integer v; (v = stack.pop()) != null; ) {
      leftover.add(v);
    }
    conservation.check(leftover); // popped + leftover == pushed, no duplicates
    System.out.println(
        "  popped during run: " + popped.size() + ", left on stack: " + leftover.size());
  }

  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
