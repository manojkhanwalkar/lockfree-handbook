# Example 7: Wait-free universal construction

Package `handbook.ex07_universal_wf`. Source: `WaitFreeUniversal.java`, `Demo.java`.

> **Before you start.** Level: advanced. Read first: [example 6](ex06_universal_lf.md). Terms used: [announce](glossary.md#announce), [helping](glossary.md#helping), [consensus](glossary.md#consensus), [wait-free](glossary.md#wait-free), [starvation](glossary.md#starvation).

## 1. What you will learn

You will turn any deterministic single-threaded object (a queue, a map) into a concurrent one in which no call can be starved. Every call finishes after a bounded number of loop iterations, because threads *announce* their work and *help* each other.

**Progress guarantee:** wait-free for the log step; section 7 explains what that means for the replay. **AMP chapter:** 6.

## 2. The problem

In example 6 a thread proposes its own operation for the next place in the log. If it loses, it tries again. Some thread always wins, but it may never be you:

| Place in the log | Fast thread | Slow thread | Winner |
|---|---|---|---|
| 5 | proposes F1 | proposes S | F1 |
| 6 | proposes F2 | proposes S again | F2 |
| 7 | proposes F3 | proposes S again | F3 |
| ... | | | |

If *every* call must finish, the threads that are ahead must carry the slow ones along.

## 3. The idea

Picture a line with numbered places, where each place has an owner who gets priority there. With `n` threads, place `p` belongs to thread `p mod n`.

1. **Announce.** Before you queue, write your request on your own note, where everyone can read it.
2. **Help the owner.** When a place is to be filled, everyone first looks at the note of that place's owner. If the owner has a request that is not in the line yet, everybody proposes *that* request, not their own.
3. **Otherwise propose your own.**

Your own place comes up within `n` places. Then everybody proposes your request. So it cannot wait longer than that, however slow your thread is.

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

If the owner of the place is waiting, every thread that reaches `before` proposes the owner's node, so that node becomes the successor.

Writing `next` before `seq` means that a thread that sees a position also sees the link to it. Several threads may write these fields. They all write the same values, so the repeats are harmless.

**Replay.** After the loop, the thread brings its private copy up to date. It applies every log node after the last one it replayed, up to its own node, and returns its own result. It remembers the position, so it never replays a node twice.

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

**Where a call takes effect (linearization point).** The successful CAS in the `OneShotCas` of the node *before* the operation's node. It fixes the node's place in the log. Every thread replays the log in that order on its own copy, so the results match a sequential run.

**Progress of the loop: at most `n + 1` iterations.** Each iteration is one wait-free consensus call.

1. Thread `i` announces, then reads the highest known node.
2. From there, every new position `s` goes to the pending node of thread `s mod n`, if it has one.
3. Within `n` positions it is thread `i`'s turn, and everybody chooses its node.
4. One more iteration can be spent catching up on a decision made between the announcement and the read. Hence `n + 1`.

The tests assert that no call exceeds the bound. The demo run in section 8 reached 9 with `n = 8`.

**Progress of the replay: wait-free, but not bounded in `n`.** The replay takes no locks and waits for nobody. Once the node has its place, the length of the replay is fixed: it is the number of operations *others* completed since this thread's last call. A thread that was away for a long time replays a lot. So call the whole `apply` wait-free in its shared-memory steps, but not bounded in `n` or in elapsed time. The guarantee needs nothing more from the hardware than a CAS.

**What happens when an operation throws.**

- The operation stays in the log. The replay saves its position first. Threads that merely replay the operation drop the exception; only the caller gets it.
- Running out of stack or memory during a replay is different. That error belongs to the thread it happened to, and its copy may be half updated. So the error is always passed on, and the thread's later calls are refused.

**Why a node cannot appear twice.** A node is proposed only while its `seq` is 0. Every thread that passes the position where the node was decided sets `seq` before it moves on. What if a thread proposes a node just after another thread decided its position? It finds the cell already decided. `decide` returns the stored winner and drops the late proposal. So the node is linked only once, after its predecessor. `seq` is a `long`, so positions do not wrap in any run that fits in memory.

**Announce first, then read.** The bound `n + 1` relies on announcing *before* reading the highest position. No test here can check that order: swapping the two steps still passes every test. A call whose node is already in the log needs no iterations, and the only gap that could hurt has no pause point. So this is a rule to check in code review, and a comment in `apply` says so.

**No ABA problem.** Nodes are never reused while a thread refers to them, so a CAS that sees the same reference sees the same node.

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

What to notice:

- The worst call reaches the bound of 9 but does not pass it.
- The slow thread needs fewer iterations than the worst call, because helpers often finish its calls.

The numbers depend on the machine. The demo does not run example 6 for a side-by-side count (see [`DEVIATIONS.md`](../DEVIATIONS.md)).

## 9. Common mistakes

- **Not announcing first.** Without the announcement helpers have nothing to help, and a call can lose every race.
- **Setting `seq` before `next`.** A reader could see a position whose link is still empty and fail on the replay.
- **Proposing a node already in the log.** The same operation would run twice. Check `seq == 0` first.
- **Forgetting the retained log.** An idle thread keeps its old replay position, so the log from there on cannot be collected. Memory grows until every thread has called `apply` again. A thread whose copy was closed after an error (section 7) cannot call again, so from then on the log is kept from its position onwards.
- **Non-deterministic operations.** Each thread runs every operation on its own copy; random or time-based operations give different copies.
- **Counting the bound as a time bound.** It limits loop iterations, not the length of the replay.

## 10. When to use it

For learning. Real code uses a purpose-built structure (`ConcurrentLinkedQueue`, `ConcurrentSkipListMap`): every thread here replays every operation, so cost grows with the total work of all threads.

## 11. Try it yourself

1. Change `prefer` so it is always `mine` and run the tests. Which test fails first, and why?
2. Freeze a thread at `universal.afterAnnounce` and show with a later operation that its operation took effect.
3. Make `latest()` return `head.get(slot(0))`. Which assertion breaks, and what does it tell you about why the loop starts from the highest head?
