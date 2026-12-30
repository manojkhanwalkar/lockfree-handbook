package handbook.ex12_elimination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

class EliminationStackTest {
  /** How long a waiter waits for a partner in the forced-collision tests. */
  private static final Duration WAIT = Duration.ofSeconds(2);

  /**
   * How long to wait for a thread to finish. A thread that swapped with a same-kind partner may
   * lose a real CAS race afterwards and wait once more, so this is more than two waits.
   */
  private static final Duration AWAIT = Duration.ofSeconds(10);

  /**
   * Widens the races. A thread is held for up to about 20 microseconds before its top CAS and parks
   * briefly there, so rivals get in first even on one core; a waiter parks once so a partner can
   * arrive.
   */
  private static final Hook DELAY_BEFORE_CAS =
      point -> {
        if (point.equals("push.beforeCas") || point.equals("pop.beforeCas")) {
          LockSupport.parkNanos(1_000);
          long end = System.nanoTime() + ThreadLocalRandom.current().nextLong(20_000);
          while (System.nanoTime() - end < 0) {
            Thread.onSpinWait();
          }
        } else if (point.equals("exchange.waiting")) {
          LockSupport.parkNanos(1_000);
        }
      };

  record Push(int value) {}

  record Pop() {}

  /** LIFO model: the state is the list of values, top first. States are immutable copies. */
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

  /** A one-slot stack whose waiters wait up to {@link #WAIT}, with a collision hook bound to it. */
  private static EliminationStack<Integer> collidingStack(ForcedCollision<Integer> collision) {
    var stack = new EliminationStack<Integer>(1, WAIT.toNanos(), collision);
    collision.bind(stack);
    return stack;
  }

  /** Starts {@code body} on a thread whose first top CAS is forced to fail. */
  private static ForcedCollision.Task armed(
      ForcedCollision<Integer> collision, String name, Runnable body) {
    return new ForcedCollision.Task(
        name,
        () -> {
          collision.arm();
          body.run();
        });
  }

  @Test
  void rejectsNullHookAndNullValue() {
    assertThrows(NullPointerException.class, () -> new EliminationStack<Integer>(null));
    assertThrows(NullPointerException.class, () -> new EliminationStack<Integer>().push(null));
    assertThrows(
        IllegalArgumentException.class, () -> new EliminationStack<Integer>(1, -1, Hook.NONE));
  }

  @Test
  void behavesAsStackWhenUncontended() {
    var s = new EliminationStack<Integer>();
    assertNull(s.pop());
    for (int i = 1; i <= 3; i++) {
      s.push(i);
    }
    assertEquals(3, s.pop());
    assertEquals(2, s.pop());
    assertEquals(1, s.pop());
    assertNull(s.pop());
    assertEquals(0, s.eliminatedOps());
    assertEquals(6, s.topOps());
    assertNotNull(new EliminationStack<Integer>(Hook.NONE));
  }

  /** The forced collision: a waiting pop and an arriving push swap and the top never sees them. */
  @Test
  void pushAndPopThatMeetSwapTheItemWithoutTouchingTheTop() {
    var collision = new ForcedCollision<Integer>(-1, Hook.NONE);
    var s = collidingStack(collision);
    s.push(1);
    var popped = new AtomicReference<Integer>();
    var popper = armed(collision, "popper", () -> popped.set(s.pop()));
    assertTrue(collision.awaitWaiting(1, AWAIT), "the pop never waited in the array");
    var pusher = armed(collision, "pusher", () -> s.push(2));
    pusher.await(AWAIT);
    popper.await(AWAIT);
    assertEquals(2, popped.get(), "the pop receives the pushed value");
    assertEquals(2, s.eliminatedOps(), "one pair is two eliminated operations");
    // push(1) plus the two rival pushes went through the top; 2 never did.
    assertEquals(3, s.topOps());
    assertEquals(-1, s.pop());
    assertEquals(-1, s.pop());
    assertEquals(1, s.pop());
    assertNull(s.pop());
  }

  /** The same meeting with the push waiting first and the pop arriving second. */
  @Test
  void waitingPushIsTakenByArrivingPop() {
    var collision = new ForcedCollision<Integer>(-1, Hook.NONE);
    var s = collidingStack(collision);
    s.push(1);
    var pusher = armed(collision, "pusher", () -> s.push(2));
    assertTrue(collision.awaitWaiting(1, AWAIT));
    var popped = new AtomicReference<Integer>();
    var popper = armed(collision, "popper", () -> popped.set(s.pop()));
    popper.await(AWAIT);
    pusher.await(AWAIT);
    assertEquals(2, popped.get());
    assertEquals(2, s.eliminatedOps());
  }

