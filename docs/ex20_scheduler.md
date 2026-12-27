# Example 20: Work-stealing scheduler

Package `handbook.ex20_scheduler`. Classes: `StealingPool`, `Task`, `TerminationDetector`, `Workloads` (the two demo workloads) and `Demo`. It reuses `handbook.common.structures.WorkStealingDeque` (taught by [example 19](ex19_deque.md)).

## 1. What you will learn

You will build a small fork/join pool. Every worker owns a deque of tasks; it runs its newest task first and, when it has nothing to do, steals the oldest task of a random victim. A parent task never waits for its children: it counts them, and the child that finishes last schedules the parent's continuation. The pool knows when a run is over by counting outstanding units, and the order of that counting is the pitfall of this example. Progress guarantee: **scheduling is lock-free** (the pieces are wait-free where the hardware provides fetch-and-add); task bodies are arbitrary code, and idle workers back off, then sleep 1 ms at a time (measured idle cost in section 8). AMP chapters: 16 and 18.

## 2. The problem

A fork/join program splits work into tasks that split again. Two simple ways to run them go wrong:

- **One shared queue** with a lock: every worker takes the lock for every task, so tiny tasks spend their time waiting for each other.
- **A task that waits for its children** (`join`) blocks the worker thread. With a fixed number of workers, all of them can end up waiting for children that nobody is left to run.

Per-worker deques fix the first problem (example 19). A continuation instead of a wait fixes the second. But then someone has to decide when everything is done, without a lock, and without declaring "done" a moment too early.

## 3. The idea

Think of a kitchen with several cooks. Each cook keeps a pile of tickets on their own counter and works the newest ticket first. A cook with an empty counter takes the *oldest* ticket from a random colleague, which is usually the biggest job. A ticket for "assemble the plate" cannot start before the three ingredient tickets are done, so nobody stands and waits: the plate ticket is simply put on a counter by whoever finishes the last ingredient.

To know when the whole order is done, the kitchen keeps a count of tickets that are on a counter or in a cook's hand. The rule has two halves. A ticket is counted **before** it is put on a counter, so a cook can never finish a ticket nobody counted. And when a cook finishes a ticket that produces a new one (the plate), they count and place the new ticket **first** and cross out the old one **second**. Crossing out first would leave a moment where the count says zero while the plate is still to come.

## 4. Code structure

| Class | Role |
|---|---|
| `StealingPool` | The pool: one daemon thread and one `WorkStealingDeque<Task>` per worker, an inbox for roots, `invoke(root, timeout)`, per-worker `stats()`, `close()`. |
| `Task` | What you subclass: `compute(Forker)` forks children and returns; `onChildrenDone()` is the continuation. Holds the unfinished-parts counter `pending` (1 for its body plus 1 per child) and a link to its parent. |
| `TerminationDetector` | One `AtomicLong` per run: `beforeVisible()` (+1), `afterFinished()` (-1, returns true at zero), `isDone()`. |
| `Workloads` | Parallel merge sort and N-Queens as tasks. |
| `Demo` | The sort, the queens, a failing task, and the termination pitfall forced with a pause point. |

