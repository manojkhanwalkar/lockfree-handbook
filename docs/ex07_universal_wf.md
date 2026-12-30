# Example 7: Wait-free universal construction

Package `handbook.ex07_universal_wf`. Source: `WaitFreeUniversal.java`, `Demo.java`.

## 1. What you will learn

You will see how any sequential object (a queue, a map) becomes a concurrent one in which every call finishes after a bounded number of loop iterations, because threads *announce* their work and *help* each other. Progress guarantee: **wait-free** for the log step (see section 7 for the replay). AMP chapter: 6.

## 2. The problem

The lock-free universal construction (example 6) lets one thread propose its own operation again and again. It is always some thread that wins, but it may never be you. To make *every* call finish, the threads that are ahead must carry the slow ones along.

## 3. The idea

Picture a numbered ticket line where each place in the line has an owner: place 1 belongs to thread 1, place 2 to thread 2, and so on around the table (`position mod n`). Before queuing, each thread writes its request on its own note (`announce`). When filling a place, everyone first looks at the note of that place's owner. If the owner has a request that is not in the line yet, everybody puts *that* request in the place, not their own. The owner's turn comes within `n` places, so a request cannot wait longer than that, however slow its thread is.

## 4. Code structure

| Class | Role |
|---|---|
| `WaitFreeUniversal<S, R>` | `apply(me, op)` runs a deterministic `Function<S, R>` on a private copy of the state at its place in the shared log. `lastIterations(me)` reports the loop count of the latest call. A private `Node` holds the operation, a `seq`, `next`, and a `OneShotCas` that decides its successor. |
| `Demo` | Wraps a `TreeMap`, then an `ArrayDeque` with one slow thread, and prints the most iterations any call needed. |

Uses `handbook.common.structures.OneShotCas` (the per-node consensus, shared with example 6) and `handbook.common`: `Hook` (pause points `universal.afterAnnounce`, `universal.afterDecide`), and in the demo `Workers`, `Config`.

## 5. Code walkthrough

**Announce and start.** The node is published before anything else, so helpers can find it.

```java
announce.set(mySlot, mine);
hook.at("universal.afterAnnounce");
...
head.set(mySlot, latest());
```

**The loop.** At most `n + 1` iterations.

```java
while (mine.seq == 0) {
  loops++;
  Node<S, R> before = head.get(mySlot);
  // HELPING: the position being filled is before.seq + 1; its owner is that number mod n.
  ...
  Node<S, R> owner = announce.get(slot((int) ((before.seq + 1) % count)));
  Node<S, R> prefer = owner.seq == 0 ? owner : mine;
  // LINEARIZATION POINT: the node chosen here (whoever proposed it) becomes the successor.
  Node<S, R> after = before.consensus.decide(prefer);
  hook.at("universal.afterDecide");
  ...
  before.next = after;
  after.seq = before.seq + 1;
  head.set(mySlot, after);
}
```

Every thread that reaches `before` proposes the same preferred node if the owner is waiting, so the successor is the owner's node. Writing `next` before `seq` means a thread that sees a position also sees the link to it. Several threads write the same values; the repeats are harmless.

**Replay.** After the loop the thread applies, to its own private state, every log node after the last one it replayed, up to its own, and returns its own result. It keeps the position, so it never replays a node twice.

## 6. Picture it

```
announce[0..n-1] : each thread's pending node        head[0..n-1] : each thread's latest node

log:  [sentinel 1] -> [op 2] -> [op 3] -> [op 4] -> ...
        position 2 is owned by thread 2 (mod n), position 3 by thread 3, ...
```

Two threads, `n = 2`; thread 1 is slow:

```
T0 (fast)                              T1 (slow)
                                       announce[1] = B
                                         ... descheduled ...
announce[0] = A
position 2 is owned by T0: propose A
decide: A wins, seq 2
apply returns
next call: announce[0] = C
position 3 is owned by T1: B waits, so propose B
decide: B wins, seq 3
                                       resumes: sees B.seq != 0, leaves the loop, replays
```

## 7. Why it is correct

