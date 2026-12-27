package handbook.ex25_pipeline;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import handbook.common.Config;
import handbook.common.Hook;
import handbook.common.StallTest;
import handbook.common.Workers;
import handbook.ex25_pipeline.EventPipeline.Event;
import handbook.ex25_pipeline.EventPipeline.Progress;
import handbook.ex25_pipeline.EventPipeline.Shutdown;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Tests of the pipeline's results, its shutdown, its stalls and its contracts. Every wait has a
 * timeout, every gate is released in a {@code finally}, and helper threads are daemons.
 */
class EventPipelineTest {
  private static final Duration LIMIT = Duration.ofSeconds(60);

  /**
   * Feeds {@code events} through {@code producers} threads and returns once the pipeline drained.
   */
  private static void feed(EventPipeline pipeline, int producers, List<Event> events) {
    pipeline.start();
    Workers.run(
        producers,
        Duration.ofSeconds(30),
        id -> {
          // Producer id takes every producers-th event: no shared counter between threads.
          for (int i = id; i < events.size(); i += producers) {
            pipeline.submit(id, events.get(i));
          }
          pipeline.finish(id);
        });
  }

  private static void drained(EventPipeline pipeline) throws InterruptedException {
    assertTrue(pipeline.awaitDrained(Duration.ofSeconds(30)), "the workers did not drain");
  }

  /** The first {@code count} ids at or after {@code from} that {@code worker} handles. */
  private static List<Long> idsFor(EventPipeline pipeline, int worker, int count, long from) {
    List<Long> ids = new ArrayList<>();
    for (long id = from; ids.size() < count; id++) {
      if (pipeline.workerFor(id) == worker) {
        ids.add(id);
      }
    }
    return ids;
  }

  private static Event event(long id) {
    return new Event(id, 0);
  }

