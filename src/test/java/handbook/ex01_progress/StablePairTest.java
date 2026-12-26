package handbook.ex01_progress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.Workers;
import handbook.ex01_progress.StablePair.Pair;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Tests the obstruction-free pair read with an adversary that runs inside the hook points. */
class StablePairTest {
  /** Builds a pair whose hook calls {@code adversary(point)} on the reading thread. */
  private static StablePair pairWith(Consumer<String> adversary, StablePair[] self) {
    self[0] = new StablePair(adversary::accept);
    return self[0];
  }

  /**
   * Reads on a helper thread with a deadline, so a progress regression fails instead of hanging.
   */
  private static Pair readWithin(StablePair p) {
    return assertTimeoutPreemptively(
        Duration.ofSeconds(10), p::read, "read must finish once the adversary stops writing");
  }

  @Test
  void sequentialReadsSeeTheLatestWrites() {
    StablePair p = new StablePair();
    assertEquals(new Pair(0, 0), p.read());
    p.write(5);
    assertEquals(new Pair(5, 5), p.read());
    p.setFirst(7);
    assertEquals(new Pair(7, 5), p.read());
    p.setSecond(9);
    assertEquals(new Pair(7, 9), p.read());
  }

  @Test
  void nullHookIsRejectedAtConstruction() {
    assertThrows(NullPointerException.class, () -> new StablePair(null));
  }

  @Test
  void tornFirstCollectIsNeverReturned() {
    // The adversary writes (1, 1) after the reader read first = 0 but before it read second.
    // The first collect is then the impossible pair (0, 1); the second collect must expose it.
    StablePair[] self = new StablePair[1];
    AtomicBoolean done = new AtomicBoolean();
    StablePair p =
        pairWith(
            point -> {
              if (point.equals("pair.midCollect") && done.compareAndSet(false, true)) {
                self[0].write(1);
              }
            },
            self);
    Pair got = readWithin(p);
    assertEquals(new Pair(1, 1), got, "a pair that really existed");
  }

  @Test
  void changeToOnlyTheSecondFieldBetweenCollectsForcesRetry() {
    StablePair[] self = new StablePair[1];
    AtomicInteger between = new AtomicInteger();
    StablePair p =
        pairWith(
            point -> {
              if (point.equals("pair.betweenCollects") && between.incrementAndGet() == 1) {
                self[0].setSecond(9);
              }
            },
            self);
    assertEquals(new Pair(0, 9), readWithin(p));
    assertEquals(2, between.get(), "one retry: the first comparison saw second change");
  }

  @Test
  void changeToOnlyTheFirstFieldBetweenCollectsForcesRetry() {
    StablePair[] self = new StablePair[1];
    AtomicInteger between = new AtomicInteger();
    StablePair p =
        pairWith(
            point -> {
              if (point.equals("pair.betweenCollects") && between.incrementAndGet() == 1) {
                self[0].setFirst(4);
              }
            },
            self);
    assertEquals(new Pair(4, 0), readWithin(p));
    assertEquals(2, between.get(), "one retry: the first comparison saw first change");
  }

  @Test
  void writeOfTheSameValueStillCountsAsChange() {
    // Versions, not values, detect change: rewriting 0 over 0 must still force a retry.
    StablePair[] self = new StablePair[1];
    AtomicInteger between = new AtomicInteger();
    StablePair p =
        pairWith(
            point -> {
              if (point.equals("pair.betweenCollects") && between.incrementAndGet() == 1) {
                self[0].setFirst(0);
              }
            },
            self);
    assertEquals(new Pair(0, 0), readWithin(p));
    assertEquals(2, between.get());
  }

  @Test
  void writerChangingThePairBetweenEveryTwoCollectsStarvesTheReader() {
    int rounds = 500;
    StablePair[] self = new StablePair[1];
    AtomicInteger between = new AtomicInteger();
    StablePair p =
        pairWith(
            point -> {
              if (point.equals("pair.betweenCollects")) {
                int n = between.incrementAndGet();
                if (n <= rounds) {
                  self[0].write(n); // the adversary writes during every one of the first rounds
                }
              }
            },
            self);
    Pair got = readWithin(p);
    // The read needed rounds + 1 comparisons: it made no progress while writes kept landing,
    // then finished on the first round after the writer stopped.
    assertEquals(rounds + 1, between.get());
    assertEquals(new Pair(rounds, rounds), got);
  }

  @Test
  void readsAreConsistentWhileRealWriterRuns() {
    // Invariant of write(v): second is either first (both written) or first - 1 (between the two
    // field writes). A single-collect reader could see a torn pair such as (v - 5, v) or (v - 1,
    // v); this one never.
    StablePair p = new StablePair();
    int writes = 20_000 + Config.random("pair-writes").nextInt(20_000);
    AtomicBoolean writerDone = new AtomicBoolean();
    Workers.run(
        Config.threads(),
        Duration.ofSeconds(30),
        id -> {
          if (id == 0) {
            for (int v = 1; v <= writes; v++) {
              p.write(v);
            }
            writerDone.set(true);
            return;
          }
          long reads = 0;
          while (!writerDone.get() || reads == 0) {
            Pair got = p.read();
            reads++;
            assertTrue(
                got.second() == got.first() || got.second() == got.first() - 1,
                "inconsistent pair " + got);
          }
        });
    assertEquals(new Pair(writes, writes), p.read(), "once the writer stops a read finishes");
  }

  @Test
  void hookNoneIsUsedByDefault() {
    StablePair p = new StablePair(Hook.NONE);
    p.write(3);
    assertEquals(new Pair(3, 3), p.read());
  }
}
