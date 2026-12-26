package handbook.ex09_aba;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.Hook;
import handbook.common.LinChecker;
import handbook.common.StallTest;
import handbook.common.Workers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class PooledStackTest {
  record Push(int value) {}

  record Pop() {}

  static final LinChecker.Model<List<Integer>> STACK =
      new LinChecker.Model<>() {
        @Override
        public List<Integer> init() {
          return List.of();
        }

        @Override
        public Optional<List<Integer>> step(List<Integer> state, Object op, Object result) {
          if (op instanceof Push p) {
            List<Integer> next = new ArrayList<>();
            next.add(p.value());
            next.addAll(state);
            return Optional.of(List.copyOf(next));
          }
          Object top = state.isEmpty() ? null : state.get(0);
          if (!Objects.equals(top, result)) {
            return Optional.empty();
          }
          return Optional.of(state.isEmpty() ? state : List.copyOf(state.subList(1, state.size())));
        }
      };

  private static final List<Supplier<PooledStack<Integer>>> BOTH =
      List.of(PooledStackBroken::new, PooledStackStamped::new);

  // ---- the scripted schedule ----

  /** Runs a schedule under a hard time limit so a hang is a named failure, not a stuck build. */
  private static Schedule.Outcome timed(java.util.function.Supplier<Schedule.Outcome> run) {
    return assertTimeoutPreemptively(Duration.ofSeconds(30), run::get);
  }

  /**
   * A stack that holds its monitor across the stall: the rival is blocked while the victim waits.
   */
  private static final class Locking implements PooledStack<String> {
    private final PooledStackBroken<String> inner;

    Locking(Hook hook) {
      inner = new PooledStackBroken<>(hook);
    }

    @Override
    public void push(String value) {
      synchronized (this) {
        inner.push(value);
      }
    }

    @Override
    public synchronized String pop() {
      return inner.pop();
    }

    @Override
    public List<String> snapshot() {
      return inner.snapshot();
    }

    @Override
    public int nodesAllocated() {
      return inner.nodesAllocated();
    }
  }

  @Test
  void scheduleFailsByNameWhenTheStackBlocksTheRivalWhileTheVictimIsFrozen() {
    var e =
        assertThrows(AssertionError.class, () -> timed(() -> Schedule.run(Locking::new, l -> {})));
    assertTrue(e.getMessage().contains("rival is blocked"), e.getMessage());
  }

  @Test
  void brokenStackIsCorruptedByTheScriptedSchedule() {
    var out = timed(() -> Schedule.run(PooledStackBroken::new, line -> {}));
    assertEquals(3, out.nodesAllocated(), "the push of x must reuse a pooled node");
    assertEquals(List.of("a", "b"), out.rivalPops());
    assertEquals("x", out.victimResult(), "the stale pop returns the reused node's value");
    // b was popped by the rival, yet the stale CAS put it back on top: it is popped twice.
    assertEquals(List.of("b", "c"), out.drained(), "b must come back after being popped");
    assertEquals(3, out.hookCalls(), "no retry: the stale CAS succeeded");
  }

  @Test
  void brokenCorruptionIsRepeatableEveryTime() {
    for (int i = 0; i < 50; i++) {
      var out = timed(() -> Schedule.run(PooledStackBroken::new, line -> {}));
      assertEquals(List.of("b", "c"), out.drained(), "run " + i);
    }
  }

  @Test
  void stampedStackRejectsTheStaleCasAndRetries() {
    var out = timed(() -> Schedule.run(PooledStackStamped::new, line -> {}));
    assertEquals(3, out.nodesAllocated(), "the same reuse happens as in the broken run");
    assertEquals(List.of("a", "b"), out.rivalPops());
    assertEquals("x", out.victimResult());
    assertEquals(List.of("c"), out.drained(), "nothing lost, nothing doubled");
    assertEquals(4, out.hookCalls(), "the victim read twice: the first CAS failed");
  }

  @Test
  void scheduleLogsEveryStep() {
    List<String> lines = new ArrayList<>();
    timed(() -> Schedule.run(PooledStackStamped::new, lines::add));
    assertEquals(7, lines.size());
    assertTrue(lines.get(0).contains("top -> a -> b -> c"), lines.get(0));
    assertTrue(lines.get(4).contains("top -> x -> c"), lines.get(4));
    assertTrue(lines.get(5).contains("stamp"), lines.get(5));
  }

  @Test
  void scheduleFailsWithNamedAssertionWhenTheVictimNeverFreezes() {
    // A hook that is ignored: the stack never reaches the gate, so the victim cannot freeze.
    var e = assertThrows(AssertionError.class, () -> Schedule.run(h -> new Plain(), line -> {}));
    assertTrue(e.getMessage().contains("never reached"), e.getMessage());
  }

  @Test
  void scheduleReportsFailingVictim() {
    var e =
        assertThrows(
            AssertionError.class,
            () ->
                Schedule.run(
                    h ->
                        new Plain() {
                          @Override
                          public String pop() {
                            h.at("pop.afterReadNext");
                            if (Thread.currentThread().getName().equals("victim")) {
                              throw new AssertionError("boom");
                            }
                            return super.pop();
                          }
                        },
                    line -> {}));
    assertTrue(e.getMessage().contains("victim failed"), e.getMessage());
  }

  @Test
  void waitsReportTimeoutsAndKeepTheInterruptFlag() throws Exception {
    var gate = new StallTest.Gate("x", 1);
    assertEquals(false, Schedule.awaitFrozen(gate, Duration.ofMillis(10)));
    var hold = new java.util.concurrent.CountDownLatch(1);
    Thread live =
        new Thread(() -> {
          try {
            hold.await(10, java.util.concurrent.TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    live.setDaemon(true);
    live.start();
    try {
      var e = assertThrows(AssertionError.class, () -> Schedule.join(live, 20));
      assertTrue(e.getMessage().contains("did not finish"), e.getMessage());
      Thread.currentThread().interrupt();
      assertThrows(AssertionError.class, () -> Schedule.awaitFrozen(gate, Duration.ofSeconds(5)));
      assertTrue(Thread.interrupted(), "the interrupt flag is restored");
      Thread.currentThread().interrupt();
      assertThrows(AssertionError.class, () -> Schedule.join(live, 5_000));
      assertTrue(Thread.interrupted(), "the interrupt flag is restored");
    } finally {
      Thread.interrupted();
      hold.countDown();
    }
  }

  /** A rival operation between a read and its CAS moves the top: the CAS fails, the op retries. */
  @Test
  void pushAndPopRetryWhenRivalMovesTheTop() {
    for (Function<Hook, PooledStack<Integer>> make :
        List.<Function<Hook, PooledStack<Integer>>>of(
            PooledStackBroken::new, PooledStackStamped::new)) {
      AtomicInteger calls = new AtomicInteger(-100); // disarmed while setting up
      @SuppressWarnings("unchecked")
      PooledStack<Integer>[] self = new PooledStack[1];
      self[0] =
          make.apply(point -> {
            if (calls.incrementAndGet() == 1) {
              self[0].push(99); // the rival: its own hook call is number 2, no rival again
            }
          });
      self[0].push(1);
      calls.set(0);
      self[0].push(2); // first hook call: rival pushes 99, our CAS fails, we retry on top of it
      assertEquals(2, self[0].pop());
      assertEquals(99, self[0].pop());
      calls.set(-100);
      self[0].push(3);
      calls.set(0);
      assertEquals(99, self[0].pop(), "the rival pushed 99 meanwhile; the retry sees it");
      assertEquals(3, self[0].pop());
      assertEquals(1, self[0].pop());
      assertNull(self[0].pop());
    }
  }

  /** A stack that ignores its hook, to prove the schedule reports a missing freeze. */
  private static class Plain implements PooledStack<String> {
    private final PooledStackBroken<String> inner = new PooledStackBroken<>(Hook.NONE);

    @Override
    public void push(String value) {
      inner.push(value);
    }

    @Override
    public String pop() {
      return inner.pop();
    }

    @Override
    public List<String> snapshot() {
      return inner.snapshot();
    }

    @Override
    public int nodesAllocated() {
      return inner.nodesAllocated();
    }
  }

  // ---- basic behaviour, both versions ----

  @Test
  void bothVersionsAreLifoAndReuseNodesSingleThreaded() {
    for (var make : BOTH) {
      PooledStack<Integer> s = make.get();
      assertNull(s.pop());
      for (int i = 1; i <= 3; i++) {
        s.push(i);
      }
      assertEquals(3, s.pop());
      assertEquals(2, s.pop());
      s.push(9);
      assertEquals(3, s.nodesAllocated(), "the pushed 9 reuses a pooled node");
      assertEquals(9, s.pop());
      assertEquals(1, s.pop());
      assertNull(s.pop());
    }
  }

  @Test
  void nullsAreRejected() {
    assertThrows(NullPointerException.class, () -> new PooledStackBroken<String>().push(null));
    assertThrows(NullPointerException.class, () -> new PooledStackStamped<String>().push(null));
    assertThrows(NullPointerException.class, () -> new PooledStackBroken<String>(null));
    assertThrows(NullPointerException.class, () -> new PooledStackStamped<String>(null));
  }

  @Test
  void describeShowsEmptyNormalAndLoopingStacks() {
    PooledStack<Integer> s = new PooledStackBroken<>();
    assertEquals("(empty)", s.describe());
    s.push(1);
    s.push(2);
    assertEquals("top -> 2 -> 1", s.describe());
    assertEquals("top -> 2 -> 1   [stamp 2]", stampedWith(2).describe());
  }

  private static PooledStackStamped<Integer> stampedWith(int pushes) {
    var s = new PooledStackStamped<Integer>();
    for (int i = 1; i <= pushes; i++) {
      s.push(i);
    }
    return s;
  }

  @Test
  void snapshotOfLoopedListIsBoundedAndDescribed() {
    // After the scripted corruption, push twice: the second push reuses b while b is on the stack.
    var gate = new StallTest.Gate("pop.afterReadNext", 1);
    var s = new PooledStackBroken<String>(gate);
    s.push("c");
    s.push("b");
    s.push("a");
    Thread victim = new Thread(s::pop);
    victim.setDaemon(true);
    victim.start();
    try {
      assertTimeoutPreemptively(
          Duration.ofSeconds(10), () -> assertTrue(gate.awaitFrozen(Duration.ofSeconds(5))));
      assertTimeoutPreemptively(
          Duration.ofSeconds(10),
          () -> {
            s.pop();
            s.pop();
            s.push("x");
          });
    } catch (Throwable t) {
      throw new AssertionError(t);
    } finally {
      gate.release();
    }
    assertTimeoutPreemptively(Duration.ofSeconds(10), () -> victim.join());
    // top is b, and b is also in the pool; the next push takes b and points it at itself.
    s.push("loop");
    assertEquals(PooledStack.MAX_SNAPSHOT + 1, s.snapshot().size());
    assertTrue(s.describe().endsWith("... (loops or too long)"), s.describe());
  }

  // ---- stamp ----

  @Test
  void stampAdvancesByOneOnEverySuccessfulPushAndPop() {
    var s = new PooledStackStamped<Integer>();
    assertEquals(0, s.stamp());
    s.push(1);
    assertEquals(1, s.stamp(), "push adds one");
    s.push(2);
    assertEquals(2, s.stamp());
    s.pop();
    assertEquals(3, s.stamp(), "pop adds one");
    s.pop();
    assertEquals(4, s.stamp());
    s.pop();
    assertEquals(4, s.stamp(), "an empty pop changes nothing");
  }

  // ---- concurrency, stamped stack ----

  @Test
  void stampedStackIsLinearizableWithNodeReuse() {
    LinChecker.stress(
        2_000,
        4,
        5,
        "pooled-stamped",
        () -> {
          var s = new PooledStackStamped<Integer>();
          return op -> {
            if (op instanceof Push p) {
              s.push(p.value());
              return null;
            }
            return s.pop();
          };
        },
        r -> r.nextBoolean() ? new Push(r.nextInt(100)) : new Pop(),
        STACK);
  }

  @Test
  void stampedStackConservesItemsWhileReusingNodes() {
    int threads = Config.threads();
    int perThread = 10_000;
    var s = new PooledStackStamped<Integer>();
    var c = new Conservation<Integer>();
    Workers.run(
        threads,
        Duration.ofSeconds(30),
        id -> {
          for (int i = 0; i < perThread; i++) {
            int v = id * perThread + i;
            c.in(v);
            s.push(v);
            Integer got = s.pop();
            if (got != null) {
              c.out(got);
            }
          }
        });
    List<Integer> left = new ArrayList<>();
    for (Integer v; (v = s.pop()) != null; ) {
      left.add(v);
    }
    c.check(left);
    assertTrue(s.nodesAllocated() < threads * perThread, "nodes must have been reused");
  }

  @Test
  void othersFinishWhilePopperIsFrozenAfterReadingNext() {
    var gate = new StallTest.Gate("pop.afterReadNext", 1);
    var s = new PooledStackStamped<Integer>(gate);
    s.push(-1); // the victim needs something to pop so that it reaches the hook
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> s.pop(),
            3,
            id -> {
              for (int i = 0; i < 1_000; i++) {
                s.push(i);
                s.pop();
              }
            },
            Duration.ofSeconds(20));
    assertTrue(ok, "others must finish while one popper is frozen after reading next");
  }
}
