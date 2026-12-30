# Example 25: Capstone event pipeline

## 1. What you will learn
You will combine four shared structures into one small analytics pipeline that ingests events, drops duplicates and counts the rest, and you will see why stages that are each wait-free or lock-free do not make a lock-free whole. **Progress guarantee:** mixed, stage by stage (the pipeline as a whole is *not* lock-free). **AMP chapter:** none of its own; it combines the structures of examples 2, 4, 8 and 16 (see their guides).

## 2. The problem
A single queue between all producers and all workers is a hot spot, a shared counter is a hot spot, and a set behind a lock makes every worker wait for the slowest one. Splitting the work removes those hot spots, but the pieces still have to cooperate: when do the workers stop, how does a reporter read counts that are still changing, and what happens when one worker stops?

## 3. The idea
Think of a sorting office. Each sender (producer) has a private chute to each clerk (worker), so no two senders fight over a chute. The clerk who owns a letter is chosen by a hash of its id. Every clerk checks each letter against one shared register of ids already seen, ticks a private tally per letter type, and now and then writes their running total on a shared board that an inspector (the reporter) can read as one consistent picture. At closing time each sender hangs a "finished" sign on their door; a clerk goes home only after seeing every sign and *then* finding every chute empty.

## 4. Code structure
| Class | Role |
|---|---|
| `EventPipeline` | The pipeline: `trySubmit`, `submit`, `finish`, `start`, `awaitDrained`, `progress`, `accepted`, `countsByType`, `close`. |
| `Workload` | A reproducible stream of events, one in ten a duplicate, each event a pure function of its index (so producer threads share no counter). |
| `Waiter` | How an idle thread waits: a few spins, then yields, then 1 ms sleeps. |
| `Demo` | Three scenarios: the shutdown pitfall, a frozen worker (its producer sends only to the other worker), the full run. |

Shared structures used (`handbook.common.structures`): `SpscRing` (one ring per producer and worker pair, owner checks on), `SplitOrderedSet` (the dedup register), `StripedCounter` (one per event type, one slot per worker), `AtomicSnapshot` (one slot per worker). It also uses `handbook.common.Hook` (points `worker.beforeProcess.W`, `worker.afterProcess.W`, `worker.idle.W`, `producer.ringFull`).

## 5. Code walkthrough
**One event** (`process`). The worker asks the shared set whether it has seen the id. Exactly one worker gets `true` for an id. Only then does it count the event in its own counter slot, and every `publishEvery` accepted events it writes its total into its own snapshot slot.

```java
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
```

**Shutdown** (`workerMain`). A pass that found every ring empty ends at the `worker.idle` hook. The correct worker then reads every `done` flag, and only if all are true looks at the rings once more; an empty look after "all done" is final.

```java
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
```

**A full ring** (`submit`). `trySubmit` is one ring `offer` and never waits. `submit` loops on it, so it waits for the worker.

```java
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
```

**Progress, stage by stage.**

| Stage | Guarantee | Why |
|---|---|---|
| `trySubmit` | wait-free | one `SpscRing.offer`, no loop |
| `submit` | **blocking** | loops until the worker makes room |
| ring `poll` | wait-free | no loop |
| dedup `SplitOrderedSet.add` | lock-free | retries only when another thread's CAS succeeded |
| `StripedCounter.add` | wait-free (where the hardware has fetch-and-add) | one `getAndAdd` |
| `AtomicSnapshot.update`, `scan` | wait-free | bounded double collects |
| reporter | wait-free scan, sleeps between lines | `progress()` is a snapshot scan |

## 6. Picture it
```mermaid
flowchart LR
  P0[producer 0] -->|ring 0,0| W0[worker 0]
  P0 -->|ring 0,1| W1[worker 1]
  P1[producer 1] -->|ring 1,0| W0
  P1 -->|ring 1,1| W1
  W0 --> S[(SplitOrderedSet)]
  W1 --> S
  W0 --> C[(StripedCounter per type)]
  W1 --> C
  W0 -->|every N| A[(AtomicSnapshot)]
  W1 -->|every N| A
  R[reporter] -->|scan| A
```

The shutdown pitfall as a timeline (worker W, producer P, one ring):

```text
W: poll -> empty                         (the "empty" look)
P: offer(last event); done = true
W: read done -> true  -> exit            (event lost: EMPTY_THEN_DONE)
W: read done -> true  -> poll -> event   (kept: DONE_THEN_EMPTY)
```

