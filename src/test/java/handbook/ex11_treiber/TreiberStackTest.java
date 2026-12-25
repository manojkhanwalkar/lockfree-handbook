package handbook.ex11_treiber;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class TreiberStackTest {
  record Push(int value) {}

  record Pop() {}

  record Peek() {}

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
          if (op instanceof Peek || state.isEmpty()) {
            return Optional.of(state);
          }
          return Optional.of(List.copyOf(state.subList(1, state.size())));
        }
      };

  /** Builds a stack whose hook runs {@code action} on the first hook call only. */
  private static TreiberStack<Integer> stackWithOneInterference(
      AtomicInteger calls, Consumer<TreiberStack<Integer>> action) {
    @SuppressWarnings("unchecked")
    TreiberStack<Integer>[] self = new TreiberStack[1];
    Hook hook =
        point -> {
          if (calls.incrementAndGet() == 1) {
            action.accept(self[0]);
          }
        };
    self[0] = new TreiberStack<>(hook);
    return self[0];
  }

  @Test
  void nullHookIsRejectedAtConstruction() {
    assertThrows(NullPointerException.class, () -> new TreiberStack<Integer>(null));
  }

  @Test
  void popsInReverseOrderOfPushes() {
    TreiberStack<Integer> s = new TreiberStack<>();
    for (int i = 1; i <= 3; i++) {
      s.push(i);
    }
    assertEquals(3, s.pop());
    assertEquals(2, s.pop());
    assertEquals(1, s.pop());
  }

  @Test
  void emptyPopAndPeekReturnNull() {
    TreiberStack<String> s = new TreiberStack<>();
    assertNull(s.pop());
    assertNull(s.peek());
  }

  @Test
  void peekDoesNotRemove() {
    TreiberStack<String> s = new TreiberStack<>();
    s.push("a");
    s.push("b");
    assertEquals("b", s.peek());
    assertEquals("b", s.peek());
    assertEquals("b", s.pop());
    assertEquals("a", s.peek());
  }

  @Test
  void rejectsNull() {
    assertThrows(NullPointerException.class, () -> new TreiberStack<String>().push(null));
  }

  /** A rival push between a push's read and its CAS makes the CAS fail; the push must retry. */
  @Test
  void pushRetriesAfterRivalPush() {
    AtomicInteger calls = new AtomicInteger();
    TreiberStack<Integer> s = stackWithOneInterference(calls, st -> st.push(99));
    s.push(1);
    assertEquals(3, calls.get(), "outer attempt, rival push, outer retry");
    assertEquals(1, s.pop());
    assertEquals(99, s.pop());
    assertNull(s.pop());
  }

  /** A rival pop between a pop's read and its CAS makes the CAS fail; the pop must retry. */
  @Test
  void popRetriesAfterRivalPop() {
    AtomicInteger calls = new AtomicInteger();
    // The rival removes the node that the outer pop already read (value 2).
    TreiberStack<Integer> s = stackWithOneInterference(calls, st -> assertEquals(2, st.pop()));
    calls.set(-100); // disarm the hook while setting up
    s.push(1);
    s.push(2);
    calls.set(0); // arm it: the next hook call is the outer pop's
    assertEquals(1, s.pop(), "the retry must return the next value, not the one the rival took");
    assertNull(s.pop());
  }

  /** The retry on an emptied stack returns null instead of resurrecting the removed node. */
  @Test
  void popRetryCanFindEmptyStack() {
    AtomicInteger calls = new AtomicInteger();
    TreiberStack<Integer> s = stackWithOneInterference(calls, TreiberStack::pop);
    calls.set(-100);
    s.push(7);
    calls.set(0);
    assertNull(s.pop());
  }

  @Test
  void isLinearizable() {
    LinChecker.stress(
        2_000,
        4,
        5,
        "treiber",
        () -> {
          var s = new TreiberStack<Integer>();
          return op -> {
            if (op instanceof Push p) {
              s.push(p.value());
              return null;
            }
            return op instanceof Peek ? s.peek() : s.pop();
          };
        },
        r -> {
          int k = r.nextInt(5);
          return k < 2 ? new Push(r.nextInt(100)) : k < 4 ? new Pop() : new Peek();
        },
        STACK);
  }

  @Test
  void conservesItemsUnderContention() {
    int threads = Config.threads();
    int perThread = 5_000;
    TreiberStack<Integer> s = new TreiberStack<>();
    Conservation<Integer> c = new Conservation<>();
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

  /** Per-thread order: the values one thread pushed come out in reverse order of pushing. */
  @Test
  void eachPushersValuesPopInReverseOrder() {
    int threads = Config.threads();
    TreiberStack<Integer> s = new TreiberStack<>();
    Workers.run(
        threads,
        Duration.ofSeconds(30),
        id -> {
          for (int i = 0; i < 2_000; i++) {
            s.push(id * 10_000 + i);
          }
        });
    int[] last = new int[threads];
    Arrays.fill(last, Integer.MAX_VALUE);
    for (Integer v; (v = s.pop()) != null; ) {
      int owner = v / 10_000;
      assertTrue(v % 10_000 < last[owner], "thread " + owner + " values out of order");
      last[owner] = v % 10_000;
    }
  }

  @Test
  void othersFinishWhilePusherIsFrozenBeforeItsCas() {
    var gate = new StallTest.Gate("push.beforeCas", 1);
    var s = new TreiberStack<Integer>(gate);
    boolean ok =
        StallTest.othersFinish(
            gate, 1, id -> s.push(-1), 3, id -> churn(s), Duration.ofSeconds(20));
    assertTrue(ok, "others must finish while one pusher is frozen before its CAS");
  }

  @Test
  void othersFinishWhilePopperIsFrozenBeforeItsCas() {
    var gate = new StallTest.Gate("pop.beforeCas", 1);
    var s = new TreiberStack<Integer>(gate);
    s.push(-1); // the victim needs something to pop so that it reaches the hook
    boolean ok =
        StallTest.othersFinish(gate, 1, id -> s.pop(), 3, id -> churn(s), Duration.ofSeconds(20));
    assertTrue(ok, "others must finish while one popper is frozen before its CAS");
  }

  @Test
  void lastThreadFinishesWhileAllOthersAreFrozen() {
    int victims = 3;
    var gate = new StallTest.Gate("pop.beforeCas", victims);
    var s = new TreiberStack<Integer>(gate);
    for (int i = 0; i < victims; i++) {
      s.push(-1 - i);
    }
    boolean ok =
        StallTest.othersFinish(
            gate, victims, id -> s.pop(), 1, id -> churn(s), Duration.ofSeconds(20));
    assertTrue(ok, "the one running thread must finish while three are frozen");
  }

  /** Pushes and pops 1,000 times; the gate only freezes its first arrivals, so the rest pass. */
  private static void churn(TreiberStack<Integer> s) {
    for (int i = 0; i < 1_000; i++) {
      s.push(i);
      s.pop();
    }
  }

  @Test
  void poppedValuesAreDistinctWhenPoppersRace() {
    TreiberStack<Integer> s = new TreiberStack<>();
    for (int i = 0; i < 10_000; i++) {
      s.push(i);
    }
    ConcurrentLinkedQueue<Integer> got = new ConcurrentLinkedQueue<>();
    Workers.run(
        Config.threads(),
        Duration.ofSeconds(30),
        id -> {
          for (Integer v; (v = s.pop()) != null; ) {
            got.add(v);
          }
        });
    assertEquals(10_000, got.size());
    assertEquals(10_000, new HashSet<>(got).size());
    assertNull(s.pop());
  }
}
