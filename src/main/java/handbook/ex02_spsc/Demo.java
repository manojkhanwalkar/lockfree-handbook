package handbook.ex02_spsc;

import handbook.common.Backoff;
import handbook.common.Config;
import handbook.common.Stopwatch;
import handbook.common.Workers;
import handbook.common.structures.SpscRing;
import handbook.common.structures.SpscRing.Ordering;
import java.time.Duration;
import java.util.function.IntConsumer;

/**
 * Moves five million items through a ring in each memory-ordering flavour and shows what happens
 * when two producers break the one-producer rule.
 *
 * <p>Run: {@code java -cp target/classes handbook.ex02_spsc.Demo}. Exits non-zero if a check fails.
 */
public final class Demo {
  private static final int ITEMS = 5_000_000;
  private static final int CAPACITY = 1024;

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
   * Runs every scenario and prints the verdict.
   *
   * @return true if every check passed
   */
  static boolean run() {
    System.out.println("Seed " + Config.seed() + " (replay with -Dhandbook.seed)");
    boolean ok = true;
    for (Ordering ordering : Ordering.values()) {
      ok &= transfer(ordering);
    }
    ok &= secondProducerIsCaught();
    System.out.println(ok ? "OK" : "FAILED");
    return ok;
  }

  /**
   * One producer thread offers 0..N-1 in order and one consumer polls them. The ring is small, so
   * both sides keep meeting "full" and "empty" and retry; the retry loops live here in the caller,
   * the ring's own methods never loop. If the consumer ever sees a number out of order, a
   * happens-before edge is missing.
   */
  private static boolean transfer(Ordering ordering) {
    SpscRing<Integer> ring = new SpscRing<>(CAPACITY, ordering);
    long[] sum = new long[1];
    int[] outOfOrder = {0};
    Stopwatch watch = new Stopwatch();
    Workers.run(
        2,
        Duration.ofSeconds(10),
        id -> {
          if (id == 0) {
            Backoff backoff = new Backoff();
            for (int i = 0; i < ITEMS; i++) {
              // A full ring means "try again soon", so back off (spin, then park) until there is
              // room.
              while (!ring.offer(i)) {
                backoff.backoff();
              }
              backoff.reset();
            }
          } else {
            Backoff backoff = new Backoff();
            for (int expected = 0; expected < ITEMS; expected++) {
              Integer got;
              // An empty ring means "nothing yet", so back off until the producer publishes.
              while ((got = ring.poll()) == null) {
                backoff.backoff();
              }
              backoff.reset();
              outOfOrder[0] += got == expected ? 0 : 1;
              sum[0] += got;
            }
          }
        });
    watch.report(ordering + " ring", ITEMS);
    long expectedSum = (long) ITEMS * (ITEMS - 1) / 2;
    boolean ok = outOfOrder[0] == 0 && sum[0] == expectedSum && ring.poll() == null;
    System.out.println(
        ordering
            + ": "
            + ITEMS
            + " items, out of order "
            + outOfOrder[0]
            + ", "
            + (ok ? "ok" : "BAD"));
    return ok;
  }

  /**
   * Assertion mode: a second thread calling {@code offer} is rejected instead of silently
   * corrupting the ring.
   */
  private static boolean secondProducerIsCaught() {
    SpscRing<Integer> ring = new SpscRing<>(8, Ordering.VOLATILE, true);
    ring.offer(1);
    boolean[] rejected = {false};
    // Workers runs the body on a separate thread, which is the intruder here.
    Workers.run(1, Duration.ofSeconds(10), id -> rejected[0] = !offerAccepted(ring));
    System.out.println("Second producer rejected in assertion mode: " + rejected[0]);
    return rejected[0];
  }

  /** Returns false if assertion mode rejected this thread as a second producer. */
  static boolean offerAccepted(SpscRing<Integer> ring) {
    try {
      return ring.offer(2);
    } catch (IllegalStateException e) {
      return false;
    }
  }
}