## 7. Why it is correct
- **Each ring has one producer and one consumer.** Producer `p` is the only caller for `ring[p][*]`, worker `w` the only reader of `ring[*][w]`. The rings are built with owner checks, so a second thread that submits an event to a ring another thread already uses gets `IllegalStateException`. The check is per ring, not per producer id: a second thread for the same producer id is caught only when its event goes to a ring the first thread has used.
- **Accepted equals distinct.** `SplitOrderedSet.add` returns `true` once per id, so each id is counted once however its duplicates interleave. The hash routing sends every copy of an id to the same worker, so by itself it would never make two workers race on one id; `duplicatesRoutedToDifferentWorkersAreCountedOnce` uses a package-private routing switch that sends both producers' copies to different workers, and exactly one worker gets `true` for each id.
- **Counts by type are exact after the drain.** Each worker adds to its own counter slot, and `countsByType` is read after every worker has exited.
- **Snapshot totals never go down.** A worker's published count only grows, so the sum of one scan is never below the sum of an earlier scan. This follows from each slot growing and would hold for a plain slot-by-slot read too, so the monotonicity tests cannot tell whether the scan is atomic. That the per-worker counts in one `Progress` are from one instant rests on `AtomicSnapshot`'s own contract (example 4), not on a pipeline test.
- **Shutdown loses nothing.** A producer sets its flag after its last `offer`. A worker that reads the flag as true therefore sees every offer, so the look after the flag is final. The wrong order cannot promise this.
- **The pipeline is not lock-free.** A full ring makes its producer wait for the worker (`fullRingBlocksItsProducerAndFrozenWorkerLeavesSplitProducersRunning` shows `trySubmit` refusing and `submit` not returning), and a worker frozen at `worker.beforeProcess.0` stalls the rings it reads. Whether the other workers carry on depends on the producers. That test splits them on purpose (producer 1 sends only to worker 0, producer 0 only to worker 1), so worker 1 still finishes all its events; it fails with a named assertion if `process` is made `synchronized` in a scratch copy. Under the real hash routing the other test, `frozenWorkerStallsEveryProducerUnderHashRouting`, shows both producers soon waiting on worker 0's full ring while worker 1 sits idle at the few events it already had. If a worker dies with an exception, `submit` and `awaitDrained` throw it (`workerFailureReleasesItsProducersAndSurfacesWhileOtherWorkersRun`) instead of leaving producers waiting.

Two limits are honest ones. `SplitOrderedSet` has at most 16,384 buckets, so with about 900,000 distinct ids the lists behind each bucket are about 55 items long, and the set is the slowest stage: 900,000 adds on one thread added 1.3 to 1.5 seconds in a measurement. The set also grows with the number of distinct ids; a real pipeline would expire old ids.

## 8. Run it
```text
java -cp target/classes handbook.ex25_pipeline.Demo
```

Sample output (a real run; the reporter lines and their number differ from run to run, the rest does not):

```text
handbook.seed=-5868968751580104007 (replay with -Dhandbook.seed=-5868968751580104007)
handbook.threads=8, seed -5868968751580104007
== Scenario 1: look for events first, or read done first ==
1 event submitted after the worker's empty check, then done was set
empty check, then done flag: 0 accepted (the event is lost)
done flag, then empty check: 1 accepted
== Scenario 2: a frozen worker stalls its rings; a producer that avoids them carries on ==
worker 0 frozen, its ring full: trySubmit returned false
worker 1 accepted all 1000 of its events meanwhile
pipeline progress: Progress[total=1000, perWorker=[0, 1000]]
== Scenario 3: 4 producers, 2 workers, 1000000 events ==
report: total 0 per worker [0, 0]
report: total 8000 per worker [4000, 4000]
report: total 28000 per worker [12000, 16000]
report: total 62000 per worker [28000, 34000]
report: total 93000 per worker [42000, 51000]
report: total 121000 per worker [56000, 65000]
report: total 145000 per worker [67000, 78000]
report: total 197000 per worker [92000, 105000]
report: total 217000 per worker [102000, 115000]
report: total 254000 per worker [120000, 134000]
report: total 290000 per worker [139000, 151000]
report: total 327000 per worker [157000, 170000]
accepted 900000 of 1000000 events
by type [250000, 200000, 250000, 200000]
sequential run [250000, 200000, 250000, 200000]
OK
```

Notice: the wrong shutdown order loses the one event on a fixed schedule and the right order keeps it; worker 1 accepted every one of its 1000 events while worker 0 was frozen (`total=1000, perWorker=[0, 1000]`); the reporter's totals only grow, in steps of the publish interval; and the final counts equal a sequential run on one thread.

## 9. Common mistakes
- **Checking for an empty ring before reading `done`.** The last events are lost (scenario 1).
- **Treating "each stage is lock-free" as "the pipeline is lock-free".** A full ring and a frozen worker stall their producers, and a producer that waits cannot feed the other workers: with hash routing the whole pipeline soon stops (scenario 2 avoids this only by sending worker 1 events that worker 1 handles).
- **Two threads for one ring.** The ring's single-producer rule is broken; the owner check, which is per ring, throws instead of corrupting the ring.
- **Publishing nothing at exit.** The last events since the previous publication would be missing from the final snapshot; workers publish once more as they leave.
- **Spinning while idle.** Idle workers and waiting producers use `Waiter`: a few spins, then yields, then 1 ms sleeps.

## 10. When to use it
For a few threads and a bounded amount of work, `ExecutorService` with a `ConcurrentHashMap` and `LongAdder` does the same job with less code and is the right default. Per-pair rings pay off when the producers and workers are fixed, the order within one producer matters, and you want no shared queue.

## 11. Try it yourself
1. Make a producer send the same event to two workers (route by producer instead of by id) and check that `accepted` still equals the distinct ids. Why does it?
2. Change `publishEvery` to 1 and watch the reporter lines. What does it cost, and what does the reporter gain?
3. Add a worker that sleeps for 1 ms per event and find the ring size at which a producer starts to wait.
