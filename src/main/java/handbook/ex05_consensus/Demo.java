package handbook.ex05_consensus;

import handbook.common.Config;
import handbook.common.StallTest;
import handbook.common.Workers;
import handbook.ex05_consensus.InterleavingExplorer.Result;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/**
 * Runs the three consensus objects many times, then shows the explorer finding a disagreeing
 * schedule in a read/write protocol and none in the CAS protocol, then freezes a thread inside a
 * consensus object to show that the other thread still decides.
 */
public final class Demo {
  /** Rounds each consensus object is raced for. */
  private static final int ROUNDS = 5_000;

  /** Proposals are {@code round * STRIDE + threadId}, so the winner can be read from the value. */
  private static final int STRIDE = 1_000;

  private static final Duration TIMEOUT = Duration.ofSeconds(8);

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

  /**
   * Threads for the CAS race: at least 2, or one thread would always win and the spread check fail.
   */
  static int raceThreads() {
    return Math.max(2, Config.threads());
  }

  private static void runScenarios() {
    System.out.println("handbook.threads=" + Config.threads() + ", seed " + Config.seed());
    System.out.println("== Scenario 1: race each consensus object, " + ROUNDS + " rounds ==");
    race("QueueConsensus", 2, id -> new QueueConsensus<>(), ROUNDS);
    race("SwapConsensus", 2, id -> new SwapConsensus<>(), ROUNDS);
    race("CasConsensus", raceThreads(), CasConsensus::new, ROUNDS);
    System.out.println("== Scenario 2: every interleaving of a two-thread protocol ==");
    explore();
    System.out.println("== Scenario 3: a thread frozen inside the object ==");
    frozenThreads();
    System.out.println("OK");
  }

  /**
   * Scenario 1. For each round a fresh object is raced by {@code n} threads that start together (a
   * spin barrier per round, so the decisive steps really overlap). Afterwards every round must show
   * agreement and validity, and the winners should be spread over the threads: if one thread always
   * won, the race would not be exercising the object.
   *
   * @param factory builds the object for a given thread count; the two-thread classes ignore it
   */
  private static void race(
      String name, int n, IntFunction<Consensus<Integer>> factory, int rounds) {
    var objects = new Consensus<?>[rounds];
    for (int r = 0; r < rounds; r++) {
      objects[r] = factory.apply(n);
    }
    var arrived = new AtomicIntegerArray(rounds);
    var decisions = new AtomicReferenceArray<Integer>(rounds * n);
    Workers.run(
        n,
        TIMEOUT,
        id -> {
          for (int r = 0; r < rounds; r++) {
            awaitAll(arrived, r, n);
            @SuppressWarnings("unchecked")
            var consensus = (Consensus<Integer>) objects[r];
            decisions.set(r * n + id, consensus.decide(id, r * STRIDE + id));
          }
        });
    int[] wins = new int[n];
    for (int r = 0; r < rounds; r++) {
      Integer first = decisions.get(r * n);
      check(first != null, name + ": round " + r + " has no decision");
      for (int id = 0; id < n; id++) {
        check(
            Objects.equals(decisions.get(r * n + id), first), name + ": round " + r + " disagreed");
      }
      // Validity: the decision is a proposal of this round, from one of the n threads.
      int proposer = first - r * STRIDE;
      check(proposer >= 0 && proposer < n, name + ": round " + r + " decided " + first);
      wins[proposer]++;
    }
    System.out.println(
        name
            + " ("
            + n
            + " threads): "
            + rounds
            + " rounds, all agreed; wins by thread "
            + Arrays.toString(wins));
    // Spread, not a fixed share: with 2 threads each should win far more than never.
    check(Arrays.stream(wins).filter(w -> w > 0).count() > 1, name + ": one thread always won");
  }

  /** Spins until all {@code n} threads have reached round {@code r}, or fails after a timeout. */
  private static void awaitAll(AtomicIntegerArray arrived, int r, int n) {
    arrived.incrementAndGet(r);
    long deadline = System.nanoTime() + TIMEOUT.toNanos();
    int spins = 0;
    while (arrived.get(r) < n) {
      check(System.nanoTime() < deadline, "round barrier timed out");
      // Park briefly now and then so that a single-core run (taskset -c 0) lets the others arrive.
      if (++spins % 64 == 0) {
        pauseBriefly();
      } else {
        Thread.onSpinWait();
      }
    }
  }

  /** Sleeps for a few microseconds, so that on one core the threads we wait for can run. */
  private static void pauseBriefly() {
    try {
      Thread.sleep(0, 20_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while waiting for the round barrier", e);
    }
  }

  /**
   * Scenario 2: explore every interleaving of read/write protocols (which must fail) and of the
   * CAS, swap and queue protocols (which must not), with proposals 100 and 200.
   */
  private static void explore() {
    Result adopt = Protocols.readWriteAdopt(100, 200);
    report("read/write, adopt the other's value", adopt);
    check(adopt.violations() > 0, "the adopt protocol should have a disagreeing schedule");

    Result min = Protocols.readWriteMin(100, 200);
    report("read/write, decide the minimum", min);
    check(min.violations() > 0, "the minimum protocol should have a disagreeing schedule");
    System.out.println("  the disagreeing schedule of the minimum protocol:");
    for (String line : min.trace()) {
      System.out.println("    " + line);
    }
    System.out.println("    final state: " + min.finalState());

    report("CAS protocol", Protocols.cas(100, 200));
    report("swap protocol", Protocols.swap(100, 200));
    report("queue protocol", Protocols.queue(100, 200));
    check(Protocols.cas(100, 200).holdsForAll(), "CAS protocol must agree in every schedule");
    check(Protocols.swap(100, 200).holdsForAll(), "swap protocol must agree in every schedule");
    check(Protocols.queue(100, 200).holdsForAll(), "queue protocol must agree in every schedule");

    Result late = Protocols.casPublishTooLate(100, 200);
    report("CAS, but publishing after the race", late);
    check(late.violations() > 0, "publishing late must be caught");
    System.out.println(
        "Note: this shows that THESE read/write protocols fail. That no read/write protocol can"
            + " work is a theorem; this program does not prove it.");
  }

  private static void report(String name, Result result) {
    System.out.println(
        name + ": " + result.violations() + " of " + result.total() + " schedules disagree");
  }

  /**
   * Scenario 3: freeze one thread inside {@link CasConsensus}, once just after publishing and once
   * just after winning, and check that the other thread still decides, and that after the release
   * the frozen thread agrees with it.
   */
  private static void frozenThreads() {
    for (String point : new String[] {"consensus.afterPublish", "consensus.afterDecide"}) {
      var gate = new StallTest.Gate(point, 1);
      var consensus = new CasConsensus<String>(2, gate);
      var results = new AtomicReferenceArray<String>(2);
      boolean finished =
          StallTest.othersFinish(
              gate,
              1,
              id -> results.set(0, consensus.decide(0, "from-0")),
              1,
              id -> results.set(1, consensus.decide(1, "from-1")),
              TIMEOUT);
      check(finished, "the other thread was blocked by a thread frozen at " + point);
      System.out.println(
          "frozen at "
              + point
              + ": thread 1 decided "
              + results.get(1)
              + ", thread 0 (after"
              + " release) decided "
              + results.get(0));
      check(results.get(0) != null && results.get(0).equals(results.get(1)), "disagreement");
    }
  }

  /** Throws {@code AssertionError} if {@code ok} is false; {@link #guarded} reports it. */
  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
