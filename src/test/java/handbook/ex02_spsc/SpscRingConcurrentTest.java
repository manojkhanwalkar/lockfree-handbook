package handbook.ex02_spsc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Backoff;
import handbook.common.Config;
import handbook.common.Conservation;
import handbook.common.History;
import handbook.common.LinChecker;
import handbook.common.Workers;
import handbook.common.structures.SpscRing;
import handbook.common.structures.SpscRing.Ordering;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Concurrent tests for {@link SpscRing}: one producer thread and one consumer thread. */
class SpscRingConcurrentTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(30);

  /**
   * A payload with deliberately non-final fields, set after construction. Final fields get the JLS
   * 17.5 guarantee on their own, which would hide a broken publication; with plain fields only the
   * ring's release/acquire edge makes them visible.
   */
  private static final class Payload {
    int value;
    int inverse;
  }

  private static Payload payload(int v) {
    Payload p = new Payload();
    p.value = v;
    p.inverse = ~v;
    return p;
  }

  /** Capacities 1 to 128 in turn, random item counts: order and totals must always hold. */
  @ParameterizedTest
  @EnumSource(Ordering.class)
  void concurrentTransferKeepsOrderAndLosesNothing(Ordering ordering) {
    for (int run = 0; run < 20; run++) {
      Random random = Config.random(Config.seed(), run);
      int capacity = 1 << (run % 8);
      int items = 20_000 + random.nextInt(30_000);
      String context = ordering + " run " + run + " capacity " + capacity + " items " + items;
      SpscRing<Integer> ring = new SpscRing<>(capacity, ordering);
      Conservation<Integer> conservation = new Conservation<>();
      List<Integer> received = new ArrayList<>(items);
      Workers.run(
          2,
          TIMEOUT,
          id -> {
            if (id == 0) {
              Backoff backoff = new Backoff();
              for (int i = 0; i < items; i++) {
                conservation.in(i);
                while (!ring.offer(i)) {
                  backoff.backoff();
                }
                backoff.reset();
              }
            } else {
              Backoff backoff = new Backoff();
              while (received.size() < items) {
                Integer got = ring.poll();
                if (got == null) {
                  backoff.backoff();
                } else {
                  backoff.reset();
                  conservation.out(got);
                  received.add(got);
                }
              }
            }
          });
      for (int i = 0; i < items; i++) {
        assertEquals(i, received.get(i), "order broken: " + context);
      }
      conservation.check(List.of());
      assertNull(ring.poll(), "ring must end empty: " + context);
    }
  }

  /**
   * The item's plain fields must be fully visible once the item is seen: the publication edge.
   *
   * <p>Honest limit: on x86 (total store order) a release write compiles to a plain store, so
   * weakening it may not make this test fail there; on a weaker machine (ARM) it is likelier to. A
   * pass is evidence, not proof.
   */
  @ParameterizedTest
  @EnumSource(Ordering.class)
  void itemFieldsAreVisibleToTheConsumer(Ordering ordering) {
    int items = 100_000;
    SpscRing<Payload> ring = new SpscRing<>(64, ordering);
    Workers.run(
        2,
        TIMEOUT,
        id -> {
          if (id == 0) {
            Backoff backoff = new Backoff();
            for (int i = 0; i < items; i++) {
              Payload p = payload(i);
              while (!ring.offer(p)) {
                backoff.backoff();
              }
              backoff.reset();
            }
          } else {
            Backoff backoff = new Backoff();
            for (int i = 0; i < items; i++) {
              Payload p;
              while ((p = ring.poll()) == null) {
                backoff.backoff();
              }
              backoff.reset();
              assertEquals(i, p.value);
              assertEquals(~i, p.inverse, "payload fields torn at item " + i);
            }
          }
        });
  }

  private record Offer(int value) {}

  private record Poll() {}

  /** Sequential bounded FIFO of the given capacity; states are immutable lists. */
  private static LinChecker.Model<List<Integer>> queueModel(int capacity) {
    return new LinChecker.Model<>() {
      @Override
      public List<Integer> init() {
        return List.of();
      }

      @Override
      public Optional<List<Integer>> step(List<Integer> state, Object op, Object result) {
        if (op instanceof Offer offer) {
          boolean room = state.size() < capacity;
          if (!Boolean.valueOf(room).equals(result)) {
            return Optional.empty();
          }
          if (!room) {
            return Optional.of(state);
          }
          List<Integer> next = new ArrayList<>(state);
          next.add(offer.value());
          return Optional.of(List.copyOf(next));
        }
        if (state.isEmpty()) {
          return result == null ? Optional.of(state) : Optional.empty();
        }
        if (!state.get(0).equals(result)) {
          return Optional.empty();
        }
        return Optional.of(List.copyOf(state.subList(1, state.size())));
      }
    };
  }

  /**
   * {@code LinChecker.stress} drives every thread with random operations, which breaks the
   * one-producer rule. So the histories are recorded by hand: thread 0 only offers, thread 1 only
   * polls, each call timed through {@link History}, then checked with {@code isLinearizable}.
   */
  @ParameterizedTest
  @EnumSource(Ordering.class)
  void recordedProducerConsumerHistoriesAreLinearizable(Ordering ordering) {
    int capacity = 2;
    LinChecker.Model<List<Integer>> model = queueModel(capacity);
    for (int run = 0; run < 2_000; run++) {
      Random random = Config.random(Config.seed(), run);
      int offers = 1 + random.nextInt(5);
      int polls = 1 + random.nextInt(5);
      SpscRing<Integer> ring = new SpscRing<>(capacity, ordering);
      History history = new History(2);
      Workers.run(
          2,
          TIMEOUT,
          id -> {
            if (id == 0) {
              for (int i = 0; i < offers; i++) {
                int v = i;
                history.record(0, new Offer(v), () -> ring.offer(v));
              }
            } else {
              for (int i = 0; i < polls; i++) {
                history.record(1, new Poll(), ring::poll);
              }
            }
          });
      assertTrue(
          LinChecker.isLinearizable(history.calls(), model),
          ordering + " run " + run + " not linearizable: " + history.calls());
    }
  }

  /**
   * Store buffering, the one thing {@code VOLATILE} adds: with one item in a ring of two, two
   * offers race two polls. If the second offer is refused, the first item was still inside, so the
   * second poll must find the first offer's item. {@code ACQUIRE_RELEASE} breaks this now and then,
   * and nothing is asserted about it: whether it shows depends on the hardware.
   */
  @Test
  void fullAndEmptyNeverContradictEachOtherWithVolatile() {
    int rings = 1_000;
    for (int batch = 0; batch < 200; batch++) {
      List<SpscRing<Integer>> fresh = new ArrayList<>();
      for (int i = 0; i < rings; i++) {
        SpscRing<Integer> ring = new SpscRing<>(2, Ordering.VOLATILE);
        ring.offer(0);
        fresh.add(ring);
      }
      boolean[] secondOfferRefused = new boolean[rings];
      boolean[] secondPollEmpty = new boolean[rings];
      Workers.run(
          2,
          TIMEOUT,
          id -> {
            // No History here: its shared clock would itself order the calls and hide the effect.
            for (int i = 0; i < rings; i++) {
              SpscRing<Integer> ring = fresh.get(i);
              if (id == 0) {
                boolean first = ring.offer(1);
                secondOfferRefused[i] = first && !ring.offer(2);
              } else {
                Integer first = ring.poll();
                secondPollEmpty[i] = first != null && ring.poll() == null;
              }
            }
          });
      for (int i = 0; i < rings; i++) {
        assertFalse(secondOfferRefused[i] && secondPollEmpty[i], "both full and empty, ring " + i);
      }
    }
  }
}