*Linearization point:* the successful CAS in the `OneShotCas` of the node that precedes the operation's node. It fixes the node's place; the log order is the order of those decisions, and every thread replays that order on its own copy, so results match a sequential run.

*Progress, the loop:* each iteration is one wait-free consensus call. After thread `i` announces, it reads the highest known node. From there every new position `s` is filled with the pending node of thread `s mod n` if it has one, so within `n` positions position `i`'s turn arrives and its node is chosen by everybody. One more iteration can be spent catching up on a decision made between the announcement and the read, hence `n + 1`. The tests assert that no call exceeds the bound; the demo run showed 9 for `n = 8`.

*Progress, the replay:* this is separate. The replay is wait-free (it takes no locks and waits for nobody) but it is not bounded in `n`: once the node is linearized its length is fixed by how many operations *others* completed since this thread's last call, and a thread that was away a long time replays a lot. Call the whole `apply` wait-free in its shared-memory steps, not bounded in `n` or in elapsed time. An operation that throws stays in the log: replay saves its position first, drops the exception on threads that are not the caller, and rethrows it only to the caller. The one exception is a thread that runs out of stack or memory during the replay: that error is its own, its copy may be half updated, so the error is always passed on and its later calls are refused. (Hardware note: nothing here needs more than a CAS; the guarantee holds on any machine with one.)

*Why one node cannot appear twice:* a node is proposed only while its `seq` is 0, and `seq` is set by every thread that passes the position where the node was decided, before it moves on. A thread that proposes a node just after another thread decided its position finds the cell already decided: `decide` returns the stored winner, not the proposal, so the late proposal is dropped and the node is linked only once, after its predecessor. `seq` is a `long`, so positions do not wrap in any run that fits in memory.

*The announce-then-read order:* the `n + 1` bound relies on announcing before reading the highest position. A test cannot check that order: swapping the two steps still passes every test here, because a call whose node is already in the log needs no iterations and the only gap that could hurt (between the read and the announce) has no pause point. It is a code-review invariant, noted in a comment in `apply`.

*ABA:* nodes are never reused while referenced; garbage collection makes a CAS that sees the same node see the same node.

## 8. Run it

```
java -cp target/classes handbook.ex07_universal_wf.Demo
```

```
handbook.seed=7 (replay with -Dhandbook.seed=7)
handbook.threads=8, seed 7
== A TreeMap, made concurrent with no extra code ==
8 threads put 16000 keys; size 16000
== An ArrayDeque with one slow thread ==
most iterations any call needed: 9 (slow thread: 7; bound n + 1 = 9)
OK
```

Notice that the bound is reached but not passed, and the slow thread needs fewer iterations than the worst call because its calls are often finished by helpers. The numbers depend on the machine. The demo does not run example 6 for a side-by-side count (see `DEVIATIONS.md`).

## 9. Common mistakes

- **Not announcing first.** Without the announcement helpers have nothing to help, and a call can lose every race.
- **Setting `seq` before `next`.** A reader could see a position whose link is still empty and fail on the replay.
- **Proposing a node already in the log.** The same operation would run twice. Check `seq == 0` first.
- **Forgetting the retained log.** An idle thread keeps its old replay position, so the log behind it cannot be collected. Memory grows until every thread has called `apply` again; only then can the garbage collector take the old part of the log. A thread whose copy was closed (section 7) cannot call again, so from then on the log is kept from its position onwards.
- **Non-deterministic operations.** Each thread runs every operation on its own copy; random or time-based operations give different copies.
- **Counting the bound as a time bound.** It limits loop iterations, not the length of the replay.

## 10. When to use it

For learning. Real code uses a purpose-built structure (`ConcurrentLinkedQueue`, `ConcurrentSkipListMap`): every thread here replays every operation, so cost grows with the total work of all threads.

## 11. Try it yourself

1. Change `prefer` so it is always `mine` and run the tests. Which test fails first, and why?
2. Freeze a thread at `universal.afterAnnounce` and show with a later operation that its operation took effect.
3. Make `latest()` return `head.get(slot(0))`. Which assertion breaks, and what does it tell you about why the loop starts from the highest head?
