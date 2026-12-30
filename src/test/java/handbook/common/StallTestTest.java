package handbook.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StallTestTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  @Test
  void gateFreezesOnlyTheNamedPointAndOnlyUpToItsQuota() throws Exception {
    StallTest.Gate gate = new StallTest.Gate("p", 1);
    gate.at("other"); // a different point passes straight through
    assertEquals(0, gate.arrivals());
    Thread t = new Thread(() -> gate.at("p"));
    t.start();
    assertTrue(gate.awaitFrozen(TIMEOUT));
    gate.at("p"); // quota used up: passes through
    assertEquals(2, gate.arrivals());
    gate.release();
    t.join();
  }

  @Test
  void nonBlockingStructureLetsOthersFinish() {
    // The "structure" is one atomic counter; the victim freezes after a step, others still finish.
    AtomicInteger counter = new AtomicInteger();
    StallTest.Gate gate = new StallTest.Gate("mid", 1);
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> {
              counter.incrementAndGet();
              gate.at("mid");
            },
            3,
            id -> counter.incrementAndGet(),
            TIMEOUT);
    assertTrue(ok);
    assertEquals(4, counter.get());
  }

  @Test
  void lockBasedStructureStopsOthers() {
    // The victim freezes while holding the monitor, so the others cannot get in: a blocking design.
    Object lock = new Object();
    StallTest.Gate gate = new StallTest.Gate("held", 1);
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> {
              synchronized (lock) {
                gate.at("held");
              }
            },
            2,
            id -> {
              synchronized (lock) {
                Thread.onSpinWait();
              }
            },
            Duration.ofMillis(300));
    assertFalse(ok);
  }

  @Test
  void freezeWaitHasItsOwnTimeoutSeparateFromTheOthersTimeout() {
    StallTest.Gate gate = new StallTest.Gate("w", 1);
    // The victim reaches the gate only after a short pause, which a 1 ns freeze wait would miss
    // but the long one covers, while the others still get just the short timeout.
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> gate.at("w"),
            1,
            id -> {},
            Duration.ofSeconds(20),
            Duration.ofSeconds(5));
    assertTrue(ok);
    assertThrows(
        AssertionError.class,
        () ->
            StallTest.othersFinish(
                new StallTest.Gate("never", 1),
                1,
                id -> {},
                1,
                id -> {},
                Duration.ofMillis(100),
                Duration.ofSeconds(20)));
  }

  @Test
  void failsWhenVictimsNeverReachThePoint() {
    StallTest.Gate gate = new StallTest.Gate("never", 1);
    assertThrows(
        AssertionError.class,
        () -> StallTest.othersFinish(gate, 1, id -> {}, 1, id -> {}, Duration.ofMillis(200)));
  }

  @Test
  void victimFailureIsReported() {
    StallTest.Gate gate = new StallTest.Gate("x", 1);
    AtomicBoolean reached = new AtomicBoolean();
    assertThrows(
        AssertionError.class,
        () ->
            StallTest.othersFinish(
                gate,
                1,
                id -> {
                  gate.at("x");
                  reached.set(true);
                  throw new IllegalStateException("victim broke");
                },
                1,
                id -> {},
                TIMEOUT));
    assertTrue(reached.get());
  }

  @Test
  void otherFailuresPropagateInsteadOfCountingAsStalls() {
    StallTest.Gate gate = new StallTest.Gate("y", 1);
    assertThrows(
        AssertionError.class,
        () ->
            StallTest.othersFinish(
                gate,
                1,
                id -> gate.at("y"),
                1,
                id -> {
                  throw new IllegalStateException("bug in the structure");
                },
                TIMEOUT));
  }

  @Test
  void interruptedFrozenThreadResumes() throws Exception {
    StallTest.Gate gate = new StallTest.Gate("z", 1);
    Thread t = new Thread(() -> gate.at("z"));
    t.start();
    assertTrue(gate.awaitFrozen(TIMEOUT));
    t.interrupt(); // an interrupt wakes the frozen thread; it must not hang forever
    t.join(TIMEOUT.toMillis());
    assertFalse(t.isAlive());
  }

  @Test
  void interruptedCallerFailsFast() {
    StallTest.Gate gate = new StallTest.Gate("w", 1);
    Thread.currentThread().interrupt();
    try {
      assertThrows(
          AssertionError.class,
          () -> StallTest.othersFinish(gate, 1, id -> gate.at("w"), 1, id -> {}, TIMEOUT));
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void victimThatDiesBeforeGateIsNamedNotTimedOut() {
    StallTest.Gate gate = new StallTest.Gate("never", 1);
    AssertionError e =
        assertThrows(
            AssertionError.class,
            () ->
                StallTest.othersFinish(
                    gate,
                    1,
                    id -> {
                      throw new IllegalStateException("early");
                    },
                    1,
                    id -> {},
                    Duration.ofMillis(300)));
    assertTrue(e.getMessage().contains("failed before reaching"), e.getMessage());
  }

  @Test
  void victimCountMustMatchTheGateQuota() {
    StallTest.Gate gate = new StallTest.Gate("q", 2);
    assertEquals(2, gate.maxFrozen());
    assertThrows(
        IllegalArgumentException.class,
        () -> StallTest.othersFinish(gate, 1, id -> {}, 1, id -> {}, TIMEOUT));
  }

  @Test
  void victimThatHangsAfterItsReleaseIsReported() {
    StallTest.Gate gate = new StallTest.Gate("v", 1);
    CountDownLatch never = new CountDownLatch(1);
    AssertionError e =
        assertThrows(
            AssertionError.class,
            () ->
                StallTest.othersFinish(
                    gate,
                    1,
                    id -> {
                      gate.at("v");
                      never.await(); // the others are fine, but the thawed victim never returns
                    },
                    1,
                    id -> {},
                    Duration.ofMillis(300)));
    never.countDown();
    assertTrue(e.getMessage().contains("did not finish after it was released"), e.getMessage());
  }

  @Test
  void interruptedCallerStillWaitsForTheReleasedVictim() {
    StallTest.Gate gate = new StallTest.Gate("v", 1);
    Thread caller = Thread.currentThread();
    CountDownLatch never = new CountDownLatch(1);
    assertTrue(
        StallTest.othersFinish(
            gate,
            1,
            id -> {
              gate.at("v");
              caller.interrupt(); // the caller is joining this thread now, or is about to
              assertFalse(never.await(200, TimeUnit.MILLISECONDS)); // still busy for a while
            },
            1,
            id -> {},
            Duration.ofSeconds(10)));
    assertTrue(Thread.interrupted(), "the caller's interrupt is kept");
  }

  @Test
  void releasedVictimGetsTheLongerOfTheTwoWaits() {
    StallTest.Gate gate = new StallTest.Gate("v", 1);
    CountDownLatch never = new CountDownLatch(1);
    CountDownLatch blocked = new CountDownLatch(1);
    // The other thread blocks, so the short wait passes; the victim then needs longer than that.
    assertFalse(
        StallTest.othersFinish(
            gate,
            1,
            id -> {
              gate.at("v");
              assertFalse(never.await(600, TimeUnit.MILLISECONDS));
            },
            1,
            id -> blocked.await(10, TimeUnit.SECONDS),
            Duration.ofSeconds(10),
            Duration.ofMillis(100)));
    blocked.countDown();
  }
}
