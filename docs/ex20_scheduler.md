# Example 20: Work-stealing scheduler

Package `handbook.ex20_scheduler`. Classes: `StealingPool`, `Task`, `TerminationDetector`, `Workloads` (the two demo workloads) and `Demo`. It reuses `handbook.common.structures.WorkStealingDeque` (taught by [example 19](ex19_deque.md)).

> **Before you start.** Level: advanced. Read first: [example 19](ex19_deque.md), the deque each worker uses. Terms used: [fetch-and-add](glossary.md#fetch-and-add), [lock-free](glossary.md#lock-free), [backoff](glossary.md#backoff), [pause point](glossary.md#pause-point), [stall test](glossary.md#stall-test).

## 1. What you will learn

You will build a small fork/join pool: a task may split into child tasks, and the results are combined when all children are done.

- Every worker owns a deque of tasks and runs its newest task first. With nothing to do, it steals the oldest task of a random victim.
- A parent never waits for its children. It counts them, and the child that finishes last schedules the parent's **continuation**, the step that combines the results.
- The pool knows that a run is over by counting outstanding work. The order of that counting is the pitfall of this example.

**Progress guarantee:** scheduling is lock-free, and its pieces are wait-free where the hardware provides fetch-and-add. Task bodies are arbitrary code and are not covered. Idle workers back off and then sleep 1 ms at a time (section 8 gives the measured cost). **AMP chapters:** 16 and 18.

## 2. The problem

A fork/join program splits work into tasks that split again. Two simple ways to run them go wrong:

- **One shared queue** with a lock: every worker takes the lock for every task, so tiny tasks spend their time waiting for each other.
- **A task that waits for its children** (`join`) blocks the worker thread. With a fixed number of workers, all of them can end up waiting for children that nobody is left to run.

Per-worker deques fix the first problem (example 19). A continuation instead of a wait fixes the second. But then someone must decide when *everything* is done, without a lock. That is easy to get wrong. Suppose a counter holds the number of outstanding pieces of work, and the last child finishes:

| Step | Worker | Count | Caller |
|---|---|---|---|
| 1 | the last child is running | 1 | waits for zero |
| 2 | child finished: subtract 1 | **0** | |
| 3 | | 0 | sees zero, returns: "all done" |
| 4 | schedules the parent's continuation: add 1 | 1 | already gone |

The caller left before the results were combined.

## 3. The idea

Think of a kitchen with several cooks.

- Each cook keeps a pile of tickets and works the newest one first.
- A cook with no tickets takes the *oldest* ticket from a random colleague, which is usually the biggest job.
- The ticket "assemble the plate" cannot start before three ingredient tickets are done. Nobody stands and waits for that. Whoever finishes the last ingredient puts the plate ticket on their own pile.

To know when the whole order is done, the kitchen counts the tickets that are on a pile or in a cook's hand. Two rules keep the count honest:

1. **Count a ticket before you put it on a pile.** Otherwise a colleague could finish a ticket that nobody counted.
2. **Count the new ticket before you cross out the old one.** When the last ingredient is done, first count and place the plate ticket, then cross out the ingredient. The other way round, the count is zero for a moment while the plate is still to come.

## 4. Code structure

| Class | Role |
|---|---|
| `StealingPool` | The pool: one daemon thread and one `WorkStealingDeque<Task>` per worker, an inbox for roots, `invoke(root, timeout)`, per-worker `stats()`, `close()`. |
| `Task` | What you subclass: `compute(Forker)` forks children and returns; `onChildrenDone()` is the continuation. Holds the unfinished-parts counter `pending` (1 for its body plus 1 per child) and a link to its parent. |
| `TerminationDetector` | One `AtomicLong` per run: `beforeVisible()` (+1), `afterFinished()` (-1, returns true at zero), `isDone()`. |
| `Workloads` | Parallel merge sort and N-Queens as tasks. |
| `Demo` | The sort, the queens, a failing task, and the termination pitfall forced with a pause point. |

From `handbook.common` it uses `Backoff` (idle workers and the waiting caller), `Config` (thread count, seeded random victims) and `Hook`. The pause points are `pool.invoke.beforeClaim`, `pool.fork.beforePush`, `pool.finish.beforePush` and `pool.finish.between`; those of the deques work too. The demo and tests add `StallTest` and `Workers`.

A **unit** is one scheduled piece of work: a task body, or a task's continuation. A task with children is scheduled twice (body, then continuation); a leaf only once.

## 5. Code walkthrough

**fork.** Before a child is visible, it is counted in two places:

- in its parent's `pending`, so the parent cannot finish without it;
- in the run's detector, so the run cannot end.

Only then is it pushed on the worker's own deque, where a thief may take it at once.

```java
    public void fork(Task child) {
      ...
      Run run = parent.run;
      if (!child.claim(run)) {
        throw new IllegalStateException("task was already forked or invoked");
      }
      child.parent = parent;
      parent.forked = true;
      // Count the child twice over BEFORE it is visible: ...
      parent.pending.incrementAndGet();
      run.detector.beforeVisible();
      hook.at("pool.fork.beforePush");
      try {
        // The push publishes the child; a thief may run and finish it at once.
        deque.push(child);
      } catch (Throwable failed) {
        // Not scheduled (deque full, or any Error): take the counts back. ...
        run.detector.afterFinished();
        parent.pending.decrementAndGet();
        ...
        throw failed;
      }
    }
```

**One unit.** The worker runs the body or the continuation. Any `Throwable` is recorded as the run's first failure. Once a run has failed, later bodies are skipped, but the accounting below still happens. So the count reaches zero and the caller is not left waiting.

```java
    private void runUnit(Task unit) {
      Run run = unit.run;
      unitsRun++;
      boolean continuation = unit.phase == Task.Phase.CONTINUATION;
      ...
      if (run.failure.get() == null) {
        try {
          if (continuation) {
            unit.onChildrenDone();
          } else {
            current = unit;
            unit.compute(this);
          }
        } catch (Throwable t) {
          // Throwable on purpose: ...
          run.fail(t);
        } finally {
          current = null;
          // A body that caught an interrupt and restored the flag must not leak it: ...
          Thread.interrupted();
        }
      }
      // The accounting must not kill the worker or skip the release, whatever is thrown: ...
      // (bodyFinished and completed only touch atomics and fields, so they cannot throw.)
      Task next = continuation ? completed(unit) : bodyFinished(unit);
      try {
        release(run, next);
      } catch (Throwable t) {
        run.fail(t);
      }
    }
```

**Who schedules the continuation.** `pending` starts at 1, for the body. `bodyFinished` takes the body's part away. `completed` takes a child's part away from its parent. Whoever brings a `pending` to zero is the one thread responsible for what comes next:

- for a task that forked: its continuation;
- for a leaf: telling its own parent.

```java
    private Task bodyFinished(Task task) {
      if (task.pending.decrementAndGet() != 0) {
        return null;
      }
      if (!task.forked) {
        // A leaf: nothing to combine, so the task is complete.
        return completed(task);
      }
      // Every child finished before the body did, and this thread is the last one to look.
      task.phase = Task.Phase.CONTINUATION;
      return task;
    }

    private Task completed(Task task) {
      Task parent = task.parent;
      if (parent == null) {
        // The root: the run ends when the detector reaches zero.
        return null;
      }
      ...
      if (parent.pending.decrementAndGet() != 0) {
        return null;
      }
      parent.phase = Task.Phase.CONTINUATION;
      return parent;
    }
```

**The release order.** `next` is the continuation that the unit just produced, or null. It is counted and pushed first; the finished unit is released second. That is the `else` branch below. The `if` branch is the broken variant, which only the demo and the tests switch on (`brokenOrder`).

```java
    private void release(Run run, Task next) {
      if (brokenOrder) {
        // WRONG ORDER (teaching only): release first, schedule second.
        run.detector.afterFinished();
        if (next != null) {
          hook.at("pool.finish.between");
          run.detector.beforeVisible();
          deque.push(next);
        }
      } else {
        try {
          if (next != null) {
            // Count the continuation before it is visible, so a thief cannot finish it uncounted.
            run.detector.beforeVisible();
            try {
              hook.at("pool.finish.beforePush");
              deque.push(next);
            } catch (Throwable t) {
              // Not scheduled: take the count back (this unit still holds the run above zero).
              run.detector.afterFinished();
              throw t;
            }
            hook.at("pool.finish.between");
          }
        } catch (Throwable t) {
          // Record the failure BEFORE the release below can bring the count to zero, ...
          run.fail(t);
        } finally {
          // Only now release the finished unit, even if scheduling threw: ...
          run.detector.afterFinished();
        }
      }
    }
```

**The worker loop and stealing.** A worker looks for work in this order:

1. Pop its own newest task.
2. Take a root task from the inbox.
3. Make one pass over the other workers, starting at a random one, and try to steal.

An `Aborted` steal lost a race, so work exists and the worker does not back off. If every deque was `Empty`, it backs off. After 1,000 fruitless rounds in a row (`IDLE_ROUNDS_BEFORE_SLEEP`) it sleeps 1 ms at a time until it finds work again.

```java
        switch (victim.deque.steal()) {
          case Steal.Stolen<Task> stolen -> {
            unitsStolen++;
            return stolen.item();
          }
          // Someone else took the item we aimed at: ...
          case Steal.Aborted<Task> aborted -> {
            stealsAborted.incrementAndGet();
            sawAbort = true;
          }
          case Steal.Empty<Task> empty -> {}
        }
```

**Waiting.** The caller of `invoke` does four things:

1. It turns the timeout into a deadline. The deadline is capped at about 146 years, so a huge `Duration` cannot overflow or throw after the run has started.
2. It claims the root task with one CAS. If two threads invoke the same root, exactly one wins, and the other gets an `IllegalStateException`.
3. It counts the root and puts it in the inbox.
4. It polls `detector.isDone()`, first spinning with backoff, then with 1 ms sleeps.

The caller never helps to run tasks, so it is not one of the workers.

## 6. Picture it

A merge sort of 8 elements with a cutoff of 2 (tasks `S[lo,hi)`; the root is counted in the detector as unit 1):

```
S[0,8)  body: forks S[0,4) and S[4,8), returns            pending(S[0,8)) = 1 + 2 = 3, then 2
          S[0,4) body forks S[0,2), S[2,4)                 pending(S[0,4)) = 3, then 2
            S[0,2) leaf  -> completed -> pending(S[0,4)) = 1
            S[2,4) leaf  -> completed -> pending(S[0,4)) = 0: this thread schedules S[0,4)'s continuation
          S[0,4) continuation: merge [0,2) and [2,4)       -> completed -> pending(S[0,8)) = 1
          S[4,8) ... the same way                           -> pending(S[0,8)) = 0: schedules S[0,8)'s continuation
S[0,8)  continuation: merge [0,4) and [4,8)                 -> root: nothing to tell; the detector reaches zero
```

Two workers, the last two units of a run (right order). `D` is the detector count, `K` the continuation of the parent `P`:

```
worker A: finishes child C1                          worker B: finishes child C2 (last)
  pending(P) 2 -> 1                                    pending(P) 1 -> 0: B owns K
                                                       count K:  D = 2 (C2, K)
                                                       push K
                                                       release C2: D = 1 (K)
worker A or B pops/steals K, runs it
  release K: D = 0  -> invoke sees zero and returns
```

With the wrong order, B releases C2 first and D reaches 0 while K is not yet counted: `invoke` can return with K still to run.

## 7. Why it is correct

**What each step decides (linearization points).**

| Event | Takes effect at |
|---|---|
| `fork` | the deque push, that is, its volatile write of `bottom`; the child is already counted in both places |
| a body is over | its decrement of `pending` |
| a child is complete | its decrement of the parent's `pending` |
| the run is finished | the release that brings the detector to zero |

**The continuation runs exactly once.** Exactly one decrement brings `pending` to zero. So exactly one thread schedules the continuation, never two and never none.

**Zero really means finished.** A unit is counted before it is visible. A finished unit is released only after the unit it produced was counted. So the count is at least 1 as long as any unit is queued, running, or about to be queued by a unit that is still counted.

**Results are visible where they are needed.** The last child's decrement, the push of the continuation and its pop or steal are ordered volatile operations. So the continuation sees what the children wrote. The caller of `invoke` sees the results because it reads the detector after the last release.

### Progress, stated carefully

- **Wait-free where the hardware provides fetch-and-add:** `TerminationDetector` (one fetch-and-add), `fork` (two fetch-and-adds and a push, apart from the copy when the deque grows), and the accounting after a unit.
- **Lock-free:** the worker loop, because a steal that returns `Aborted` means that another thread's CAS on a deque succeeded. Submitting through `invoke` is lock-free too, not wait-free: the JDK queue it uses has a CAS loop.
- **Not covered:** task bodies and the caller's wait. A continuation cannot run before all children did, so one stuck child holds back its ancestors. That is inherent to fork/join, not a defect of the pool.

A worker frozen inside a task body holds only that body; every task in its deque can still be stolen. The stall test `workerFrozenInsideTaskBodyDoesNotStopTheOthers` freezes the root's worker after it forked 300 leaves and requires the other workers to finish them. To check the test itself, `runUnit` was wrapped in `synchronized (StealingPool.this)` in a scratch copy. The test then failed with `the other workers did not finish the frozen worker's queued tasks`. The test cannot show that the frozen worker's own task makes progress; nothing can. And a stall test can refute a progress claim but never prove one.

### Limits and failures

**The deque never overflows at a release.** `release` pushes the continuation without a fallback, and that is safe:

- A unit that was popped freed one place. A unit that was stolen or came from the inbox arrived when the worker's deque was empty.
- Suppose the unit is a body that forked children, and it is this unit that must push the continuation. Then all its children finished while the body was still running, so other workers must have stolen them. Thieves take the oldest item first, so everything older is gone too, and the deque is empty.

A `fork` can overflow, because it runs while the body still has children in the deque. That is the limit `maxQueuedPerWorker`. It fails the run cleanly: the counts are taken back.

**A failure ends the run, not the pool.**

- The first failure of a run is kept. Later bodies and continuations are skipped, but their accounting still runs. So the exception reaches the caller as a `CompletionException`, and the count cannot stay above zero.
- An error inside the accounting itself, for example in a push, is recorded as the run's failure too, with the counts taken back. The worker survives, and the next run is not affected.
- After each unit the worker clears its interrupt flag. Otherwise a body that restores the flag would make every idle sleep fail at once: a busy loop, also in the next run.
- A timeout or an interrupt cancels the run in the same way. A body that is already running cannot be stopped.

## 8. Run it

```
java -cp target/classes handbook.ex20_scheduler.Demo
```

```
handbook.seed=2379451422237041949 (replay with -Dhandbook.seed=2379451422237041949)
handbook.threads=8, seed 2379451422237041949
== Scenario 1: parallel merge sort of 1,000,000 integers ==
sorted; identical to Arrays.sort
  worker 0: tasks run 76, stolen 5, lost steals 0
  worker 1: tasks run 32, stolen 2, lost steals 1
  worker 2: tasks run 73, stolen 6, lost steals 0
  worker 3: tasks run 44, stolen 4, lost steals 1
  worker 4: tasks run 38, stolen 2, lost steals 1
  worker 5: tasks run 31, stolen 3, lost steals 0
  worker 6: tasks run 37, stolen 3, lost steals 0
  worker 7: tasks run 51, stolen 4, lost steals 1
  total: tasks run 382, stolen 29
== Scenario 2: N-Queens, N = 10 ==
solutions: 724
  worker 0: tasks run 127, stolen 12, lost steals 0
  worker 1: tasks run 12, stolen 4, lost steals 1
  worker 2: tasks run 221, stolen 5, lost steals 0
  worker 3: tasks run 55, stolen 12, lost steals 0
  worker 4: tasks run 59, stolen 6, lost steals 0
  worker 5: tasks run 26, stolen 6, lost steals 0
  worker 6: tasks run 6, stolen 1, lost steals 0
  worker 7: tasks run 24, stolen 8, lost steals 0
  total: tasks run 530, stolen 54
== Scenario 3: a task that throws ==
the caller got: java.lang.IllegalArgumentException: boom from a child
the pool still works: 8 queens have 92 solutions
== Scenario 4: count before you release, or the count touches zero ==
count first, release second: outstanding units at the gap = 2; invoke returned early: false
release first, count second: outstanding units at the gap = 0; invoke returned early: true; continuation had run: false
OK
```

What to notice:

- "Tasks run" counts units: bodies and continuations. The totals (382 and 530) are the same on every run. How they are spread over the workers differs, and so do the stolen and lost-steal numbers.
- Stolen units are a small part of the total: most tasks are run by the worker that forked them. A "lost steal" is the `Aborted` result of example 19.
- The demo prints no timings: it does not measure a speed-up, and none is claimed.
- Scenario 4 is forced with the pause point `pool.finish.between` on a one-worker pool, so it prints the same every run. The worker is frozen when the last child has finished and the continuation is being scheduled. With the right order the count there is 2 (the finished child and the new continuation), and `invoke` cannot return. With the wrong order it is 0, and `invoke` returns while the continuation has not run.

**What an idle pool costs.** Measured on an 8-CPU Linux machine (JDK thread CPU time over 5 s, after 2 s of idleness, two runs), in percent of one core:

| Workers | With the 1 ms sleeps | With backoff only |
|---|---|---|
| 1 | 4% | not measured |
| 4 | 9% | 62% |
| 8 | 12 to 13% | 124% |

The numbers depend on the machine and the JVM. The cost is not zero, and a sleeping worker notices new work up to about 1 ms late. The JDK's `ForkJoinPool` parks idle workers and uses almost nothing.

## 9. Common mistakes

- **Releasing the finished unit before counting the continuation.** The count touches zero and `invoke` returns early. The combine step is lost, or it runs after the caller has read a half-built result. `releasingBeforeCountingTouchesZeroAndInvokeReturnsTooEarly` shows this every time. `countingTheContinuationBeforeReleasingKeepsTheCountAboveZero` fails if the pool takes the broken order.
- **Counting a child after it is visible.** A thief can finish the child before the parent counted it. The count can then reach zero, or go negative, while the parent still forks. `childIsCountedBeforeItBecomesVisible` freezes `fork` between counting and pushing and checks the count (2: the root's body and the child).
- **Letting a task body wait for its children.** With a fixed number of workers every worker can end up waiting. Fork and return; combine in `onChildrenDone`.
- **Forgetting the accounting on failure.** Skipping the decrements when a task throws leaves the count above zero and the caller waiting for ever. The pool catches `Throwable` and keeps the accounting; `exceptionInChildReachesTheCallerAndThePoolKeepsWorking` and `errorInTaskReachesTheCallerToo` check it, each with a timeout.
- **Forking after the body returned, or from another thread.** `fork` throws `IllegalStateException`: the deque has one owner.
- **Reusing a task object.** A task is single use; `fork` and `invoke` reject a second use.
- **Calling `invoke` from inside a task.** The caller polls and does not run tasks, so a task that invokes and waits can block a worker; use `fork`.

## 10. When to use it

The JDK's `ForkJoinPool` is this idea, much more developed: it also lets a worker run tasks while it waits (`join`), parks idle workers instead of polling, and cancels and tracks tasks. Prefer it in real code. Use this example to see the counting rule and the continuation hand-over in a few hundred lines, or when you need a scheduler whose termination rule you want to read and test.

## 11. Try it yourself

1. In `release`, set `brokenOrder` for the whole pool (use the package-private constructor) and run the merge sort. Run it a few times: does the sort ever come out wrong? Which window must the caller hit, and why does the demo's scenario 4 show the problem every time?
2. Add a `fork` of a child from `onChildrenDone`. What breaks, and why does `Forker` exist only during `compute`?
3. Replace the random victim choice with "always worker 0 first". Run the queens with 8 workers and compare the stolen counts.
