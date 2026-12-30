# Example 14: Kogan–Petrank wait-free queue

Package `handbook.ex14_wfqueue`. Source: `WaitFreeQueue.java`, `Demo.java`. This example goes beyond the textbook (the source is the 2011 PPoPP paper by Kogan and Petrank).

> **Before you start.** Level: advanced. Read first: [example 13](ex13_msqueue.md), which this one extends. Terms used: [announce](glossary.md#announce), [helping](glossary.md#helping), [descriptor](glossary.md#descriptor), [wait-free](glossary.md#wait-free), [slot and thread id](glossary.md#slot-and-thread-id).

## 1. What you will learn

You will turn example 13's queue into a **wait-free** one. Every call finishes within a number of its own steps that depends only on the number of threads, however the other threads are scheduled. The trick has two parts: announce each call in a shared array, and make every thread finish all older announced calls before it returns.

**Progress guarantee:** wait-free, for a fixed set of thread ids and where the hardware's CAS does not retry. **AMP chapter:** beyond AMP.

## 2. The problem

Example 13 is lock-free: some call always finishes. That does not help an unlucky thread:

| Round | Slow thread wants to add S | Fast threads | Who links a node |
|---|---|---|---|
| 1 | reads the last node | read the last node | a fast thread |
| 2 | its CAS failed, reads again | read the last node | a fast thread |
| 3 | its CAS failed, reads again | read the last node | a fast thread |
| ... | | | |

The queue makes progress in every round, and the slow thread never does. It has no bound on its own steps. Wait-freedom removes exactly this: no thread can be [starved](glossary.md#starvation).

## 3. The idea

Picture a bakery where the customers cook.

1. **Take a ticket.** Its number, the *phase*, is one higher than any you can see.
2. **Write your order on the board** (the `state` array), next to your name.
3. **Before you leave, cook every order on the board whose ticket is not newer than yours**, your own included. Go down the board name by name, not by ticket number.

Suppose you are slow. Every customer with a newer ticket must finish your order before leaving. So your order is done after a bounded amount of work, whether you move or not.

The list itself is the same as in example 13: a dummy node at the front, `head` at the dummy, and `tail` at the last node or one behind.

## 4. Code structure

| Class | Role |
|---|---|
| `WaitFreeQueue<T>` | `enqueue(me, item)`, `dequeue(me)`, plus reads for tests and the demo: `isPending(me)`, `lastSteps(me)`, `isTailLagging()`. Private `Node` (value, enqueuer id, `next`, `deqId`) and `Op` (phase, pending, isEnqueue, node), the immutable record in each thread's `state` slot. |
| `Demo` | Freezes an enqueuer right after it announces and shows another thread completing its call, then a concurrent conservation run. |

Uses from `handbook.common`: `Hook` (pause points `wfq.afterPublish`, `wfq.afterLink` and `wfq.step`); the demo also uses `StallTest`, `Workers`, `Conservation`, `Config`. Nothing is imported from example 13; the node and the dummy idea are written again (see `DEVIATIONS.md`).

## 5. Code walkthrough

**Announce, then help.** Both calls start the same way:

```java
long phase = maxPhase() + 1;
...
state.set(slot(me), new Op<>(phase, true, true, new Node<>(item, me)));
hook.at("wfq.afterPublish");
// Step 3: help everything announced up to our ticket, our own call included.
help(me, phase);
```

From the `state.set` on, any thread can finish this call. The record `Op` is the [descriptor](glossary.md#descriptor) that tells them how. `help` scans the array once:

```java
for (int id = 0; id < threads; id++) {
  Op<T> op = state.get(slot(id));
  if (op.pending() && op.phase() <= phase) {
    if (op.isEnqueue()) {
      helpEnqueue(me, id, phase);
    } else {
      helpDequeue(me, id, phase);
    }
  }
}
```

**Enqueue has three steps.** Each is done by whichever thread gets there first:

1. link the node after the last one;
2. mark the owner's `Op` as finished;
3. move `tail`.

Step 1:

```java
if (op.pending()
    && op.phase() <= phase
    && op.isEnqueue()
    && last.next.compareAndSet(null, op.node())) {
  hook.at("wfq.afterLink");
  finishEnqueue();
  return;
}
```

```java
if (last == tail.get() && cur.node() == next) {
  state.compareAndSet(slot(id), cur, new Op<>(cur.phase(), false, true, next));
  tail.compareAndSet(last, next);
}
```

Steps 2 and 3 are the two CASes above, in that order. The `Op` must be marked before `tail` moves. Otherwise a helper could see `tail` already on the new node and the `Op` still pending, and link that same node a second time.

**Dequeue has three steps** too:

1. point the owner's `Op` at the current dummy;
2. claim the dummy by writing the owner's id into it;
3. mark the `Op` as finished and move `head`.

The claim is the decision:

```java
...
first.deqId.compareAndSet(-1, id);
finishDequeue();
```

The caller then reads the item from the node after the removed dummy. If the `Op` has no node, the queue was empty and the result is `null`.

After helping, both calls run `finishEnqueue()` or `finishDequeue()` once more. So `head` and `tail` do not lag behind a call that has returned.

## 6. Picture it

```
state[0] = Op(7, pending,  enqueue, node d)      <- announced, thread 0 frozen
state[1] = Op(8, pending,  enqueue, node e)      <- thread 1 is running

head -> [dummy] -> [a] -> null      tail -> [a]

thread 1 scans: state[0] has phase 7 <= 8, so it links d for thread 0, marks state[0] done,
moves tail; then links its own e:

head -> [dummy] -> [a] -> [d] -> [e] -> null   tail -> [e]
```

Two threads interleaving:

```
T0 enqueue(d)                          T1 enqueue(e)
phase 7, state[0] = Op(7, d)
  ... frozen ...                       phase 8, state[1] = Op(8, e)
                                       help: state[0] pending -> CAS a.next null->d   (LP of T0's call)
                                             mark state[0] finished, tail a->d
                                       help: state[1] pending -> CAS d.next null->e   (LP of T1's call)
                                             mark state[1] finished, tail d->e
resumes: help finds nothing pending, returns
```

## 7. Why it is correct

**Where each call takes effect (linearization points).**

| Call | Linearization point |
|---|---|
| `enqueue` | the successful CAS of the last node's `next`; any thread may run it, always between the call's announcement and its return |
| `dequeue` that returns an item | the successful CAS of `deqId` on the removed dummy |
| `dequeue` that returns `null` | the read of `head.next` as null, in the iteration whose CAS finished the call |

The last read happens after the announcement, because the iteration began with `stillPending`, which saw the call as announced.

**Why items leave in order.** As in example 13, each `next` goes from null to a node once, and `head` moves along the links.

**Progress: wait-free.** The argument has three parts:

1. A call announces itself and then scans `n` slots.
2. Each call it helps needs a few iterations, plus a few more for each other call that is linked or claimed ahead of it.
3. A call returns only when every pending call with a phase not larger than its own is finished. So, by the paper's argument, no other thread gets ahead of a given call more than a bounded number of times. Helping goes in id order, so a newer call with a lower id may still link its own operation first.

The tests assert at most `4n + 8` helping iterations per call. That is a measured margin, not a proof. When all other threads are frozen after announcing, the running thread needs exactly `n` iterations.

**Two limits on the claim.** It holds for a fixed set of ids with one live thread per id. And it counts loop iterations, not allocation or garbage-collection pauses.

## 8. Run it

```
java -cp target/classes handbook.ex14_wfqueue.Demo
```

```
handbook.seed=-7487854585647983796 (replay with -Dhandbook.seed=-7487854585647983796)
handbook.threads=8, seed -7487854585647983796
== Scenario 1: an enqueuer freezes right after announcing ==
thread 0 announced enqueue(frozen) and froze; pending=true
thread 1 enqueued helper; thread 0's call pending=false, steps used by thread 1=2
dequeued in order: frozen, helper
== Scenario 2: 8 threads, 20000 items each ==
taken 160000, left 0, none lost or duplicated; most helping steps in one call: 11
OK
```

What to notice: thread 0's call is finished while thread 0 is still frozen, and its item comes out first. The seed, the thread count and the "most helping steps" figure depend on your machine and run.

## 9. Common mistakes

- **Helping only your own call.** The queue is then merely lock-free; the stall tests catch it, because the frozen threads' calls stay pending.
- **Choosing a phase that is not larger than all announced ones.** Older calls could then be skipped by newer ones.
- **Moving `tail` before marking the `Op` finished.** A helper can link the same node twice.
- **Sharing a thread id.** Two live threads with the same id write one `state` slot and break the argument.
- **Forgetting the memory cost.** `state` keeps each thread's last node, and nodes keep their values, so an idle thread keeps old items reachable. This example notes the leak and does not fix it.

## 10. When to use it

Almost never in application code. `ConcurrentLinkedQueue` is faster in the usual case, and its lock-free guarantee is enough unless you need a hard bound per call, for example in a real-time thread. Use this example to see how helping turns lock-free into wait-free. The price is an `Op` allocation per call and a scan of every slot.

## 11. Try it yourself

1. Change `help` to scan only the caller's own slot and run the tests. Which test fails, and what does its message say?
2. Freeze two threads at `wfq.afterLink` (`maxFrozen` 2). Can the others still finish? Why does the second freeze need a different helper?
3. Make the `state` slots of `WaitFreeQueue` plain adjacent array cells and measure with several threads. What changes?
