package handbook.ex22_epoch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class EpochStackTest {
  private static final Duration LIMIT = Duration.ofSeconds(30);

  private static <T extends Throwable> void thrown(Class<T> type, Executable body) {
    assertTimeoutPreemptively(
        LIMIT,
        (Executable)
            () -> {
              assertThrows(type, body);
            });
  }

  // ---- sequential behaviour ----

  @Test
  void popsInLastInFirstOutOrderAndReturnsNullWhenEmpty() {
    var stack = new EpochStack(1);
    assertNull(stack.pop(0));
    assertNull(stack.peek(0));
    for (long v = 1; v <= 5; v++) {
      stack.push(0, v);
    }
    assertEquals(5L, stack.peek(0));
    for (long v = 5; v >= 1; v--) {
      assertEquals(v, stack.pop(0));
    }
    assertNull(stack.pop(0));
    assertEquals(-1, stack.domain().pinnedEpoch(0), "pop and peek must unpin when they return");
  }

  @Test
  void poisonCannotBePushed() {
    var stack = new EpochStack(1);
    thrown(IllegalArgumentException.class, () -> stack.push(0, EpochStack.POISON));
    assertNull(stack.pop(0));
  }

  @Test
  void idsOutOfRangeAreRejected() {
    var stack = new EpochStack(2);
    for (int bad : new int[] {-1, 2}) {
      thrown(IllegalArgumentException.class, () -> stack.push(bad, 1));
      thrown(IllegalArgumentException.class, () -> stack.pop(bad));
      thrown(IllegalArgumentException.class, () -> stack.peek(bad));
    }
    assertNull(stack.pop(0), "a rejected push must not have changed the stack");
  }

  @Test
  void recycledNodeHoldsThePoisonMarkerUntilItIsPushedAgain() {
    var stack = new EpochStack(1, 1, 16, Hook.NONE); // batch 1: advance and collect on each pop
    stack.push(0, 1);
    EpochStack.Node first = stack.topNode();
    stack.pop(0); // tag 0
    assertTrue(stack.waiting(first));
    stack.push(0, 2);
    stack.pop(0); // tag 1; the epoch reaches 2 and the first node is recycled
    assertFalse(stack.waiting(first), "the first node should have been recycled");
    assertEquals(EpochStack.POISON, first.value, "a recycled node must hold the marker");
    stack.push(0, 3);
    assertEquals(3L, stack.peek(0));
    assertTrue(stack.topNode() == first, "the recycled node should be reused by the next push");
  }

  @Test
  void nodesAreReallyReused() {
    var stack = new EpochStack(1);
    for (int i = 1; i <= 1_000; i++) {
      stack.push(0, i);
      assertEquals(i, stack.pop(0));
    }
    assertTrue(stack.nodesAllocated() < 40, "allocated " + stack.nodesAllocated());
  }

  @Test
  void singleThreadRetiredListStaysWithinThreeBatches() {
    int batch = 8;
    var stack = new EpochStack(1, batch, 1 << 16, Hook.NONE);
    for (int i = 1; i <= 10_000; i++) {
      stack.push(0, i);
      stack.pop(0);
    }
    assertTrue(
        stack.domain().maxRetired(0) <= 3 * batch,
        "longest list " + stack.domain().maxRetired(0) + ", expected at most " + 3 * batch);
    assertTrue(stack.domain().recycledTotal() > 9_000, "most nodes should be recycled");
    assertEquals(0, stack.domain().dropped());
  }

  // ---- lost CAS races ----

  @Test
  void failedPushCasRetries() {
    var ref = new AtomicReference<EpochStack>();
    var once = new AtomicBoolean();
    Hook hook =
        point -> {
          if (point.equals("stack.beforePushCas") && once.compareAndSet(false, true)) {
            ref.get().push(2, 99); // another thread's push lands between our read and our CAS
          }
        };
    var stack = new EpochStack(3, 8, 64, hook);
    ref.set(stack);
    stack.push(0, 1);
    assertEquals(1L, stack.pop(0), "the lost push must retry and land on top of 99");
    assertEquals(99L, stack.pop(0));
    assertNull(stack.pop(0));
  }

  @Test
  void failedPopCasRetriesAndStaysPinned() {
    var ref = new AtomicReference<EpochStack>();
    var once = new AtomicBoolean();
    Hook hook =
        point -> {
          if (point.equals("stack.beforePopCas") && once.compareAndSet(false, true)) {
            ref.get().push(2, 50); // changes the top under the popper
          }
        };
    var stack = new EpochStack(3, 8, 64, hook);
    ref.set(stack);
    stack.push(1, 5);
    assertEquals(50L, stack.pop(0), "the lost pop must read the new top and return it");
    assertEquals(5L, stack.pop(0));
    assertNull(stack.pop(0));
    assertEquals(-1, stack.domain().pinnedEpoch(0));
  }

  @Test
  void opsUnpinEvenWhenHookThrows() {
    Hook hook =
        point -> {
          if (point.equals("epoch.whilePinned")) {
            throw new IllegalStateException("boom");
          }
        };
    var stack = new EpochStack(1, 8, 64, hook);
    stack.push(0, 1);
    thrown(IllegalStateException.class, () -> stack.pop(0));
    assertEquals(-1, stack.domain().pinnedEpoch(0), "pop left the thread pinned");
    thrown(IllegalStateException.class, () -> stack.peek(0));
    assertEquals(-1, stack.domain().pinnedEpoch(0), "peek left the thread pinned");
  }

  // ---- the pitfall, as a scripted schedule ----

  @Test
  void taggingWithPinnedEpochLetsPeekReadRecycledNode() {
    var out =
        assertTimeoutPreemptively(LIMIT, () -> Schedule.run(BrokenEpochDomain::new, line -> {}));
    assertEquals(2, out.epochWhileFrozen());
    assertEquals(
        1, out.recycledWhilePinned(), "the node should be recycled while the reader is pinned");
    assertEquals(
        EpochStack.POISON, out.victimResult(), "peek should have read the recycled node's marker");
  }

  @Test
  void tagWithFreshEpochMakesSameScheduleSafe() {
    var out = assertTimeoutPreemptively(LIMIT, () -> Schedule.run(EpochDomain::new, line -> {}));
    assertEquals(2, out.epochWhileFrozen());
    assertEquals(0, out.recycledWhilePinned(), "nothing may be recycled under a pinned reader");
    assertEquals(7L, out.victimResult(), "peek must return the value the node held");
    assertEquals(1, out.recycledAfter(), "the node is recycled once the reader unpinned");
  }

  // ---- ABA through the per-thread free lists ----

  /**
   * A popper reads the top node A and the node B under it, then freezes before its CAS. Others pop
   * both and churn with batch 1 and a tiny cap, so nodes are retired and recycled as fast as the
   * domain allows. A is retired while the popper is pinned, so it can never be recycled and never
   * be on top again; the popper's CAS must fail, and it must return the value now on top.
   */
  @Test
  void nodeHeldByFrozenPopperNeverReturnsToTheTop() {
    assertTimeoutPreemptively(
        LIMIT,
        (Executable)
            () -> {
              var gate = new StallTest.Gate("stack.beforePopCas", 1);
              var stack = new EpochStack(3, 1, 4, gate);
              stack.push(1, 1);
              stack.push(1, 2); // A (value 2) on top of B (value 1)
              var result = new AtomicReference<Long>();
              var failure = new AtomicReference<Throwable>();
              Thread popper = Schedule.daemon("popper", () -> result.set(stack.pop(0)), failure);
              popper.start();
              try {
                assertTrue(Schedule.awaitFrozen(gate), "the popper never reached its CAS");
                EpochStack.Node a = stack.topNode();
                assertEquals(2L, stack.pop(1));
                assertEquals(1L, stack.pop(1));
                for (int i = 0; i < 2_000; i++) {
                  stack.push(1, 100 + i);
                  assertFalse(stack.topNode() == a, "A came back to the top (round " + i + ")");
                  stack.push(2, 10_000 + i);
                  assertFalse(stack.topNode() == a, "A came back to the top (round " + i + ")");
                  stack.pop(2);
                  stack.pop(1);
                  stack.domain().tryAdvance(1);
                  stack.domain().collect(1);
                  stack.domain().collect(2);
                }
                stack.push(1, 7);
                stack.push(1, 8);
              } finally {
                gate.release();
              }
              Schedule.join(popper, "popper");
              assertNull(failure.get());
              assertEquals(8L, result.get(), "the stale CAS must fail and the popper retry");
              assertEquals(7L, stack.pop(1));
              assertNull(stack.pop(1));
            });
  }

  // ---- a reader frozen while pinned ----

  /** Starts {@code peek(0)} on a daemon thread and waits until it is frozen while pinned. */
  private static Thread freezeReader(EpochStack stack, StallTest.Gate gate, AtomicReference<?> f) {
    @SuppressWarnings("unchecked")
    var failure = (AtomicReference<Throwable>) f;
    Thread reader = Schedule.daemon("reader", () -> stack.peek(0), failure);
    reader.start();
    if (!Schedule.awaitFrozen(gate)) {
      gate.release(); // nobody else will: the callers' try blocks start after this returns
      throw new AssertionError("the reader never froze while pinned");
    }
    return reader;
  }

  @Test
  void theHeldNodeIsNotRecycledWhileTheReaderIsPinnedAndIsOnceItLetsGo() {
    assertTimeoutPreemptively(
        LIMIT,
        (Executable)
            () -> {
              var gate = new StallTest.Gate("epoch.whilePinned", 1);
              var stack = new EpochStack(3, 2, 1_000, gate);
              stack.push(1, 777);
              EpochStack.Node held = stack.topNode();
              var failure = new AtomicReference<Throwable>();
              Thread reader = freezeReader(stack, gate, failure);
              try {
                assertEquals(777L, stack.pop(1)); // unlinked from under the reader
                for (int i = 0; i < 200; i++) {
                  stack.push(1, i + 1);
                  stack.pop(1);
                }
                assertEquals(777L, held.value, "the held node was overwritten while pinned");
                assertTrue(stack.waiting(held), "the held node should still be waiting");
                assertEquals(0, stack.domain().recycledTotal());
              } finally {
                gate.release();
              }
              Schedule.join(reader, "reader");
              assertNull(failure.get());
              stack.domain().tryAdvance(1);
              stack.domain().tryAdvance(1);
              stack.domain().collect(1);
              assertFalse(stack.waiting(held), "the node should be recycled after the reader left");
              assertEquals(EpochStack.POISON, held.value);
            });
  }

  /**
   * The weakness of epochs. One reader stays pinned and the others keep pushing and popping: they
   * all finish (the stack is still lock-free), but nothing is recycled, the retired count grows
   * with every pop, and every node is freshly allocated. Hazard pointers (example 21) would have
   * kept the retired count at no more than {@code 2H} per thread here.
   */
  @Test
  void frozenReaderStopsAllRecyclingAndRetiredCountGrows() {
    assertTimeoutPreemptively(
        LIMIT,
        (Executable)
            () -> {
              int threads = Math.max(Config.threads(), 3);
              int others = threads - 1;
              int phase = 500;
              var gate = new StallTest.Gate("epoch.whilePinned", 1);
              var stack = new EpochStack(threads, 8, 4_096, gate);
              stack.push(1, 777);
              var failure = new AtomicReference<Throwable>();
              Thread reader = freezeReader(stack, gate, failure);
              var domain = stack.domain();
              try {
                Workers.run(others, Duration.ofSeconds(10), id -> cycle(stack, id + 1, phase));
                long first = domain.retiredTotal();
                assertEquals((long) others * phase, first, "every popped node should be waiting");
                assertEquals(0, domain.recycledTotal(), "nothing may be recycled: reader pinned");
                Workers.run(others, Duration.ofSeconds(10), id -> cycle(stack, id + 1, phase));
                assertEquals(
                    2L * others * phase, domain.retiredTotal(), "the count must keep growing");
                assertEquals(0, domain.recycledTotal());
                assertTrue(
                    domain.epoch() <= domain.pinnedEpoch(0) + 1, "the epoch passed a reader");
                assertTrue(
                    stack.nodesAllocated() > 2 * others * phase, "no node can have been reused");
              } finally {
                gate.release();
              }
              Schedule.join(reader, "reader");
              assertNull(failure.get());
              // Recycling resumes: ordinary work now frees the backlog.
              Workers.run(others, Duration.ofSeconds(10), id -> cycle(stack, id + 1, 200));
              assertTrue(domain.recycledTotal() > 0, "recycling did not resume after the unpin");
              domain.tryAdvance(0);
              domain.tryAdvance(0);
              domain.tryAdvance(0);
              for (int t = 0; t < threads; t++) {
                domain.collect(t); // every worker has finished
              }
              assertEquals(0, domain.retiredTotal());
              assertEquals(
                  (long) others * (2 * phase + 200), domain.recycledTotal() + domain.dropped());
            });
  }

  /** With the list cap, the growth stops at the cap: the rest goes to the garbage collector. */
  @Test
  void retiredListCapBoundsMemoryOfFrozenReader() {
    assertTimeoutPreemptively(
        LIMIT,
        (Executable)
            () -> {
              int limit = 8;
              int perThread = 100;
              var gate = new StallTest.Gate("epoch.whilePinned", 1);
              var stack = new EpochStack(3, 4, limit, gate);
              stack.push(1, 777);
              var failure = new AtomicReference<Throwable>();
              Thread reader = freezeReader(stack, gate, failure);
              var domain = stack.domain();
              try {
                Workers.run(2, Duration.ofSeconds(10), id -> cycle(stack, id + 1, perThread));
                assertEquals(0, domain.recycledTotal());
                assertTrue(domain.retiredTotal() <= 3L * limit, "the cap was exceeded");
                for (int t = 0; t < 3; t++) {
                  assertTrue(domain.maxRetired(t) <= limit, "thread " + t + " passed the cap");
                }
                assertEquals(
                    2L * perThread,
                    domain.retiredTotal() + domain.dropped(),
                    "every popped node is either waiting or dropped");
                assertTrue(domain.dropped() > 0, "the cap should have been reached");
              } finally {
                gate.release();
              }
              Schedule.join(reader, "reader");
              assertNull(failure.get());
            });
  }

  private static void cycle(EpochStack stack, int me, int times) {
    for (int i = 0; i < times; i++) {
      stack.push(me, (long) me * 1_000_000 + i + 1);
      Long v = stack.pop(me);
      if (v == null || v == EpochStack.POISON) {
        throw new AssertionError("pop returned " + v);
      }
    }
  }

  // ---- concurrent invariants ----

  /**
   * Distinct values pushed, popped at random, peeked at while others recycle. No pop or peek may
   * return the poison marker, the value sum is conserved, and nodes are reused.
   */
  @Test
  void valuesAreConservedAndPoisonNeverEscapes() {
    int threads = Config.threads();
    int perThread = 20_000;
    var stack = new EpochStack(threads);
    var conservation = new Conservation<Long>();
    AtomicInteger poisoned = new AtomicInteger();
    long[] poppedSum = new long[threads];
    Workers.run(
        threads,
        LIMIT,
        id -> {
          var random = Config.random("epoch" + id);
          for (int i = 0; i < perThread; i++) {
            long value = (long) id * perThread + i + 1;
            conservation.in(value);
            stack.push(id, value);
            if (random.nextInt(4) == 0) {
              Long peeked = stack.peek(id);
              if (peeked != null && peeked == EpochStack.POISON) {
                poisoned.incrementAndGet();
              }
            }
            if (random.nextBoolean()) {
              Long got = stack.pop(id);
              if (got == null || got == EpochStack.POISON) {
                poisoned.incrementAndGet();
              } else {
                conservation.out(got);
                poppedSum[id] += got;
              }
            }
          }
        });
    assertEquals(0, poisoned.get(), "a pop or peek returned the poison marker or null");
    List<Long> left = new ArrayList<>();
    long leftSum = 0;
    for (Long v; (v = stack.pop(0)) != null; ) {
      left.add(v);
      leftSum += v;
    }
    conservation.check(left);
    long total = 0;
    for (long s : poppedSum) {
      total += s;
    }
    long n = (long) threads * perThread;
    // The pushed values are 1..n in blocks, so the sum is n(n+1)/2.
    assertEquals(n * (n + 1) / 2, total + leftSum, "value sums differ");
    assertTrue(stack.nodesAllocated() < n, "nodes were not reused");
    assertTrue(stack.domain().recycledTotal() > 0, "nothing was recycled");
  }

  // ---- linearizability ----

  record Push(long value) {}

  record Pop() {}

  record Peek() {}

  private static final LinChecker.Model<List<Long>> STACK =
      new LinChecker.Model<>() {
        @Override
        public List<Long> init() {
          return List.of();
        }

        @Override
        public Optional<List<Long>> step(List<Long> state, Object op, Object result) {
          if (op instanceof Push p) {
            List<Long> next = new ArrayList<>();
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

  @Test
  void historiesAreLinearizable() {
    LinChecker.stress(
        2_000,
        4,
        5,
        "epoch stack",
        () -> {
          var stack = new EpochStack(4);
          // stress hands the structure only the operation, so give each thread its id here
          var next = new AtomicInteger();
          var ids = ThreadLocal.withInitial(next::getAndIncrement);
          return op -> {
            int me = ids.get();
            assertTrue(me < 4, "more threads than ids: " + me);
            if (op instanceof Push p) {
              stack.push(me, p.value());
              return null;
            }
            return op instanceof Peek ? stack.peek(me) : stack.pop(me);
          };
        },
        r ->
            switch (r.nextInt(3)) {
              case 0 -> new Push(1 + r.nextInt(100));
              case 1 -> new Pop();
              default -> new Peek();
            },
        STACK);
  }
}
