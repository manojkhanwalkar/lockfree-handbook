package handbook.ex21_hazard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class HazardStackTest {
  private static final Duration LIMIT = Duration.ofSeconds(30);

  // ---- sequential behaviour ----

  @Test
  void popsInLastInFirstOutOrderAndReturnsNullWhenEmpty() {
    var stack = new HazardStack(1);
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
  }

  @Test
  void poisonCannotBePushed() {
    var stack = new HazardStack(1);
    assertThrows(IllegalArgumentException.class, () -> stack.push(0, HazardStack.POISON));
  }

  @Test
  void recycledNodeHoldsThePoisonMarkerUntilItIsPushedAgain() {
    var stack = new HazardStack(1); // threshold 2
    stack.push(0, 41);
    HazardStack.Node node = stack.topNode();
    stack.pop(0); // retired, list size 1
    assertEquals(41, node.value, "a retired node is untouched until a scan recycles it");
    assertTrue(stack.waiting(node));
    stack.push(0, 42); // allocates: the free list is still empty
    stack.pop(0); // list size 2: scan recycles both
    assertEquals(HazardStack.POISON, node.value, "recycling overwrites the value");
    assertEquals(2, stack.nodesAllocated());
  }

  @Test
  void nodesAreReallyReused() {
    var stack = new HazardStack(1);
    for (long v = 0; v < 10_000; v++) {
      stack.push(0, v);
      assertEquals(v, stack.pop(0));
    }
    // Two nodes cycle between the stack, the retired list and the free list.
    assertTrue(stack.nodesAllocated() <= 3, "allocated " + stack.nodesAllocated());
    assertTrue(stack.domain().recycledTotal() >= 9_990);
  }

  @Test
  void idsOutOfRangeAreRejected() {
    var stack = new HazardStack(2);
    assertThrows(IllegalArgumentException.class, () -> stack.pop(2));
    assertThrows(IllegalArgumentException.class, () -> stack.peek(-1));
  }

  @Test
  void failedPushCasRetries() {
    var stack = new HazardStack[1];
    AtomicInteger attempts = new AtomicInteger();
    AtomicInteger rival = new AtomicInteger();
    Hook hook =
        point -> {
          if (point.equals("stack.beforePushCas")) {
            attempts.incrementAndGet();
            if (rival.compareAndSet(0, 1)) {
              stack[0].push(1, 99); // moves the top under the outer push
            }
          }
        };
    stack[0] = new HazardStack(2, hook);
    stack[0].push(0, 1);
    assertEquals(3, attempts.get(), "outer attempt, rival push, outer retry");
    assertEquals(1L, stack[0].pop(0));
    assertEquals(99L, stack[0].pop(0));
    assertNull(stack[0].pop(0));
  }

  // ---- the pitfall: scripted schedule ----

  /** The broken domain: peek returns the poison marker after the node was recycled under it. */
  @Test
  void publishingWithoutRereadingReadsRecycledNode() {
    var outcome = timed(() -> Schedule.run(BrokenHazardDomain::new, false, line -> {}));
    assertEquals(List.of(6L, 5L, 4L, 3L), outcome.rivalPops());
    assertEquals(4, outcome.recycled(), "the rival's scan should recycle all four nodes");
    assertEquals(
        HazardStack.POISON,
        outcome.victimResult(),
        "use after free: peek on the broken domain should read the poison marker");
    // four rival pops publish once each, the victim once and then trusts it
    assertEquals(5, outcome.publishes());
  }

  /** The same schedule on the correct domain: the re-read notices and the victim retries. */
  @Test
  void rereadingMakesTheSameScheduleSafe() {
    var outcome = timed(() -> Schedule.run(HazardDomain::new, false, line -> {}));
    assertEquals(List.of(6L, 5L, 4L, 3L), outcome.rivalPops());
    assertEquals(4, outcome.recycled());
    assertNotEquals(HazardStack.POISON, outcome.victimResult(), "peek read a recycled node");
    assertEquals(2L, outcome.victimResult());
    assertEquals(6, outcome.publishes(), "four rival pops, then the victim twice: try and retry");
  }

  /**
   * Without ABA, the CAS masks the broken domain in {@code pop}: the victim reads the recycled node
   * (value POISON, next null), but the top has moved on, so its CAS fails and it retries. {@code
   * peek} has no CAS, which is why the main schedule uses it. See the next test for the schedule in
   * which the CAS does not help.
   */
  @Test
  void brokenDomainIsMaskedInPopByTheCasOnlyWhenThereIsNoAba() {
    var outcome = timed(() -> Schedule.run(BrokenHazardDomain::new, true, line -> {}));
    assertEquals(2L, outcome.victimResult(), "the stale CAS fails and pop retries");
  }

  /** What the ABA schedule produced. */
  private record Aba(Long victimResult, boolean nodeBackOnTop, List<Long> left) {}

  private static Hook victimOnly(StallTest.Gate gate) {
    return point -> {
      if (Thread.currentThread().getName().equals("victim")) {
        gate.at(point);
      }
    };
  }

  /**
   * The victim's {@code pop} is frozen before it publishes node A (value 6); the rival pops four
   * values, so its scan recycles A; the victim resumes and is frozen again before its CAS; the
   * rival pushes four values, and the per-thread LIFO free list puts A back on top. The CAS
   * compares only the address, so on the broken domain it succeeds with A's recycled fields.
   */
  private static Aba abaSchedule(HazardStack.DomainFactory factory) {
    var atPublish = new StallTest.Gate("hazard.beforePublish", 1);
    var atCas = new StallTest.Gate("stack.beforePopCas", 1);
    Hook hook =
        point -> {
          victimOnly(atPublish).at(point);
          victimOnly(atCas).at(point);
        };
    var stack = new HazardStack(2, hook, factory);
    for (long v = 1; v <= 6; v++) {
      stack.push(1, v);
    }
    HazardStack.Node a = stack.topNode();
    var result = new AtomicReference<Long>();
    var failure = new AtomicReference<Throwable>();
    Thread victim = Schedule.daemon("victim", () -> result.set(stack.pop(0)), failure);
    try {
      victim.start();
      assertTrue(Schedule.awaitFrozen(atPublish), "the victim never reached beforePublish");
      for (int i = 0; i < 4; i++) {
        stack.pop(1);
      }
      assertEquals(4, stack.domain().recycledTotal(), "the rival's scan should recycle A");
      atPublish.release();
      assertTrue(Schedule.awaitFrozen(atCas), "the victim never reached beforePopCas");
      for (long v = 10; v < 14; v++) {
        stack.push(1, v);
      }
      final boolean backOnTop = stack.topNode() == a;
      atCas.release();
      Schedule.join(victim, "victim");
      assertNull(failure.get(), "the victim failed: " + failure.get());
      List<Long> left = new ArrayList<>();
      for (Long v; (v = stack.pop(1)) != null; ) {
        left.add(v);
      }
      return new Aba(result.get(), backOnTop, left);
    } finally {
      atPublish.release();
      atCas.release();
    }
  }

  /** On the broken domain the recycled node is back on top, so the CAS succeeds: use after free. */
  @Test
  void brokenDomainPopReturnsPoisonAndLosesNodesWhenTheRecycledNodeIsBackOnTop() {
    var out = timed(() -> abaSchedule(BrokenHazardDomain::new));
    assertTrue(out.nodeBackOnTop(), "the schedule should put the recycled node back on top");
    assertEquals(HazardStack.POISON, out.victimResult(), "pop returned the recycled node's value");
    assertEquals(List.of(), out.left(), "the stale next (null) cut the pushed nodes off the stack");
  }

  /** The same schedule on the correct domain: the re-read sees the move and nothing is lost. */
  @Test
  void correctDomainSurvivesTheAbaSchedule() {
    var out = timed(() -> abaSchedule(HazardDomain::new));
    assertEquals(13L, out.victimResult());
    assertEquals(List.of(12L, 11L, 10L, 2L, 1L), out.left());
  }

  /**
   * A reader that releases its slot before it has finished reading is unprotected: freeze it just
   * after {@code protect}, let the rival unlink the node and scan, and check the value is intact.
   */
  @Test
  void peekKeepsItsSlotUntilItHasReadTheValue() {
    var gate = new StallTest.Gate("stack.beforeRead", 1);
    var stack = new HazardStack(2, victimOnly(gate), HazardDomain::new);
    for (long v = 1; v <= 6; v++) {
      stack.push(1, v);
    }
    var result = new AtomicReference<Long>();
    var failure = new AtomicReference<Throwable>();
    Thread victim = Schedule.daemon("victim", () -> result.set(stack.peek(0)), failure);
    try {
      victim.start();
      assertTrue(Schedule.awaitFrozen(gate));
      for (int i = 0; i < 4; i++) {
        stack.pop(1); // the fourth retire scans; the held node must survive it
      }
      assertEquals(3, stack.domain().recycledTotal(), "all but the held node are recycled");
    } finally {
      gate.release();
    }
    Schedule.join(victim, "victim");
    assertNull(failure.get(), "the victim failed: " + failure.get());
    assertEquals(6L, result.get(), "peek read a node recycled under it");
  }

  /** The same for {@code pop}: its slot must outlive the reads of {@code next} and the value. */
  @Test
  void popKeepsItsSlotUntilItHasReadTheNodeAndPopsTheRightValue() {
    var gate = new StallTest.Gate("stack.beforeRead", 1);
    var stack = new HazardStack(2, victimOnly(gate), HazardDomain::new);
    for (long v = 1; v <= 6; v++) {
      stack.push(1, v);
    }
    var result = new AtomicReference<Long>();
    var failure = new AtomicReference<Throwable>();
    Thread victim = Schedule.daemon("victim", () -> result.set(stack.pop(0)), failure);
    try {
      victim.start();
      assertTrue(Schedule.awaitFrozen(gate));
      // The rival pops four times, so it scans while the victim holds the top node A. The
      // victim retries after its CAS fails; the proof is that the scan kept A (3 recycled, not 4).
      for (int i = 0; i < 4; i++) {
        stack.pop(1);
      }
      assertEquals(3, stack.domain().recycledTotal());
    } finally {
      gate.release();
    }
    Schedule.join(victim, "victim");
    assertNull(failure.get(), "the victim failed: " + failure.get());
    assertEquals(2L, result.get());
  }

  private static <T> T timed(java.util.function.Supplier<T> body) {
    return assertTimeoutPreemptively(LIMIT, body::get);
  }

  // ---- a frozen reader ----

  /**
   * A reader frozen right after it protected a node must not stop the others: they recycle every
   * node but the held one. {@code StallTest} runs the reader as the victim and the others on the
   * workload; the held node itself is checked in the next test.
   */
  @Test
  void frozenReaderDoesNotStopTheOthers() {
    int others = 3;
    var gate = new StallTest.Gate("hazard.afterProtect", 1);
    var stack = new HazardStack(others + 1, gate);
    stack.push(1, 777);
    boolean finished =
        StallTest.othersFinish(
            gate,
            1,
            id -> stack.pop(0),
            others,
            id -> {
              for (int i = 0; i < 5_000; i++) {
                stack.push(id, i);
                Long v = stack.pop(id);
                assertTrue(v == null || v != HazardStack.POISON, "a pop returned the poison");
              }
            },
            Duration.ofSeconds(20));
    assertTrue(finished, "the others did not finish while a reader was frozen holding a node");
    assertTrue(stack.domain().recycledTotal() > 10_000, "recycling stopped");
  }

  @Test
  void theHeldNodeIsNotRecycledAndThenIsOnceTheReaderLetsGo() {
    int threads = 4;
    var gate = new StallTest.Gate("hazard.afterProtect", 1);
    var stack = new HazardStack(threads, gate);
    stack.push(1, 777);
    HazardStack.Node held = stack.topNode();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread reader = Schedule.daemon("reader", () -> stack.pop(0), failure);
    try {
      reader.start();
      assertTrue(Schedule.awaitFrozen(gate), "the reader never froze");
      // Thread 1 unlinks the node the reader holds. Run it on a helper with a timeout: a stack
      // that locked across the frozen reader would block it, and that must fail by name.
      var popped = new AtomicReference<Long>();
      var unlinkFailure = new AtomicReference<Throwable>();
      Thread unlinker = Schedule.daemon("unlinker", () -> popped.set(stack.pop(1)), unlinkFailure);
      unlinker.start();
      Schedule.join(unlinker, "unlinker");
      assertNull(unlinkFailure.get(), "the unlinker failed: " + unlinkFailure.get());
      assertEquals(777L, popped.get(), "thread 1 should unlink the node the reader holds");
      assertTrue(stack.waiting(held));
      Workers.run(
          threads - 1,
          Duration.ofSeconds(20),
          id -> {
            for (int i = 0; i < 5_000; i++) {
              stack.push(id + 1, i);
              stack.pop(id + 1);
            }
          });
      assertEquals(777, held.value, "the held node was overwritten while it was published");
      assertTrue(stack.waiting(held), "the held node left the retired list while published");
      assertTrue(stack.domain().retiredTotal() <= (long) threads * stack.domain().scanThreshold());
    } finally {
      gate.release();
    }
    Schedule.join(reader, "reader");
    assertNull(failure.get(), "the reader failed: " + failure.get());
    for (int i = 0; i <= stack.domain().scanThreshold(); i++) {
      stack.push(1, i);
      stack.pop(1);
    }
    assertTrue(!stack.waiting(held), "the node should be recycled after the reader let go");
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
    var stack = new HazardStack(threads);
    var conservation = new Conservation<Long>();
    AtomicInteger poisoned = new AtomicInteger();
    long[] poppedSum = new long[threads];
    Workers.run(
        threads,
        LIMIT,
        id -> {
          var random = Config.random("hazard" + id);
          for (int i = 0; i < perThread; i++) {
            long value = (long) id * perThread + i + 1;
            conservation.in(value);
            stack.push(id, value);
            if (random.nextInt(4) == 0) {
              Long peeked = stack.peek(id);
              if (peeked != null && peeked == HazardStack.POISON) {
                poisoned.incrementAndGet();
              }
            }
            if (random.nextBoolean()) {
              Long got = stack.pop(id);
              if (got == null || got == HazardStack.POISON) {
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
  }

  /**
   * The memory bound under load: every thread's retired list stays within {@code 2H}, and the total
   * waiting never exceeds {@code threads * 2H}. {@code maxRetired} is the high-water mark recorded
   * at every retire, so the bound holds at every instant, not just at the end.
   */
  @Test
  void retiredListsStayWithinTheBoundUnderLoad() {
    int threads = Config.threads();
    var stack = new HazardStack(threads);
    Workers.run(
        threads,
        LIMIT,
        id -> {
          for (int i = 0; i < 30_000; i++) {
            stack.push(id, i);
            stack.pop(id);
          }
        });
    int bound = stack.domain().scanThreshold();
    assertEquals(2 * threads, bound);
    for (int t = 0; t < threads; t++) {
      assertTrue(
          stack.domain().maxRetired(t) <= bound,
          "thread " + t + " had " + stack.domain().maxRetired(t) + " retired, bound " + bound);
      assertTrue(stack.domain().scans(t) > 0, "thread " + t + " never scanned");
    }
    assertTrue(stack.domain().retiredTotal() <= (long) threads * bound);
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
        "hazard stack",
        () -> {
          var stack = new HazardStack(4);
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