  /** Two pushes that meet gain nothing: both retry the top, both values end up on the stack. */
  @Test
  void twoPushesThatMeetBothFallBackToTheTop() {
    var collision = new ForcedCollision<Integer>(-1, Hook.NONE);
    var s = collidingStack(collision);
    var first = armed(collision, "first", () -> s.push(10));
    assertTrue(collision.awaitWaiting(1, AWAIT));
    var second = armed(collision, "second", () -> s.push(20));
    first.await(AWAIT);
    second.await(AWAIT);
    assertEquals(0, s.eliminatedOps());
    List<Integer> all = new ArrayList<>();
    for (Integer v; (v = s.pop()) != null; ) {
      all.add(v);
    }
    assertEquals(4, all.size(), "two rivals and both pushes");
    assertTrue(all.contains(10) && all.contains(20));
  }

  /** Two pops that meet gain nothing either: both retry and each returns its own item. */
  @Test
  void twoPopsThatMeetBothFallBackToTheTop() {
    var collision = new ForcedCollision<Integer>(-1, Hook.NONE);
    var s = collidingStack(collision);
    s.push(1);
    s.push(2);
    var got1 = new AtomicReference<Integer>();
    var got2 = new AtomicReference<Integer>();
    var first = armed(collision, "first", () -> got1.set(s.pop()));
    assertTrue(collision.awaitWaiting(1, AWAIT));
    var second = armed(collision, "second", () -> got2.set(s.pop()));
    first.await(AWAIT);
    second.await(AWAIT);
    assertEquals(0, s.eliminatedOps());
    assertNotNull(got1.get());
    assertNotNull(got2.get());
    // Rivals are -1 twice, so check the multiset: every value comes out exactly once.
    List<Integer> all = new ArrayList<>(List.of(got1.get(), got2.get()));
    for (Integer v; (v = s.pop()) != null; ) {
      all.add(v);
    }
    java.util.Collections.sort(all);
    assertEquals(List.of(-1, -1, 1, 2), all);
  }

  /**
   * Checks linearizability with the array really in play. A hook holds each thread for a few
   * microseconds between reading the top and its CAS, so CASes fail often and operations visit the
   * array; the test asserts that some pairs were eliminated, so the pair's linearization point is
   * checked and not only the Treiber path.
   */
  @Test
  void isLinearizable() {
    var stacks = new ConcurrentLinkedQueue<EliminationStack<Integer>>();
    LinChecker.stress(
        2_000,
        4,
        5,
        "elimination",
        () -> {
          var s = new EliminationStack<Integer>(1, 200_000, DELAY_BEFORE_CAS);
          stacks.add(s);
          return op -> {
            if (op instanceof Push p) {
              s.push(p.value());
              return null;
            }
            return s.pop();
          };
        },
        r -> r.nextInt(2) == 0 ? new Push(r.nextInt(100)) : new Pop(),
        STACK);
    long eliminated = stacks.stream().mapToLong(EliminationStack::eliminatedOps).sum();
    assertTrue(eliminated > 0, "no operation was eliminated, so the pair's point was not checked");
  }

  @Test
  void conservesItemsUnderContention() {
    int threads = Config.threads();
    int perThread = 5_000;
    var s = new EliminationStack<Integer>(2, 20_000, Hook.NONE);
    var c = new Conservation<Integer>();
    Workers.run(
        threads,
        Duration.ofSeconds(30),
        id -> {
          var random = Config.random("conserve" + id);
          for (int i = 0; i < perThread; i++) {
            int v = id * perThread + i;
            c.in(v);
            s.push(v);
            if (random.nextBoolean()) {
              Integer got = s.pop();
              if (got != null) {
                c.out(got);
              }
            }
          }
        });
    List<Integer> left = new ArrayList<>();
    for (Integer v; (v = s.pop()) != null; ) {
      left.add(v);
    }
    c.check(left);
  }

  /**
   * A thread frozen while it waits in the array (its slot is WAITING, later BUSY) must not stop the
   * others. Every thread is armed so that each operation really visits the array, and the one slot
   * means the others meet the frozen thread's slot.
   */
  @Test
  void othersFinishWhileThreadIsFrozenInsideTheExchanger() {
    var gate = new StallTest.Gate("exchange.waiting", 1);
    var collision = new ForcedCollision<Integer>(-1, gate);
    var s = new EliminationStack<Integer>(1, 20_000, collision);
    collision.bind(s);
    boolean ok =
        StallTest.othersFinish(
            gate,
            1,
            id -> {
              collision.arm();
              s.push(-2);
            },
            3,
            id -> {
              for (int i = 0; i < 300; i++) {
                collision.arm();
                s.push(i);
                collision.arm();
                s.pop();
              }
            },
            Duration.ofSeconds(20));
    assertTrue(ok, "others must finish while one thread is frozen inside the exchanger");
  }
}
