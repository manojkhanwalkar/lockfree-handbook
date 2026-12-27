package handbook.ex22_epoch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Hook;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Deterministic, single-threaded tests of the epoch rules: every step is a call by the test. */
class EpochDomainTest {
  private static final Duration LIMIT = Duration.ofSeconds(30);

  /** A domain of plain objects that records what it recycles. */
  private static final class Fixture {
    final List<Object> recycled = new ArrayList<>();
    final EpochDomain<Object> domain;

    Fixture(int threads, int batch, int limit) {
      this(threads, batch, limit, Hook.NONE, EpochDomain::new);
    }

    Fixture(int threads, int batch, int limit, Hook hook, Factory factory) {
      domain = factory.create(threads, batch, limit, (me, node) -> recycled.add(node), hook);
    }
  }

  @FunctionalInterface
  private interface Factory {
    EpochDomain<Object> create(
        int threads, int batch, int limit, EpochDomain.Recycler<Object> recycler, Hook hook);
  }

  private static <T extends Throwable> void thrown(Class<T> type, Executable body) {
    assertTimeoutPreemptively(
        LIMIT,
        (Executable)
            () -> {
              assertThrows(type, body);
            });
  }

  @Test
  void constructorRejectsBadArguments() {
    EpochDomain.Recycler<Object> r = (me, node) -> {};
    thrown(IllegalArgumentException.class, () -> new EpochDomain<>(0, 1, 1, r, Hook.NONE));
    thrown(IllegalArgumentException.class, () -> new EpochDomain<>(1, 0, 1, r, Hook.NONE));
    thrown(IllegalArgumentException.class, () -> new EpochDomain<>(1, 4, 3, r, Hook.NONE));
    thrown(NullPointerException.class, () -> new EpochDomain<>(1, 1, 1, null, Hook.NONE));
    thrown(NullPointerException.class, () -> new EpochDomain<>(1, 1, 1, r, null));
  }

  @Test
  void pinCopiesTheGlobalEpochAndUnpinClearsIt() {
    var f = new Fixture(2, 100, 100);
    assertEquals(-1, f.domain.pinnedEpoch(0));
    f.domain.pin(0);
    assertEquals(0, f.domain.pinnedEpoch(0), "pin must record the global epoch");
    assertEquals(-1, f.domain.pinnedEpoch(1), "another thread's cell must not change");
    f.domain.unpin(0);
    assertEquals(-1, f.domain.pinnedEpoch(0));
    f.domain.tryAdvance(0);
    f.domain.pin(1);
    assertEquals(1, f.domain.pinnedEpoch(1), "pin must record the current epoch, not 0");
  }

  @Test
  void pinningTwiceOrUnpinningUnpinnedIsRejected() {
    var f = new Fixture(1, 100, 100);
    thrown(IllegalStateException.class, () -> f.domain.unpin(0));
    f.domain.pin(0);
    thrown(IllegalStateException.class, () -> f.domain.pin(0));
    f.domain.unpin(0);
  }

  @Test
  void everyMethodThatTakesAnIdRejectsOutOfRangeIds() {
    var f = new Fixture(2, 100, 100);
    for (int bad : new int[] {-1, 2}) {
      thrown(IllegalArgumentException.class, () -> f.domain.pin(bad));
      thrown(IllegalArgumentException.class, () -> f.domain.unpin(bad));
      thrown(IllegalArgumentException.class, () -> f.domain.retire(bad, new Object()));
      thrown(IllegalArgumentException.class, () -> f.domain.tryAdvance(bad));
      thrown(IllegalArgumentException.class, () -> f.domain.collect(bad));
      thrown(IllegalArgumentException.class, () -> f.domain.retired(bad));
      thrown(IllegalArgumentException.class, () -> f.domain.maxRetired(bad));
      thrown(IllegalArgumentException.class, () -> f.domain.pinnedEpoch(bad));
    }
    assertEquals(2, f.domain.threads());
  }

  @Test
  void retireRejectsNull() {
    var f = new Fixture(1, 100, 100);
    thrown(NullPointerException.class, () -> f.domain.retire(0, null));
  }

