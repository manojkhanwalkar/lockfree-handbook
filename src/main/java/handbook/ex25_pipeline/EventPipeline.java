package handbook.ex25_pipeline;

import handbook.common.Hook;
import handbook.common.structures.AtomicSnapshot;
import handbook.common.structures.SplitOrderedSet;
import handbook.common.structures.SpscRing;
import handbook.common.structures.StripedCounter;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * A small analytics pipeline: producers submit events, workers drop duplicates and count the rest
 * by type, and a reporter prints consistent progress. It is built only from shared structures.
 *
 * <pre>
 *   producer 0 --ring[0][0]--+--&gt; worker 0 --&gt; SplitOrderedSet (shared, dedup by id)
 *              --ring[0][1]--|        |         StripedCounter per type (slot = worker)
 *   producer 1 --ring[1][0]--|        +-------&gt; AtomicSnapshot (slot = worker, every N)
 *              --ring[1][1]--+--&gt; worker 1                          ^
 *                                                       reporter scans it
 * </pre>
 *
 * <p>Every producer has one {@link SpscRing} per worker, so each ring has exactly one producer
 * thread and one consumer thread (the rings run in {@code checkOwners} mode and throw if that is
 * broken). An event goes to the worker chosen by a hash of its id. The dedup set is shared by all
 * workers, so correctness does not depend on that routing; it only spreads the load. With the hash
 * routing every copy of an id reaches the same worker, so a test that wants two workers to race on
 * one id uses the package-private routing hook (see the constructor's {@code routing} parameter).
 *
 * <p><b>Progress, stage by stage.</b>
 *
 * <ul>
 *   <li>{@link #trySubmit}: wait-free (one {@code SpscRing.offer}).
 *   <li>{@link #submit}: <em>blocking</em>. A full ring makes its producer wait for the worker.
 *   <li>Worker, per event: {@code poll} is wait-free, {@code SplitOrderedSet.add} is lock-free,
 *       {@code StripedCounter.add} and {@code AtomicSnapshot.update} are wait-free. The worker's
 *       loop also waits for events when its rings are empty, which no algorithm can avoid.
 *   <li>Reporter: {@link #progress()} is a wait-free snapshot scan.
 * </ul>
 *
 * <p><b>The whole pipeline is not lock-free.</b> A worker frozen mid-event stalls the rings it
 * reads: their producers fill them and then wait. A producer that waits on the frozen worker's ring
 * cannot feed the other workers, so with the hash routing every producer soon waits there and the
 * other workers run dry. Only producers that send nothing to the frozen worker keep the others
 * busy. Stage-level guarantees do not add up to a pipeline-level one, because the stages wait on
 * each other.
 *
 * <p><b>Shutdown.</b> A producer calls {@link #finish} after its last submit, which sets a volatile
 * {@code done} flag. A worker may exit only after it reads every {@code done} flag as true and
 * <em>then</em> finds its rings empty. {@link Shutdown#EMPTY_THEN_DONE} does the checks in the
 * wrong order and can lose the last events; it exists only to demonstrate the bug.
 *
 * <p>Call {@link #start}, {@link #awaitDrained} and {@link #close} from one controlling thread.
 *
 * <p>Taught by example 25 ({@code docs/ex25_pipeline.md}).
 */
public final class EventPipeline {
  /**
   * One event. Events with equal ids are duplicates and must have equal types.
   *
   * @param id the identity used to drop duplicates
   * @param type the category to count it under, from 0 to {@code types - 1}
   */
  public record Event(long id, int type) {}

  /**
   * A consistent view of the workers' published progress.
   *
   * @param total the sum of {@code perWorker}
   * @param perWorker each worker's count of accepted events as of its latest publication
   */
  public record Progress(long total, List<Long> perWorker) {}

  /** The order in which an idle worker checks "empty" and "done". */
  public enum Shutdown {
    /** Correct: read {@code done} first, then look for events. Nothing submitted is lost. */
    DONE_THEN_EMPTY,
    /** Broken, for the demonstration: look for events first, then read {@code done}. */
    EMPTY_THEN_DONE
  }

  /** Picks the worker that handles an event; package-private so tests can override the hash. */
  @FunctionalInterface
  interface Routing {
    /**
     * Returns the worker for this producer's event, from 0 to {@code workers - 1}.
     *
     * @param producer the id of the submitting producer
     * @param event the event to route
     * @return the worker's index
     */
    int worker(int producer, Event event);
  }

  /** How often a worker publishes its count when the caller does not say. */
  public static final int DEFAULT_PUBLISH_EVERY = 1_000;

  private static final int DEFAULT_RING_CAPACITY = 1_024;

  private final int producers;
  private final int workers;
  private final int types;
  private final int publishEvery;
  private final Shutdown shutdown;
  private final Hook hook;
  private final Consumer<Progress> sink;
  private final long reportMillis;
  private final Routing routing;

  // rings[p][w]: written by producer p's thread only, read by worker w's thread only. The SpscRing
  // is built with owner checks, so a caller that breaks that rule gets an exception, not
  // corruption.
  private final SpscRing<Event>[][] rings;
  // done[p] becomes true once, after producer p's last offer. Volatile semantics (AtomicBoolean):
  // a worker that reads true is guaranteed to see every offer made before it was set.
  private final AtomicBoolean[] done;
  // Shared by all workers: add(id) is true for exactly one caller per id.
  private final SplitOrderedSet<Long> seen = new SplitOrderedSet<>(EventPipeline::setHash);
  // counts[type]: slot w is written only by worker w.
  private final StripedCounter[] counts;
  // Slot w is written only by worker w; the reporter and tests scan it.
  private final AtomicSnapshot<Long> published;

  // Hook point names, built once so the hot path allocates nothing.
  private final String[] beforeProcess;
  private final String[] afterProcess;
  private final String[] idle;

  private final Thread[] workerThreads;
  private volatile Thread reporterThread;
  private final AtomicBoolean started = new AtomicBoolean();
  private volatile boolean aborted;
  private volatile boolean reporterStop;
  private final AtomicReference<Throwable> failure = new AtomicReference<>();

  /**
   * Creates a pipeline with correct shutdown, no hook, 1,024-slot rings, publication every 1,000
   * events and no reporter.
   *
   * @param producers how many producer ids ({@code 0..producers-1}), at least 1
   * @param workers how many worker threads, at least 1
   * @param types how many event types, at least 1
   */
  public EventPipeline(int producers, int workers, int types) {
    this(
        producers,
        workers,
        types,
        DEFAULT_RING_CAPACITY,
        DEFAULT_PUBLISH_EVERY,
        Shutdown.DONE_THEN_EMPTY,
        Hook.NONE,
        null,
        0);
  }

  /**
   * Creates a pipeline.
   *
   * @param producers how many producer ids, at least 1
   * @param workers how many worker threads, at least 1
   * @param types how many event types, at least 1
   * @param ringCapacity slots per ring; a positive power of two
   * @param publishEvery a worker publishes its count each time it has accepted this many events,
   *     and once more when it exits; at least 1
   * @param shutdown the shutdown order; use {@link Shutdown#DONE_THEN_EMPTY} outside demos
   * @param hook pause points {@code worker.beforeProcess.W}, {@code worker.afterProcess.W}, {@code
   *     worker.idle.W} (after a pass that found every ring empty) and {@code producer.ringFull}
   * @param sink receives the reporter's progress lines on the reporter thread; may be {@code null}
   *     for no reporter. A final line is delivered when the pipeline is closed
   * @param reportMillis the pause between reporter lines; at least 1 when {@code sink} is given
   * @throws IllegalArgumentException if a count is below its minimum or the capacity is not a power
   *     of two
   */
  public EventPipeline(
      int producers,
      int workers,
      int types,
      int ringCapacity,
      int publishEvery,
      Shutdown shutdown,
      Hook hook,
      Consumer<Progress> sink,
      long reportMillis) {
    this(
        producers,
        workers,
        types,
        ringCapacity,
        publishEvery,
        shutdown,
        hook,
        sink,
        reportMillis,
        null);
  }

  /**
   * As the public constructor, with a routing function for tests.
   *
   * @param producers how many producer ids, at least 1
   * @param workers how many worker threads, at least 1
   * @param types how many event types, at least 1
   * @param ringCapacity slots per ring; a positive power of two
   * @param publishEvery accepted events between a worker's publications, at least 1
   * @param shutdown the order in which an idle worker checks "done" and "empty"
   * @param hook the pause points
   * @param sink receives progress on the reporter thread; {@code null} for no reporter
   * @param reportMillis milliseconds between reports; at least 1 when {@code sink} is given
   * @param routing picks the worker for a producer's event; {@code null} means the hash of the id
   *     ({@link #workerFor}). A test uses it to send copies of one id to different workers
   */
  @SuppressWarnings("unchecked") // generic array creation for the ring grid
  EventPipeline(
      int producers,
      int workers,
      int types,
      int ringCapacity,
      int publishEvery,
      Shutdown shutdown,
      Hook hook,
      Consumer<Progress> sink,
      long reportMillis,
      Routing routing) {
    if (producers < 1 || workers < 1 || types < 1 || publishEvery < 1) {
      throw new IllegalArgumentException("producers, workers, types and publishEvery must be >= 1");
    }
    if (sink != null && reportMillis < 1) {
      throw new IllegalArgumentException("reportMillis must be at least 1");
    }
    this.producers = producers;
    this.workers = workers;
    this.types = types;
    this.publishEvery = publishEvery;
    this.shutdown = Objects.requireNonNull(shutdown, "shutdown");
    this.hook = Objects.requireNonNull(hook, "hook");
    this.sink = sink;
    this.reportMillis = reportMillis;
    this.routing = routing != null ? routing : (p, e) -> workerFor(e.id());
    this.rings = new SpscRing[producers][workers];
    for (int p = 0; p < producers; p++) {
      for (int w = 0; w < workers; w++) {
        rings[p][w] = new SpscRing<>(ringCapacity, SpscRing.Ordering.VOLATILE, true);
      }
    }
    this.done = new AtomicBoolean[producers];
    for (int p = 0; p < producers; p++) {
      done[p] = new AtomicBoolean();
    }
    this.counts = new StripedCounter[types];
    for (int t = 0; t < types; t++) {
      counts[t] = new StripedCounter(workers);
    }
    this.published = new AtomicSnapshot<>(workers, 0L);
    this.beforeProcess = new String[workers];
    this.afterProcess = new String[workers];
    this.idle = new String[workers];
    for (int w = 0; w < workers; w++) {
      beforeProcess[w] = "worker.beforeProcess." + w;
      afterProcess[w] = "worker.afterProcess." + w;
      idle[w] = "worker.idle." + w;
    }
    this.workerThreads = new Thread[workers];
  }

  /** The dedup set's hash: mixes the id differently from {@link #workerFor} on purpose. */
  private static int setHash(Long id) {
    long x = id * 0x9E3779B97F4A7C15L;
    return (int) (x ^ (x >>> 32));
  }

  /**
   * Returns the worker that handles an id. The same id always maps to the same worker.
   *
   * <p>Progress: wait-free. Linearization point: none; it is a pure function.
   *
   * @param id the event id
   * @return a worker number, {@code 0 <= result < workers}
   */
  public int workerFor(long id) {
    long x = id * 0xD6E8FEB86659FD93L;
    return (int) Math.floorMod(x >>> 33, (long) workers);
  }

  /**
   * Starts the worker threads and, if a sink was given, the reporter thread. All are daemons.
   *
   * @throws IllegalStateException if already started
   */
  public void start() {
    if (!started.compareAndSet(false, true)) {
      throw new IllegalStateException("already started");
    }
    for (int w = 0; w < workers; w++) {
      int id = w;
      workerThreads[w] = daemon(() -> workerMain(id), "pipeline-worker-" + w);
    }
    if (sink != null) {
      reporterThread = daemon(this::reporterMain, "pipeline-reporter");
    }
  }

  private Thread daemon(Runnable body, String name) {
    Thread t = new Thread(body, name);
    t.setDaemon(true);
    t.start();
    return t;
  }

  /**
   * Offers an event to its worker's ring without waiting.
   *
   * <p>Call from one thread per {@code producer} id, always the same one: the ring's single
   * producer. Progress: wait-free (a few reads plus one {@code SpscRing.offer}). Linearization
   * point: the ring's tail write when it returns {@code true}; the head read that showed no room
   * when it returns {@code false}.
   *
   * @param producer this caller's producer id
   * @param event the event; its type must be below the type count
   * @return {@code true} if queued, {@code false} if the ring was full
   * @throws IllegalStateException if the pipeline was closed, the producer already finished, or
   *     another thread already submitted to the same ring (the owner check is per ring, that is per
   *     producer id and worker, not per producer id alone). A failed worker is not reported here:
   *     only {@link #submit} and {@link #awaitDrained} throw its cause.
   */
  public boolean trySubmit(int producer, Event event) {
    Objects.checkIndex(producer, producers);
    Objects.requireNonNull(event, "event");
    Objects.checkIndex(event.type(), types);
    if (aborted) {
      throw new IllegalStateException("pipeline closed");
    }
    if (done[producer].get()) {
      throw new IllegalStateException("producer " + producer + " already finished");
    }
    return rings[producer][routing.worker(producer, event)].offer(event);
  }

  /**
   * Queues an event, waiting while its ring is full.
   *
   * <p>Progress: <em>blocking</em>, not lock-free. If the worker that reads the ring is frozen, the
   * ring fills and this call never returns (until {@link #close()}). It waits with a {@code
   * Waiter}, which spins briefly, then yields, then sleeps 1 ms between looks. Linearization point:
   * as for {@link #trySubmit} on the attempt that succeeds.
   *
   * @param producer this caller's producer id
   * @param event the event
   * @throws IllegalStateException if the pipeline was closed, a pipeline thread (a worker or the
   *     reporter) failed, or the caller was interrupted while waiting (the event is then not queued
   *     and the interrupt flag stays set), or as {@link #trySubmit}
   */
  public void submit(int producer, Event event) {
    Waiter waiter = new Waiter();
    while (!trySubmit(producer, event)) {
      // The ring is full: the worker is behind. Say so, then wait a little and look again.
      hook.at("producer.ringFull");
      if (aborted) {
        throw new IllegalStateException("pipeline closed");
      }
      throwIfFailed();
      if (Thread.currentThread().isInterrupted()) {
        throw new IllegalStateException("interrupted while waiting for ring space");
      }
      waiter.await();
    }
  }

  /**
   * Declares that a producer has submitted its last event.
   *
   * <p>Progress: wait-free (one volatile write). Linearization point: that write. It comes after
   * the producer's last {@code offer}, which is what lets a worker that reads it trust its next
   * look at the ring.
   *
   * @param producer the producer id
   */
  public void finish(int producer) {
    Objects.checkIndex(producer, producers);
    done[producer].set(true);
  }

  /**
   * Returns the workers' latest published counts as of one instant.
   *
   * <p>Progress: wait-free (an {@code AtomicSnapshot} scan). Linearization point: the snapshot's.
   * Because each worker's published count only grows, {@code total} never goes down from one call
   * to the next; that follows from each slot growing and would hold for a slot-by-slot read too.
   * What the atomic scan adds is that all the counts are from one instant, which rests on {@code
   * AtomicSnapshot}'s own contract; no pipeline test can tell the two reads apart.
   *
   * @return the per-worker counts and their sum
   */
  public Progress progress() {
    List<Long> values = published.scan();
    long total = 0;
    for (long v : values) {
      total += v;
    }
    return new Progress(total, values);
  }

  /**
   * Returns the number of events accepted so far, summed over every type.
   *
   * <p>Progress: wait-free. Exact once {@link #awaitDrained} has returned {@code true}; while
   * workers run it is a sum of cells read one after another, not a snapshot.
   *
   * @return the accepted count
   */
  public long accepted() {
    long total = 0;
    for (long c : countsByType()) {
      total += c;
    }
    return total;
  }

  /**
   * Returns the accepted count of each type; same caveats as {@link #accepted()}.
   *
   * @return an array indexed by type
   */
  public long[] countsByType() {
    long[] out = new long[types];
    for (int t = 0; t < types; t++) {
      out[t] = counts[t].sum();
    }
    return out;
  }

  /**
   * Waits for every worker to exit, which happens after all producers have finished and every ring
   * is drained.
   *
   * @param timeout the longest to wait in total
   * @return {@code true} if all workers exited, {@code false} on timeout
   * @throws InterruptedException if interrupted while waiting
   * @throws IllegalStateException if a worker or the reporter died with an exception (it is the
   *     cause), including while others are still running, or the pipeline was never started
   */
  public boolean awaitDrained(Duration timeout) throws InterruptedException {
    if (!started.get()) {
      throw new IllegalStateException("not started");
    }
    long deadline = System.nanoTime() + timeout.toNanos();
    for (Thread t : workerThreads) {
      long left = deadline - System.nanoTime();
      if (left > 0) {
        t.join(Duration.ofNanos(left));
      }
      throwIfFailed();
      if (t.isAlive()) {
        return false;
      }
    }
    throwIfFailed();
    return true;
  }

  /** Rethrows the first failure of a worker or the reporter, if there is one. */
  private void throwIfFailed() {
    Throwable failed = failure.get();
    if (failed != null) {
      throw new IllegalStateException("a pipeline thread failed", failed);
    }
  }

  /**
   * Stops everything: blocked producers get an exception, idle workers exit, and the reporter
   * delivers a final line and exits. Safe to call more than once and after a normal drain.
   *
   * <p>A worker frozen inside a hook, or busy with a long backlog, is left running as a daemon.
   */
  public void close() {
    aborted = true;
    reporterStop = true;
    Thread reporter = reporterThread;
    if (reporter != null) {
      // Wakes the reporter from its sleep; it also checks the flag, so a missed wake-up only
      // delays it by one period.
      reporter.interrupt();
      join(reporter);
    }
    for (Thread t : workerThreads) {
      if (t != null) {
        join(t);
      }
    }
  }

  private static void join(Thread t) {
    try {
      t.join(2_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** One worker's private bookkeeping; only that worker's thread touches it. */
  private static final class Local {
    long accepted;
    long published;
  }

  /** Runs one worker until shutdown; any failure is kept for {@link #awaitDrained}. */
  private void workerMain(int w) {
    try {
      Local me = new Local();
      Waiter idleWaiter = new Waiter();
      while (true) {
        if (drain(w, me) > 0) {
          idleWaiter.reset();
          continue;
        }
        // A whole pass found every ring empty. Producers may add more right now.
        pause(idle[w]);
        if (aborted) {
          break;
        }
        if (shutdown == Shutdown.EMPTY_THEN_DONE) {
          // BUG (demonstration only): the "empty" look was before this read of the done flags. A
          // producer can submit its last event and set its flag in between; we then see "done"
          // and leave with that event still in the ring.
          if (allDone()) {
            break;
          }
        } else if (allDone()) {
          // Every producer had finished before this read, so every offer is already visible.
          // Look once more: an empty pass now is final, because nothing can arrive any more.
          if (drain(w, me) == 0) {
            break;
          }
          continue;
        }
        // Not finished and nothing to do: wait (spin, then yield, then sleep).
        idleWaiter.await();
      }
      // Publish the tail of the count, so the final snapshot equals the final total.
      publish(w, me);
    } catch (Throwable t) {
      failure.compareAndSet(null, t);
    }
  }

  /** Runs a hook point on a pipeline thread, then clears an interrupt flag the hook left set. */
  private void pause(String point) {
    hook.at(point);
    // A hook that is interrupted while it waits restores the flag; left set, it would turn every
    // later wait into a busy spin.
    Thread.interrupted();
  }

  /** Reads every done flag; true only if all producers have finished. */
  private boolean allDone() {
    for (AtomicBoolean flag : done) {
      if (!flag.get()) {
        return false;
      }
    }
    return true;
  }

  /**
   * Processes up to one ring's worth of events from each of worker {@code w}'s rings.
   *
   * @return how many events it took from the rings, duplicates included
   */
  private int drain(int w, Local me) {
    int taken = 0;
    for (int p = 0; p < producers; p++) {
      SpscRing<Event> ring = rings[p][w];
      // The bound keeps one busy producer from starving the others' rings.
      for (int k = 0; k < ring.capacity(); k++) {
        Event event = ring.poll(); // wait-free; null means empty
        if (event == null) {
          break;
        }
        process(w, me, event);
        taken++;
      }
    }
    return taken;
  }

  /** Dedups one event, counts it if new, and publishes progress every {@code publishEvery}. */
  private void process(int w, Local me, Event event) {
    pause(beforeProcess[w]);
    // Lock-free. Exactly one add of an id returns true, whichever thread makes it.
    if (seen.add(event.id())) {
      counts[event.type()].add(w, 1); // wait-free; slot w is ours alone
      me.accepted++;
      if (me.accepted % publishEvery == 0) {
        publish(w, me);
      }
    }
    pause(afterProcess[w]);
  }

  /** Publishes the worker's count if it changed since the last publication. */
  private void publish(int w, Local me) {
    if (me.accepted != me.published) {
      published.update(w, me.accepted); // wait-free; slot w is ours alone
      me.published = me.accepted;
    }
  }

  /** Runs the reporter: a line each period while running, and a last one when stopped. */
  private void reporterMain() {
    try {
      while (!reporterStop) {
        sink.accept(progress());
        // The sink may have left the interrupt flag set; clear it so the sleep below waits.
        Thread.interrupted();
        if (reporterStop) {
          break; // close() came while the sink ran; its interrupt may be gone, so do not sleep
        }
        try {
          Thread.sleep(reportMillis);
        } catch (InterruptedException e) {
          // close() woke us; the loop condition decides whether to stop.
        }
      }
      sink.accept(progress());
    } catch (Throwable t) {
      failure.compareAndSet(null, t);
    }
  }
}