  @Test
  void acceptedEventsEqualTheDistinctIds() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var load = new Workload(200_000);
          var pipeline = new EventPipeline(4, 2, Workload.TYPES);
          try {
            List<Event> events = new ArrayList<>();
            for (long i = 0; i < load.events(); i++) {
              events.add(load.eventAt(i));
            }
            feed(pipeline, 4, events);
            drained(pipeline);
            assertEquals(load.distinct(), pipeline.accepted(), "accepted != distinct ids");
            assertEquals(load.distinct(), pipeline.progress().total(), "final snapshot is short");
          } finally {
            pipeline.close();
          }
        });
  }

  @Test
  void countsByTypeMatchTheSequentialRun() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var load = new Workload(100_000);
          var pipeline = new EventPipeline(3, 3, Workload.TYPES);
          try {
            List<Event> events = new ArrayList<>();
            for (long i = 0; i < load.events(); i++) {
              events.add(load.eventAt(i));
            }
            feed(pipeline, 3, events);
            drained(pipeline);
            assertArrayEquals(
                load.sequentialCounts(), pipeline.countsByType(), "counts differ from sequential");
          } finally {
            pipeline.close();
          }
        });
  }

  @Test
  void randomDuplicatesAreDroppedOnceWhateverTheirOrder() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          Random random = Config.random("pipeline.random");
          // Built on this thread only; producers just read the finished list.
          List<Event> events = new ArrayList<>();
          for (int i = 0; i < 30_000; i++) {
            long id = random.nextInt(5_000);
            events.add(new Event(id, (int) (id % 3)));
          }
          Collections.shuffle(events, random);
          var seen = new HashSet<Long>();
          long[] expected = new long[3];
          for (Event e : events) {
            if (seen.add(e.id())) {
              expected[e.type()]++;
            }
          }
          var pipeline = new EventPipeline(4, 3, 3);
          try {
            feed(pipeline, 4, events);
            drained(pipeline);
            assertEquals(seen.size(), pipeline.accepted(), "accepted != distinct ids");
            assertArrayEquals(expected, pipeline.countsByType(), "counts differ from sequential");
          } finally {
            pipeline.close();
          }
        });
  }

  @Test
  void snapshotTotalsNeverGoDownOnAnyReporterLine() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var load = new Workload(150_000);
          // Only the reporter thread touches this list; close() joins it before we read.
          List<Progress> lines = new ArrayList<>();
          Consumer<Progress> sink = lines::add;
          var pipeline =
              new EventPipeline(
                  4, 2, Workload.TYPES, 64, 10, Shutdown.DONE_THEN_EMPTY, Hook.NONE, sink, 1);
          // A second observer scans on its own thread while the run is in progress.
          var scanFailure = new AtomicReference<Throwable>();
          var stop = new AtomicBoolean();
          Thread scanner =
              new Thread(
                  () -> {
                    try {
                      long last = -1;
                      while (!stop.get()) {
                        long total = pipeline.progress().total();
                        assertTrue(total >= last, "scan total went down: " + last + " -> " + total);
                        last = total;
                        Thread.onSpinWait();
                      }
                    } catch (Throwable t) {
                      scanFailure.set(t);
                    }
                  },
                  "scanner");
          scanner.setDaemon(true);
          try {
            scanner.start();
            List<Event> events = new ArrayList<>();
            for (long i = 0; i < load.events(); i++) {
              events.add(load.eventAt(i));
            }
            feed(pipeline, 4, events);
            drained(pipeline);
          } finally {
            stop.set(true);
            scanner.join(10_000);
            pipeline.close();
          }
          assertFalse(scanner.isAlive(), "the scanner did not stop");
          assertEquals(null, scanFailure.get(), "the scanning thread failed: " + scanFailure.get());
          assertTrue(lines.size() >= 2, "expected at least a first and a final line");
          long last = -1;
          long[] lastPer = new long[2];
          for (Progress line : lines) {
            assertTrue(line.total() >= last, "total went down: " + last + " -> " + line.total());
            for (int w = 0; w < 2; w++) {
              assertTrue(line.perWorker().get(w) >= lastPer[w], "worker " + w + " count went down");
              lastPer[w] = line.perWorker().get(w);
            }
            assertEquals(line.total(), line.perWorker().stream().mapToLong(Long::longValue).sum());
            last = line.total();
          }
          assertEquals(load.distinct(), lines.get(lines.size() - 1).total(), "final line is short");
        });
  }

  @Test
  void workersPublishEveryThousandEventsAndOnceMoreOnExit() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          // Freeze the single worker when it is about to handle its 1,501st event.
          var arrivals = new AtomicInteger();
          var frozen = new CountDownLatch(1);
          var release = new CountDownLatch(1);
          Hook hook =
              point -> {
                if (point.equals("worker.beforeProcess.0") && arrivals.incrementAndGet() == 1_501) {
                  frozen.countDown();
                  try {
                    release.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }
              };
          var pipeline =
              new EventPipeline(
                  1,
                  1,
                  1,
                  4_096,
                  EventPipeline.DEFAULT_PUBLISH_EVERY,
                  Shutdown.DONE_THEN_EMPTY,
                  hook,
                  null,
                  0);
          try {
            pipeline.start();
            for (long id = 0; id < 2_500; id++) {
              pipeline.submit(0, event(id));
            }
            pipeline.finish(0);
            assertTrue(frozen.await(10, TimeUnit.SECONDS), "the worker never reached event 1501");
            assertEquals(
                1_000, pipeline.progress().total(), "only the multiple of 1000 is published");
            release.countDown();
            drained(pipeline);
            assertEquals(2_500, pipeline.progress().total(), "the exit publishes the remainder");
          } finally {
            release.countDown();
            pipeline.close();
          }
        });
  }

  @Test
  void shutdownLosesNothingOverTwoHundredShortRuns() {
    List<AssertionError> failures = new ArrayList<>();
    for (int run = 0; run < 200; run++) {
      int number = run;
      try {
        assertTimeoutPreemptively(
            Duration.ofSeconds(20),
            () -> {
              var load = new Workload(40);
              var pipeline =
                  new EventPipeline(
                      2, 2, Workload.TYPES, 4, 1, Shutdown.DONE_THEN_EMPTY, Hook.NONE, null, 0);
              try {
                List<Event> events = new ArrayList<>();
                for (long i = 0; i < load.events(); i++) {
                  events.add(load.eventAt(i));
                }
                feed(pipeline, 2, events);
                drained(pipeline);
                assertEquals(load.distinct(), pipeline.accepted(), "events were lost");
                assertEquals(load.distinct(), pipeline.progress().total());
              } finally {
                pipeline.close();
              }
            });
      } catch (Throwable t) {
        // Keep the run number and the real cause; a timeout is a failure too, never a skip.
        failures.add(new AssertionError("run " + number + " failed: " + t, t));
      }
    }
    if (!failures.isEmpty()) {
      AssertionError first = failures.get(0);
      failures.stream().skip(1).forEach(first::addSuppressed);
      throw new AssertionError(failures.size() + " of 200 runs failed; first: " + first, first);
    }
  }

  @Test
  void wrongShutdownOrderLosesTheLastEvent() {
    assertTimeoutPreemptively(
        LIMIT,
        () ->
            assertEquals(
                0,
                Demo.lastEventRun(Shutdown.EMPTY_THEN_DONE),
                "the empty-then-done order should lose the event submitted after its empty look"));
  }

  @Test
  void rightShutdownOrderKeepsTheLastEvent() {
    assertTimeoutPreemptively(
        LIMIT,
        () ->
            assertEquals(
                1,
                Demo.lastEventRun(Shutdown.DONE_THEN_EMPTY),
                "the done-then-empty order must not lose the last event"));
  }

  @Test
  void fullRingBlocksItsProducerAndFrozenWorkerLeavesSplitProducersRunning() {
    // The two producers are split on purpose: producer 1 sends only to worker 0 and producer 0 only
    // to worker 1, so worker 1 keeps going. Under the hash routing the other test shows the stall.
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          int others = 300;
          var gate = new StallTest.Gate("worker.beforeProcess.0", 1);
          var ringFull = new CountDownLatch(1);
          var otherDone = new CountDownLatch(others);
          Hook hook =
              point -> {
                gate.at(point);
                // Only the stuck producer counts: the feeder may also meet a full ring on worker 1,
                // before the stuck producer has even tried its refused trySubmit.
                if (point.equals("producer.ringFull")
                    && Thread.currentThread().getName().equals("stuck-producer")) {
                  ringFull.countDown();
                } else if (point.equals("worker.afterProcess.1")) {
                  otherDone.countDown();
                }
              };
          var pipeline = new EventPipeline(2, 2, 1, 4, 1, Shutdown.DONE_THEN_EMPTY, hook, null, 0);
          List<Long> toZero = idsFor(pipeline, 0, 7, 0);
          List<Long> toOne = idsFor(pipeline, 1, others, 1_000);
          var refused = new AtomicBoolean();
          var blockedReturned = new AtomicBoolean();
          var helperFailure = new AtomicReference<Throwable>();
          var feederFailure = new AtomicReference<Throwable>();
          // Producer 1 always runs on this one helper thread: the ring's single producer.
          Thread stuck =
              new Thread(
                  () -> {
                    try {
                      pipeline.submit(1, event(toZero.get(0))); // worker 0 takes it, then freezes
                      assertTrue(gate.awaitFrozen(Duration.ofSeconds(10)), "worker 0 never froze");
                      for (int i = 1; i <= 4; i++) {
                        pipeline.submit(1, event(toZero.get(i))); // fills the 4 slots
                      }
                      refused.set(!pipeline.trySubmit(1, event(toZero.get(6))));
                      pipeline.submit(1, event(toZero.get(5))); // no room: waits for worker 0
                      blockedReturned.set(true);
                      pipeline.finish(1);
                    } catch (Throwable t) {
                      helperFailure.set(t);
                    }
                  },
                  "stuck-producer");
          stuck.setDaemon(true);
          // Producer 0 runs on its own thread, so a stalled worker 1 would fail the latch wait
          // below with a message instead of blocking this thread inside submit.
          Thread feeder =
              new Thread(
                  () -> {
                    try {
                      for (long id : toOne) {
                        pipeline.submit(0, event(id)); // producer 0 feeds worker 1 only
                      }
                      pipeline.finish(0);
                    } catch (Throwable t) {
                      feederFailure.set(t);
                    }
                  },
                  "feeder");
          feeder.setDaemon(true);
          try {
            pipeline.start();
            stuck.start();
            feeder.start();
            assertTrue(
                otherDone.await(10, TimeUnit.SECONDS),
                "worker 1 stopped while worker 0 was frozen");
            assertTrue(ringFull.await(10, TimeUnit.SECONDS), "the producer never hit a full ring");
            assertEquals(others, pipeline.progress().perWorker().get(1), "worker 1 is short");
            assertEquals(0L, pipeline.progress().perWorker().get(0), "worker 0 should be stuck");
            assertTrue(refused.get(), "trySubmit should refuse when the ring is full");
            assertFalse(blockedReturned.get(), "submit returned while its ring was still full");
          } catch (Throwable t) {
            pipeline.close(); // unblock the producers so no thread outlives a failed run
            throw t;
          } finally {
            gate.release();
          }
          stuck.join(10_000);
          feeder.join(10_000);
          assertEquals(null, feederFailure.get(), "feeder failed: " + feederFailure.get());
          assertEquals(null, helperFailure.get(), "producer thread failed: " + helperFailure.get());
          assertTrue(blockedReturned.get(), "submit did not finish after worker 0 was released");
          drained(pipeline);
          assertEquals(others + 6, pipeline.accepted(), "events were lost after the stall");
          pipeline.close();
        });
  }

  @Test
  void secondThreadSubmittingForOneProducerIsRejected() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var pipeline = new EventPipeline(1, 1, 1);
          try {
            assertTrue(pipeline.trySubmit(0, event(1)));
            var failure = new AtomicReference<Throwable>();
            Thread other =
                new Thread(() -> {
                  try {
                    pipeline.trySubmit(0, event(2));
                  } catch (Throwable t) {
                    failure.set(t);
                  }
                });
            other.setDaemon(true);
            other.start();
            other.join(10_000);
            assertInstanceOf(
                IllegalStateException.class, failure.get(), "a second producer thread got in");
          } finally {
            pipeline.close();
          }
        });
  }

  @Test
  void submitAfterFinishAndBadArgumentsAreRejected() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var pipeline = new EventPipeline(2, 1, 2);
          try {
            assertThrows(IndexOutOfBoundsException.class, () -> pipeline.trySubmit(2, event(1)));
            assertThrows(IndexOutOfBoundsException.class, () -> pipeline.finish(-1));
            assertThrows(
                IndexOutOfBoundsException.class, () -> pipeline.trySubmit(0, new Event(1, 2)));
            assertThrows(NullPointerException.class, () -> pipeline.trySubmit(0, null));
            pipeline.finish(1);
            assertThrows(IllegalStateException.class, () -> pipeline.trySubmit(1, event(1)));
            assertThrows(IllegalStateException.class, () -> pipeline.awaitDrained(LIMIT));
            pipeline.start();
            assertThrows(IllegalStateException.class, pipeline::start);
          } finally {
            pipeline.close();
            pipeline.close();
          }
        });
  }

  @Test
  void constructorRejectsBadSettings() {
    final Hook none = Hook.NONE;
    final var order = Shutdown.DONE_THEN_EMPTY;
    assertThrows(IllegalArgumentException.class, () -> new EventPipeline(0, 1, 1));
    assertThrows(IllegalArgumentException.class, () -> new EventPipeline(1, 0, 1));
    assertThrows(IllegalArgumentException.class, () -> new EventPipeline(1, 1, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EventPipeline(1, 1, 1, 4, 0, order, none, null, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EventPipeline(1, 1, 1, 3, 1, order, none, null, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EventPipeline(1, 1, 1, 4, 1, order, none, p -> {}, 0));
    assertThrows(
        NullPointerException.class, () -> new EventPipeline(1, 1, 1, 4, 1, null, none, null, 0));
    assertThrows(
        NullPointerException.class, () -> new EventPipeline(1, 1, 1, 4, 1, order, null, null, 0));
  }

  @Test
  void closeReleasesProducerBlockedOnFullRing() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var gate = new StallTest.Gate("worker.beforeProcess.0", 1);
          var full = new CountDownLatch(1);
          Hook hook =
              point -> {
                gate.at(point);
                if (point.equals("producer.ringFull")) {
                  full.countDown();
                }
              };
          var pipeline = new EventPipeline(1, 1, 1, 2, 1, Shutdown.DONE_THEN_EMPTY, hook, null, 0);
          var outcome = new AtomicReference<Throwable>();
          Thread producer =
              new Thread(() -> {
                try {
                  for (long id = 0; ; id++) {
                    pipeline.submit(0, event(id));
                  }
                } catch (Throwable t) {
                  outcome.set(t);
                }
              });
          producer.setDaemon(true);
          try {
            pipeline.start();
            producer.start();
            assertTrue(full.await(10, TimeUnit.SECONDS), "the producer never blocked");
            pipeline.close();
            producer.join(10_000);
            assertFalse(producer.isAlive(), "close() left the producer blocked");
            assertInstanceOf(IllegalStateException.class, outcome.get());
          } finally {
            gate.release();
            pipeline.close();
          }
        });
  }

  @Test
  void interruptedProducerStopsWaitingAndKeepsItsFlag() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          // No worker is started, so the ring of one slot stays full after the first event.
          var pipeline =
              new EventPipeline(1, 1, 1, 1, 1, Shutdown.DONE_THEN_EMPTY, Hook.NONE, null, 0);
          try {
            assertTrue(pipeline.trySubmit(0, event(1)));
            Thread.currentThread().interrupt();
            var thrown =
                assertThrows(IllegalStateException.class, () -> pipeline.submit(0, event(2)));
            assertNotNull(thrown.getMessage());
            assertTrue(Thread.interrupted(), "the interrupt flag should still be set");
          } finally {
            Thread.interrupted();
            pipeline.close();
          }
        });
  }

  @Test
  void workersClearTheInterruptFlagLeftByHook() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var leaked = new AtomicBoolean();
          Hook hook =
              point -> {
                if (point.startsWith("worker.beforeProcess")
                    && Thread.currentThread().isInterrupted()) {
                  leaked.set(true);
                }
                // Mimic a hook that was interrupted while waiting: it restores the flag.
                if (point.startsWith("worker.")) {
                  Thread.currentThread().interrupt();
                }
              };
          var pipeline = new EventPipeline(1, 1, 1, 8, 1, Shutdown.DONE_THEN_EMPTY, hook, null, 0);
          try {
            pipeline.start();
            for (long id = 0; id < 50; id++) {
              pipeline.submit(0, event(id));
            }
            pipeline.finish(0);
            drained(pipeline);
            assertFalse(leaked.get(), "a worker went on with an interrupt flag set");
            assertEquals(50, pipeline.accepted());
          } finally {
            pipeline.close();
          }
        });
  }

  @Test
  void workerFailureSurfacesFromAwaitDrained() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          Hook hook =
              point -> {
                if (point.equals("worker.beforeProcess.0")) {
                  throw new IllegalArgumentException("hook failed");
                }
              };
          var pipeline = new EventPipeline(1, 1, 1, 8, 1, Shutdown.DONE_THEN_EMPTY, hook, null, 0);
          try {
            pipeline.start();
            assertTrue(pipeline.trySubmit(0, event(1)));
            var thrown = assertThrows(IllegalStateException.class, () -> pipelineWait(pipeline));
            assertEquals("hook failed", thrown.getCause().getMessage());
          } finally {
            pipeline.close();
          }
        });
  }

  @Test
  void workerFailureReleasesItsProducersAndSurfacesWhileOtherWorkersRun() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          Hook hook =
              point -> {
                if (point.equals("worker.beforeProcess.0")) {
                  throw new IllegalArgumentException("worker 0 died");
                }
              };
          var pipeline = new EventPipeline(1, 2, 1, 2, 1, Shutdown.DONE_THEN_EMPTY, hook, null, 0);
          var outcome = new AtomicReference<Object>("still running");
          Thread producer =
              new Thread(
                  () -> {
                    try {
                      for (long id = 0; id < 100; id++) {
                        pipeline.submit(0, event(id));
                      }
                      outcome.set("finished");
                    } catch (Throwable t) {
                      outcome.set(t);
                    }
                  },
                  "failing-producer");
          producer.setDaemon(true);
          try {
            pipeline.start();
            producer.start();
            // Worker 1 never exits (producer 0 never finishes), so awaitDrained cannot return
            // true; it must throw as soon as it sees worker 0's failure, not wait out the timeout.
            var thrown =
                assertThrows(
                    IllegalStateException.class,
                    () -> pipeline.awaitDrained(Duration.ofSeconds(10)),
                    "awaitDrained should throw, not return false, while another worker runs");
            assertEquals("worker 0 died", thrown.getCause().getMessage());
            producer.join(10_000);
            assertFalse(producer.isAlive(), "the producer is still blocked on the dead worker");
            var seen = assertInstanceOf(IllegalStateException.class, outcome.get());
            assertEquals("worker 0 died", seen.getCause().getMessage());
          } finally {
            pipeline.close();
          }
        });
  }

  @Test
  void duplicatesRoutedToDifferentWorkersAreCountedOnce() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          // Producer p sends everything to worker p: the same ids reach both workers, so the two
          // workers race on every id and only the shared set decides which one counts it.
          var pipeline =
              new EventPipeline(
                  2,
                  2,
                  1,
                  64,
                  1,
                  Shutdown.DONE_THEN_EMPTY,
                  Hook.NONE,
                  null,
                  0,
                  (producer, e) -> producer);
          try {
            List<Event> events = new ArrayList<>();
            for (long id = 0; id < 20_000; id++) {
              events.add(event(id));
            }
            feed(pipeline, 2, events.stream().flatMap(e -> Stream.of(e, e)).toList());
            drained(pipeline);
            assertEquals(20_000, pipeline.accepted(), "an id was counted by both workers");
            assertEquals(
                20_000,
                pipeline.progress().perWorker().stream().mapToLong(Long::longValue).sum(),
                "the workers' published counts disagree with the distinct ids");
          } finally {
            pipeline.close();
          }
        });
  }

  @Test
  void submitAndTrySubmitAfterCloseThrowInsteadOfDroppingTheEvent() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var pipeline = new EventPipeline(1, 1, 1);
          pipeline.start();
          pipeline.close();
          assertThrows(IllegalStateException.class, () -> pipeline.submit(0, event(1)));
          assertThrows(IllegalStateException.class, () -> pipeline.trySubmit(0, event(1)));
        });
  }

  @Test
  void closeDeliversTheFinalLineEvenIfTheSinkClearedTheInterrupt() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var lines = new CopyOnWriteArrayList<Progress>();
          var inSink = new CountDownLatch(1);
          var letGo = new CountDownLatch(1);
          Consumer<Progress> sink =
              p -> {
                lines.add(p);
                if (lines.size() == 1) {
                  inSink.countDown();
                  try {
                    letGo.await();
                  } catch (InterruptedException e) {
                    // Swallowed on purpose: close()'s interrupt is gone once this returns.
                  }
                }
              };
          // A 10 s pause: if the reporter sleeps after close(), close() returns before the final
          // line (it joins for 2 s only).
          var pipeline =
              new EventPipeline(1, 1, 1, 4, 1, Shutdown.DONE_THEN_EMPTY, Hook.NONE, sink, 10_000);
          try {
            pipeline.start();
            assertTrue(inSink.await(10, TimeUnit.SECONDS), "the reporter never ran");
            long start = System.nanoTime();
            pipeline.close();
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertTrue(
                lines.size() >= 2, "close() returned before the final line, after " + millis);
            assertTrue(
                millis < 1_500, "close() waited for the reporter's sleep: " + millis + " ms");
          } finally {
            letGo.countDown();
            pipeline.close();
          }
        });
  }

  @Test
  void frozenWorkerStallsEveryProducerUnderHashRouting() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var gate = new StallTest.Gate("worker.beforeProcess.0", 1);
          var blocked = new CountDownLatch(2);
          var counted = new AtomicBoolean[] {new AtomicBoolean(), new AtomicBoolean()};
          Hook hook =
              point -> {
                gate.at(point);
                if (point.equals("producer.ringFull")) {
                  String name = Thread.currentThread().getName();
                  int p = name.equals("hash-producer-0") ? 0 : 1;
                  if (counted[p].compareAndSet(false, true)) {
                    blocked.countDown();
                  }
                }
              };
          var pipeline = new EventPipeline(2, 2, 1, 4, 1, Shutdown.DONE_THEN_EMPTY, hook, null, 0);
          int perProducer = 5_000;
          long routedToOne = 0;
          for (long id = 0; id < 2L * perProducer; id++) {
            if (pipeline.workerFor(id) == 1) {
              routedToOne++;
            }
          }
          var finished = new AtomicInteger();
          var failure = new AtomicReference<Throwable>();
          Thread[] producers = new Thread[2];
          for (int i = 0; i < 2; i++) {
            int me = i;
            producers[i] =
                new Thread(
                    () -> {
                      try {
                        for (long k = 0; k < perProducer; k++) {
                          pipeline.submit(me, event(2 * k + me));
                        }
                        pipeline.finish(me);
                        finished.incrementAndGet();
                      } catch (Throwable t) {
                        failure.set(t);
                      }
                    },
                    "hash-producer-" + i);
            producers[i].setDaemon(true);
          }
          try {
            pipeline.start();
            producers[0].start();
            producers[1].start();
            assertTrue(gate.awaitFrozen(Duration.ofSeconds(10)), "worker 0 never froze");
            assertTrue(
                blocked.await(10, TimeUnit.SECONDS),
                "both producers should end up waiting on worker 0's full ring");
            // Both producers wait, so nothing more reaches worker 1 once it has emptied its rings.
            long before = pipeline.progress().perWorker().get(1);
            long settled;
            do {
              settled = before;
              Thread.sleep(100);
              before = pipeline.progress().perWorker().get(1);
            } while (before != settled);
            Thread.sleep(300);
            assertEquals(settled, pipeline.progress().perWorker().get(1), "worker 1 moved again");
            assertTrue(
                settled < routedToOne,
                "worker 1 got all " + routedToOne + " of its events although worker 0 was frozen");
            assertEquals(0, finished.get(), "a producer finished while worker 0 was frozen");
            assertEquals(null, failure.get(), "a producer failed: " + failure.get());
          } catch (Throwable t) {
            pipeline.close();
            throw t;
          } finally {
            gate.release();
          }
          producers[0].join(10_000);
          producers[1].join(10_000);
          assertEquals(null, failure.get(), "a producer failed: " + failure.get());
          assertEquals(2, finished.get(), "the producers did not finish after the release");
          drained(pipeline);
          assertEquals(2L * perProducer, pipeline.accepted(), "events were lost after the stall");
          pipeline.close();
        });
  }

  private static void pipelineWait(EventPipeline pipeline) throws InterruptedException {
    assertTrue(pipeline.awaitDrained(Duration.ofSeconds(10)));
  }

  @Test
  void failingReporterSinkIsReportedAndStopsOnlyTheReporter() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var pipeline =
              new EventPipeline(
                  1,
                  1,
                  1,
                  8,
                  1,
                  Shutdown.DONE_THEN_EMPTY,
                  Hook.NONE,
                  p -> {
                    throw new IllegalArgumentException("sink failed");
                  },
                  1);
          try {
            pipeline.start();
            pipeline.finish(0);
            pipeline.close(); // joins the reporter, so its failure is recorded by now

            var thrown = assertThrows(IllegalStateException.class, () -> pipelineWait(pipeline));
            assertEquals("sink failed", thrown.getCause().getMessage());
          } finally {
            pipeline.close();
          }
        });
  }

  @Test
  void awaitDrainedTimesOutWhileProducerHasNotFinished() {
    assertTimeoutPreemptively(
        LIMIT,
        () -> {
          var pipeline = new EventPipeline(2, 2, 1);
          try {
            pipeline.start();
            pipeline.finish(0);
            assertFalse(
                pipeline.awaitDrained(Duration.ofMillis(200)), "producer 1 had not finished");
            pipeline.finish(1);
            drained(pipeline);
            assertEquals(0, pipeline.accepted());
            assertEquals(List.of(0L, 0L), pipeline.progress().perWorker());
            assertEquals(1, Arrays.stream(pipeline.countsByType()).count());
          } finally {
            pipeline.close();
          }
        });
  }

  @Test
  void waiterKeepsTheInterruptFlag() {
    Waiter waiter = new Waiter();
    Thread.currentThread().interrupt();
    try {
      for (int i = 0; i < 400; i++) {
        waiter.await();
      }
      assertTrue(Thread.currentThread().isInterrupted(), "the waiter swallowed the interrupt");
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void waiterStartsShortAgainAfterReset() {
    Waiter waiter = new Waiter();
    for (int i = 0; i < 400; i++) {
      waiter.await(); // spins, then yields, then 1 ms sleeps
    }
    long sleeping = nanosOf(waiter, 30); // still in the sleep phase: at least 30 ms
    waiter.reset();
    long afterReset = nanosOf(waiter, 30); // back in the spin phase
    assertTrue(
        afterReset < sleeping,
        "reset() did not restart the short waits: " + afterReset + " ns vs " + sleeping + " ns");
  }

  private static long nanosOf(Waiter waiter, int calls) {
    long start = System.nanoTime();
    for (int i = 0; i < calls; i++) {
      waiter.await();
    }
    return System.nanoTime() - start;
  }
}