  @Test
  void epochAdvancesOnlyWhenEveryPinnedThreadHasTheCurrentOne() {
    var f = new Fixture(3, 100, 100);
    f.domain.pin(0); // pinned at 0
    assertEquals(1, f.domain.tryAdvance(2), "thread 0 is at the current epoch: advance");
    f.domain.pin(1); // pinned at 1
    assertEquals(1, f.domain.tryAdvance(2), "thread 0 is still at 0: no advance");
    assertEquals(1, f.domain.tryAdvance(1), "and still not");
    f.domain.unpin(0);
    assertEquals(2, f.domain.tryAdvance(2), "only thread 1 is pinned and it is at 1: advance");
    assertEquals(2, f.domain.epoch());
  }

  @Test
  void lostAdvanceRaceReturnsNewerEpochAndNeverMovesItBack() {
    var domainRef = new AtomicReference<EpochDomain<Object>>();
    var raced = new AtomicBoolean();
    Hook hook =
        point -> {
          if (point.equals("epoch.beforeAdvance") && raced.compareAndSet(false, true)) {
            // other threads advance twice from the same epoch before this call's CAS
            domainRef.get().tryAdvance(1);
            domainRef.get().tryAdvance(1);
          }
        };
    var f = new Fixture(2, 100, 100, hook, EpochDomain::new);
    domainRef.set(f.domain);
    assertEquals(2, f.domain.tryAdvance(0), "the CAS lost, so the epoch is the others' 2, not 1");
    assertEquals(2, f.domain.epoch(), "a lost advance must not move the epoch back");
  }

  @Test
  void nodeIsRecycledOnlyWhenTheEpochIsTwoAheadOfItsTag() {
    var f = new Fixture(1, 100, 100);
    Object node = new Object();
    f.domain.retire(0, node); // tag 0
    f.domain.collect(0);
    assertTrue(f.recycled.isEmpty(), "epoch 0 is not 2 ahead of tag 0");
    f.domain.tryAdvance(0);
    f.domain.collect(0);
    assertTrue(f.recycled.isEmpty(), "epoch 1 is not 2 ahead of tag 0");
    assertTrue(f.domain.holds(node));
    f.domain.tryAdvance(0);
    f.domain.collect(0);
    assertEquals(List.of(node), f.recycled, "epoch 2 is 2 ahead of tag 0");
    assertFalse(f.domain.holds(node));
    assertEquals(0, f.domain.retired(0));
    assertEquals(1, f.domain.recycledTotal());
  }

  @Test
  void collectStopsAtTheFirstNodeThatIsNotOldEnough() {
    var f = new Fixture(1, 100, 100);
    Object a = new Object();
    Object b = new Object();
    Object c = new Object();
    f.domain.retire(0, a); // tag 0
    f.domain.tryAdvance(0);
    f.domain.retire(0, b); // tag 1
    f.domain.tryAdvance(0);
    f.domain.retire(0, c); // tag 2
    f.domain.tryAdvance(0); // epoch 3
    f.domain.collect(0);
    assertEquals(List.of(a, b), f.recycled, "tags 0 and 1 are 2 behind epoch 3, tag 2 is not");
    assertEquals(1, f.domain.retired(0));
    assertTrue(f.domain.holds(c));
  }

  /**
   * The pitfall, with no threads: the rival is pinned at 0 while the epoch is 1 and a reader is
   * pinned at 1. Returns whether the node the rival retired was recycled while the reader was still
   * pinned.
   */
  private static boolean recycledWhileReaderPinned(Factory factory) {
    var f = new Fixture(3, 100, 100, Hook.NONE, factory);
    var domain = f.domain;
    domain.pin(1); // the rival pins at epoch 0
    assertEquals(1, domain.tryAdvance(2)); // the rival is at 0 == the epoch: the epoch moves on
    domain.pin(0); // the reader pins at epoch 1 and may now hold the node
    Object node = new Object();
    domain.retire(1, node); // the rival unlinked it: fresh tag is 1, pinned tag would be 0
    domain.unpin(1);
    assertEquals(2, domain.tryAdvance(2)); // the only pinned thread, the reader, is at 1
    domain.collect(1);
    final boolean early = f.recycled.contains(node);
    domain.unpin(0);
    domain.tryAdvance(2);
    domain.collect(1);
    assertTrue(f.recycled.contains(node), "the node must be recycled once the reader let go");
    return early;
  }

