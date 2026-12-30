# Example 25: Capstone event pipeline

> **Before you start.** Level: capstone. Read first: [example 2](ex02_spsc.md) (ring), [example 4](ex04_snapshot.md) (snapshot), [example 8](ex08_counters.md) (striped counter) and [example 16](ex16_hashset.md) (hash set). Terms used: [progress guarantee](glossary.md#progress-guarantee), [blocking](glossary.md#blocking), [snapshot](glossary.md#snapshot), [stall](glossary.md#stall).

## 1. What you will learn

You will combine four structures from earlier examples into one small analytics pipeline. It takes in events, drops duplicates and counts the rest. You will see why stages that are each wait-free or lock-free do not make a lock-free whole.

**Progress guarantee:** mixed, stage by stage; the pipeline as a whole is *not* lock-free. **AMP chapter:** none of its own.

## 2. The problem

The simple design has one queue between all producers and all workers, one shared counter, and one set behind a lock. Every thread then competes for the same three places. Splitting the work removes these hot spots, but the pieces still have to cooperate. Three questions come up:

- **When may a worker stop?** This is easy to get wrong:

  | Step | Worker | Producer |
  |---|---|---|
  | 1 | looks at the ring: empty | |
  | 2 | | adds its last event |
  | 3 | | says "I am done" |
  | 4 | sees "done" and leaves | |

  The last event stays in the ring forever.
- **How does a reporter read counts that are still changing?**
- **What happens to everyone else when one worker stalls?**

## 3. The idea

Think of a sorting office.

- **Chutes.** Each sender (producer) has a private chute to each clerk (worker). No two senders share a chute.
- **Routing.** A hash of the letter's id decides which clerk gets it.
- **Duplicates.** Every clerk checks each letter against one shared register of ids already seen.
- **Counting.** Each clerk keeps a private tally per letter type.
- **Reporting.** Now and then each clerk writes their total on a shared board. An inspector (the reporter) can read the whole board as one consistent picture.
- **Closing time.** Each sender hangs a "finished" sign on the door. A clerk goes home only after seeing every sign and *then* finding every chute empty.

## 4. Code structure
| Class | Role |
|---|---|
| `EventPipeline` | The pipeline: `trySubmit`, `submit`, `finish`, `start`, `awaitDrained`, `progress`, `accepted`, `countsByType`, `close`. |
| `Workload` | A reproducible stream of events, one in ten a duplicate, each event a pure function of its index (so producer threads share no counter). |
| `Waiter` | How an idle thread waits: a few spins, then yields, then 1 ms sleeps. |
| `Demo` | Three scenarios: the shutdown pitfall, a frozen worker (its producer sends only to the other worker), the full run. |

Shared structures used (`handbook.common.structures`): `SpscRing` (one ring per producer and worker pair, owner checks on), `SplitOrderedSet` (the dedup register), `StripedCounter` (one per event type, one slot per worker), `AtomicSnapshot` (one slot per worker). It also uses `handbook.common.Hook` (points `worker.beforeProcess.W`, `worker.afterProcess.W`, `worker.idle.W`, `producer.ringFull`).

## 5. Code walkthrough
**One event** (`process`). The worker adds the id to the shared set. Exactly one `add` of an id returns `true`. Only then does the worker count the event in its own counter slot. Every `publishEvery` accepted events it writes its total into its own snapshot slot.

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

**Shutdown** (`workerMain`). When a worker finds all its rings empty, it reads every `done` flag. Only if all are true does it look at the rings once more. An empty look *after* "all done" is final. The first branch below is the wrong order, kept for the demo:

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

**Each ring has one producer and one consumer.** Only producer `p` writes to `ring[p][*]`, and only worker `w` reads `ring[*][w]`. The rings check this: a second thread that submits to a ring another thread already uses gets an `IllegalStateException`. The check is per ring, not per producer id. So a second thread with the same producer id is caught only when its event goes to a ring the first thread has used.

**The number accepted equals the number of distinct ids.** `SplitOrderedSet.add` returns `true` once per id, so each id is counted once, however its duplicates interleave. With hash routing all copies of an id go to the same worker, so two workers never race on one id. To test the race anyway, `duplicatesRoutedToDifferentWorkersAreCountedOnce` sends the copies to different workers through a package-private switch. Exactly one worker gets `true` for each id.

**The counts by type are exact after the drain.** Each worker adds to its own counter slot, and `countsByType` is read after every worker has exited.

**The reported totals never go down.** Each worker's published count only grows, so no scan's sum is below an earlier one. A plain slot-by-slot read would have this property too, so the tests for it cannot tell whether the scan is atomic. That all counts in one `Progress` are from one instant rests on `AtomicSnapshot`'s own contract (example 4).

**Shutdown loses nothing.** A producer sets its flag after its last `offer`. A worker that reads the flag as true therefore sees every offer. So the look after the flag is final. The wrong order cannot promise this.

### Why the pipeline is not lock-free

A full ring makes its producer wait for the worker. And a worker frozen at `worker.beforeProcess.0` stalls every ring it reads. What happens to the others depends on the producers:

| Test | Routing | Result while worker 0 is frozen |
|---|---|---|
| `fullRingBlocksItsProducerAndFrozenWorkerLeavesSplitProducersRunning` | split: producer 1 sends only to worker 0, producer 0 only to worker 1 | producer 1 is stuck in `submit`; worker 1 still finishes all its events |
| `frozenWorkerStallsEveryProducerUnderHashRouting` | the real hash routing | both producers soon wait on worker 0's full ring, and worker 1 runs out of events |

The first test fails with a named assertion if `process` is made `synchronized` in a scratch copy.

A worker that dies with an exception does not leave the producers waiting: `submit` and `awaitDrained` throw its exception (`workerFailureReleasesItsProducersAndSurfacesWhileOtherWorkersRun`).

### Two limits

- `SplitOrderedSet` has at most 16,384 buckets. With about 900,000 distinct ids, the list behind each bucket is about 55 items long. The set is the slowest stage: in a measurement, 900,000 adds on one thread took 1.3 to 1.5 seconds.
- The set grows with the number of distinct ids. A real pipeline would expire old ids.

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

What to notice:

- **Scenario 1.** On a fixed schedule, the wrong shutdown order loses the one event, and the right order keeps it.
- **Scenario 2.** Worker 1 accepted all 1000 of its events while worker 0 was frozen.
- **Scenario 3.** The reporter's totals only grow, in steps of the publish interval. The final counts equal a sequential run on one thread.

## 9. Common mistakes
- **Checking for an empty ring before reading `done`.** The last events are lost (scenario 1).
- **Treating "each stage is lock-free" as "the pipeline is lock-free".** A full ring and a frozen worker stall their producers, and a producer that waits cannot feed the other workers. With hash routing the whole pipeline soon stops.
- **Two threads for one ring.** The ring's single-producer rule is broken; the owner check, which is per ring, throws instead of corrupting the ring.
- **Publishing nothing at exit.** The last events since the previous publication would be missing from the final snapshot; workers publish once more as they leave.
- **Spinning while idle.** Idle workers and waiting producers use `Waiter`: a few spins, then yields, then 1 ms sleeps.

## 10. When to use it
For a few threads and a bounded amount of work, `ExecutorService` with a `ConcurrentHashMap` and `LongAdder` does the same job with less code and is the right default. Per-pair rings pay off when the producers and workers are fixed, the order within one producer matters, and you want no shared queue.

## 11. Try it yourself
1. Make a producer send the same event to two workers (route by producer instead of by id) and check that `accepted` still equals the distinct ids. Why does it?
2. Change `publishEvery` to 1 and watch the reporter lines. What does it cost, and what does the reporter gain?
3. Add a worker that sleeps for 1 ms per event and find the ring size at which a producer starts to wait.
