package handbook.ex04_snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import handbook.common.structures.AtomicSnapshot.Scan;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Tests the obstruction-free snapshot: its scan retries as long as writes keep landing. */
class SimpleSnapshotTest {
  private static final Duration LIMIT = Duration.ofSeconds(10);

  @Test
  void sequentialUpdatesAreVisible() {
    SimpleSnapshot<String> s = new SimpleSnapshot<>(3, "x");
    assertEquals(List.of("x", "x", "x"), s.scan());
    s.update(2, "z");
    s.update(0, "a");
    assertEquals(List.of("a", "x", "z"), s.scan());
    assertEquals(2, s.scanCounted().collects(), "a quiet scan is two identical collects");
  }

  @Test
  void constructorAndArgumentsAreValidated() {
    assertThrows(IllegalArgumentException.class, () -> new SimpleSnapshot<>(0, 1));
    assertThrows(NullPointerException.class, () -> new SimpleSnapshot<Integer>(1, null));
    assertThrows(NullPointerException.class, () -> new SimpleSnapshot<>(1, 0, null));
    SimpleSnapshot<Integer> s = new SimpleSnapshot<>(1, 0);
    assertThrows(NullPointerException.class, () -> s.update(0, null));
  }

  /**
   * A writer changes a slot after every collect for {@code rounds} rounds. The scan cannot return
   * while that goes on: it needs exactly {@code rounds + 2} collects (one per disturbed round, then
   * one more, then a clean pair). It returns the moment the writer stops: obstruction-free, and not
   * better.
   */
  @Test
  void scanRetriesForAsLongAsWritesKeepLanding() {
    int rounds = 500;
    SimpleSnapshot<Integer>[] box = box();
    AtomicInteger round = new AtomicInteger();
    box[0] =
        new SimpleSnapshot<>(
            3,
            0,
            point -> {
              int r = round.incrementAndGet();
              if (r <= rounds) {
                box[0].update(r % 3, r);
              }
            });
    Scan<Integer> scan = assertTimeoutPreemptively(LIMIT, box[0]::scanCounted);
    assertEquals(rounds + 2, scan.collects());
    assertEquals(List.of(498, 499, 500), scan.values(), "the state after the last write");
  }

  /** A single write between the two collects forces exactly one more collect. */
  @Test
  void oneWriteBetweenCollectsCostsOneExtraCollect() {
    SimpleSnapshot<Integer>[] box = box();
    AtomicInteger calls = new AtomicInteger();
    box[0] =
        new SimpleSnapshot<>(
            2,
            0,
            point -> {
              if (calls.incrementAndGet() == 1) {
                box[0].update(1, 9);
              }
            });
    Scan<Integer> scan = assertTimeoutPreemptively(LIMIT, box[0]::scanCounted);
    assertEquals(3, scan.collects());
    assertEquals(List.of(0, 9), scan.values());
  }

  @SuppressWarnings("unchecked")
  private static SimpleSnapshot<Integer>[] box() {
    return (SimpleSnapshot<Integer>[]) new SimpleSnapshot<?>[1];
  }
}