  @Test
  void freshTagKeepsNodeUntilReaderUnpins() {
    assertFalse(
        recycledWhileReaderPinned(EpochDomain::new),
        "the node was recycled while a reader pinned after its tag epoch may still use it");
  }

  @Test
  void taggingWithThePinnedEpochRecyclesTooEarly() {
    assertTrue(
        recycledWhileReaderPinned(BrokenEpochDomain::new),
        "the broken domain should recycle one epoch too early");
  }

  @Test
  void brokenDomainFallsBackToTheGlobalEpochWhenNotPinned() {
    var f = new Fixture(1, 100, 100, Hook.NONE, BrokenEpochDomain::new);
    f.domain.tryAdvance(0);
    Object node = new Object();
    f.domain.retire(0, node); // not pinned: tag is the epoch, 1
    f.domain.tryAdvance(0);
    f.domain.collect(0);
    assertTrue(f.recycled.isEmpty(), "tag 1 needs epoch 3");
    f.domain.tryAdvance(0);
    f.domain.collect(0);
    assertEquals(List.of(node), f.recycled);
  }

  @Test
  void batchOfRetiresTriesToAdvanceAndCollect() {
    var f = new Fixture(1, 2, 100);
    f.domain.retire(0, new Object()); // 1 of 2
    assertEquals(0, f.domain.epoch());
    f.domain.retire(0, new Object()); // 2 of 2: advance to 1
    assertEquals(1, f.domain.epoch());
    f.domain.retire(0, new Object());
    f.domain.retire(0, new Object()); // advance to 2, collect: the two tagged 0 are recycled
    assertEquals(2, f.domain.epoch());
    assertEquals(2, f.recycled.size());
    assertEquals(2, f.domain.retired(0));
    assertEquals(2, f.domain.batch());
  }

  @Test
  void listGrowsPastStartingSizeAndCompactsAfterCollect() {
    var f = new Fixture(1, 64, 64);
    List<Object> first = new ArrayList<>();
    for (int i = 0; i < 16; i++) { // fills the starting array exactly
      Object n = new Object();
      first.add(n);
      f.domain.retire(0, n);
    }
    f.domain.tryAdvance(0);
    f.domain.tryAdvance(0); // epoch 2
    for (int i = 0; i < 16; i++) { // tag 2, grows the array
      f.domain.retire(0, new Object());
    }
    assertEquals(32, f.domain.retired(0));
    f.domain.collect(0); // the 16 with tag 0 go, the 16 with tag 2 stay; head is now 16
    assertEquals(first, f.recycled);
    assertEquals(16, f.domain.retired(0));
    for (int i = 0; i < 16; i++) { // the array is full with head > 0: compact, then append
      f.domain.retire(0, new Object());
    }
    assertEquals(32, f.domain.retired(0));
    assertEquals(0, f.domain.dropped());
    assertEquals(32, f.domain.maxRetired(0));
  }

  @Test
  void fullListDropsNodesForGarbageCollectorAndCountsThem() {
    // Thread 1 stays pinned at epoch 0, so the epoch can reach 1 but never 2.
    var f = new Fixture(2, 4, 8);
    f.domain.pin(1);
    for (int i = 0; i < 20; i++) {
      f.domain.retire(0, new Object());
    }
    assertEquals(1, f.domain.epoch(), "the epoch must not pass a thread pinned at 0 by two");
    assertEquals(0, f.domain.recycledTotal(), "nothing is recycled while a thread is pinned");
    assertEquals(8, f.domain.retired(0), "the list is capped at the limit");
    assertEquals(8, f.domain.maxRetired(0));
    assertEquals(12, f.domain.dropped(), "the other nodes went to the garbage collector");
    assertEquals(8, f.domain.limit());
    f.domain.unpin(1);
    f.domain.tryAdvance(1);
    f.domain.tryAdvance(1);
    f.domain.collect(0);
    assertEquals(0, f.domain.retiredTotal());
    assertEquals(8, f.domain.recycledTotal());
  }
}