Uses from `handbook.common`: `Backoff` (idle workers and the waiting caller), `Config` (thread count, seeded random victims), `Hook` (pause points `pool.fork.beforePush` and `pool.finish.between`; the deques' own points work too) and `StallTest`, `Workers` in the demo and tests. Uses `common.structures.WorkStealingDeque` and its `Steal` result.

A **unit** is one scheduled piece of work: a task body, or a task's continuation. A task with children is scheduled twice (body, then continuation); a leaf only once.

## 5. Code walkthrough

**fork.** A child is counted twice before it is visible: in its parent's `pending` (so the parent cannot finish without it) and in the run's detector (so the run cannot end). Only then is it pushed on the worker's own deque, where a thief may take it at once.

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

**One unit.** The worker runs the body or the continuation. An exception (any `Throwable`) is recorded as the run's first failure; once a run has failed, later bodies are skipped, but the accounting below still happens, so the count reaches zero and the caller is not left waiting.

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

**Who schedules the continuation.** `pending` starts at 1 (the body). `bodyFinished` takes the body's part away; `completed` takes a child's part away from its parent. Whoever brings a `pending` to zero is the one thread responsible for what comes next: for a task that forked, its continuation; for a leaf, telling its own parent.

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

**The release order.** `next` is the continuation that the unit just produced, or null. It is counted and pushed first; the finished unit is released second. The `else` branch below is the pool; the `if` branch is the broken variant the demo and the tests use (package-private switch `brokenOrder`).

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

**The worker loop and stealing.** Pop the own newest task; if there is none, take a root from the inbox or make one pass over the other workers, starting at a random one, and steal. A steal that returns `Aborted` lost a race, so work exists and the worker does not back off; `Empty` everywhere means it backs off, and after `IDLE_ROUNDS_BEFORE_SLEEP` (1,000) fruitless rounds in a row it sleeps 1 ms at a time until it finds work again (a worker that sleeps notices new work up to about a millisecond late).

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

**Waiting.** `invoke` first turns the timeout into a deadline (saturated at about 146 years, so a huge `Duration` cannot overflow or throw after the run started), claims the task with one CAS (two threads invoking the same root: exactly one wins, the other gets `IllegalStateException`), counts the root, puts it in the inbox and polls `detector.isDone()` (spinning with backoff first, then 1 ms sleeps). The caller never helps run tasks, so it is not one of the workers.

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

- `fork`: the deque push, its volatile write of `bottom`. Before it the child is already counted in `pending` and in the detector.
- "A body is over": its decrement of `pending`. "A child is complete": its decrement of the parent's `pending`. Exactly one decrement reaches zero, so exactly one thread schedules the continuation (never two, never none).
- "A run is finished": the release that brings the detector to zero. It is final only because every unit follows the counting rule: a unit is counted before it is visible, and a finished unit is released after the unit it produced was counted. With that rule the count is at least 1 for as long as any unit is queued, running, or about to be queued by a unit that is still counted.
- Results written by a child are visible to the parent's continuation: the last child's decrement, the push and the pop or steal of the continuation are ordered volatile operations; and visible to the caller of `invoke`, because it reads the detector after the last release.

**Progress, stated carefully.**

- Wait-free where the hardware provides fetch-and-add: `TerminationDetector` (one fetch-and-add), `fork` (two fetch-and-adds and a push, apart from the copy when the deque grows) and the accounting after a unit.
- Lock-free: the worker loop. A steal that returns `Aborted` means another thread's CAS on a deque succeeded. `invoke`'s submission is lock-free (the JDK queue's CAS loop), not wait-free.
- Not covered: task bodies (arbitrary code) and the caller's wait. A continuation cannot run before all children did, so one stuck child holds back its ancestors: that is inherent to fork/join, not a defect of the pool.
- A worker frozen inside a task body holds only that body: every task in its deque stays stealable. The stall test (`workerFrozenInsideTaskBodyDoesNotStopTheOthers`) freezes the root's worker after it forked 300 leaves and requires the other workers to finish them. It was proven honest by wrapping `runUnit` in `synchronized (StealingPool.this)` in a scratch copy: the test then fails with `the other workers did not finish the frozen worker's queued tasks`. It cannot show that the frozen worker's own current task makes progress (nothing can), and a stall test can refute a progress claim but never prove one.

**The deque never overflows at a release.** `release` pushes the continuation without a fallback. A unit came from a pop (one slot freed), a steal or the inbox (the deque was empty then); if it forked children, its continuation exists only after all of them finished, and thieves take the oldest item first, so by then the deque is empty. A `fork` can overflow, because it runs while the body is still holding children in the deque; that is the `maxQueuedPerWorker` limit, and it fails the run cleanly (the counts are taken back).

**Failures.** After each unit the worker clears its interrupt flag (a body that catches `InterruptedException` and restores the flag would otherwise make the idle sleep fail at once, a busy loop, and break the next run's sleeps), and an error inside the accounting itself (for example in a push) is recorded as the run's failure, with the counts taken back, so the worker survives and a failed run cannot poison the next one. The first failure of a run is kept; later bodies and continuations are skipped, but their accounting still runs. So an exception reaches the caller as a `CompletionException` and cannot leave the count above zero. A timeout or an interrupt cancels the run in the same way. A body already running cannot be stopped.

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

- "Tasks run" counts units: bodies and continuations. The totals (382 and 530) are the same on every run; how they are spread over the workers, and the stolen and lost-steal numbers, differ per run. Stolen units are a small part of the total: most tasks are run by the worker that forked them. A "lost steal" is a steal that lost the CAS race for the same item (the `Aborted` result of example 19).
- The demo prints no timings: it does not measure a speed-up, and none is claimed.
- Scenario 4 is forced with the pause point `pool.finish.between` on a one-worker pool, so it prints the same every run. The worker is frozen at the moment the last child has brought the parent's count to zero and the continuation is being scheduled. With the right order the count there is 2 (the finished child and the new continuation) and `invoke` cannot return. With the wrong order it is 0, and `invoke` returns while the continuation has not run.

**What an idle pool costs.** After 1,000 fruitless rounds a worker sleeps 1 ms at a time instead of backing off in microseconds. Measured on an 8-CPU Linux machine (JDK thread CPU time, a 5 s window after 2 s of idleness, two runs): 1 worker 4%, 4 workers 9%, 8 workers 12 to 13% of one core. With backoff only, the same pools used 62% (4 workers) and 124% (8 workers). The number depends on the machine and the JVM, it is not zero, and a sleeping worker notices new work up to about 1 ms late. The JDK's `ForkJoinPool` parks idle workers and uses almost nothing.

## 9. Common mistakes

- **Releasing the finished unit before counting the continuation.** The count touches zero, `invoke` returns early, and the combine step is lost or runs after the caller has read a half-built result. `releasingBeforeCountingTouchesZeroAndInvokeReturnsTooEarly` shows it deterministically, and `countingTheContinuationBeforeReleasingKeepsTheCountAboveZero` fails if the pool takes the broken order.
- **Counting a child after it is visible.** A thief can finish the child before the parent counted it, and the count can reach zero (or go negative) while the parent still forks. `childIsCountedBeforeItBecomesVisible` freezes `fork` between counting and pushing and checks the count (2: the root's body and the child).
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
