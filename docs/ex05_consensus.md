# Example 5: consensus

## 1. What you will learn

You will build a one-shot **consensus object**: every thread proposes a value, and every thread gets back the same one of those proposals. You will build it three ways (a two-token queue, `getAndSet`, and compare-and-set), see why the first two stop at two threads while compare-and-set works for any number, and use a small explorer to find a schedule in which a read/write-only protocol disagrees. Progress guarantee: **wait-free** (no loop in any `decide`). Book chapter: AMP 5 (the relative power of primitive synchronization operations).

## 2. The problem

Suppose two threads must agree on one value, for example "which of us owns this job". With ordinary reads and writes only, there is always a bad schedule: each thread writes its proposal, looks at the other's, and the timing of those two looks decides whether they agree. A lock fixes it, but then one stalled thread stops the other, which is exactly what wait-free code must avoid. The question of this chapter is: which atomic operations are strong enough to agree *without waiting*, and for how many threads?

## 3. The idea

Picture two people choosing a restaurant by phone. Each first writes their pick on a shared whiteboard (**publish**). Then they need one irreversible event that says "you were first". Three such events are built here:

- a bag holding two tokens, WIN and LOSE: take one, and you know where you stand (**queue**);
- a mailbox where you swap your name in and see whose name was there before (**getAndSet**);
- a sign-up line where only the first signature counts and later ones can read it (**compare-and-set**).

The first person decides their own pick. The other reads the whiteboard and adopts the first person's pick. The order matters: **publish before the decisive step**, so whoever sees you won can always find your pick.

The strength of each event is its **consensus number**: the largest number of threads for which it can solve wait-free consensus. Queue, `getAndSet` and fetch-and-add have number 2; compare-and-set has number infinity (Herlihy, 1991). Read/write registers have number 1: they cannot even do it for two threads. Those numbers are theorems; this example shows the *constructions* and one failing protocol, and the code proves none of the impossibilities.

## 4. Code structure

| Class | What it does |
|---|---|
| `Consensus<T>` | The interface: `T decide(int me, T proposal)` and `threads()`. |
| `QueueConsensus<T>` | Two threads. Token array `{WIN, LOSE}` and a `getAndIncrement` index. |
| `SwapConsensus<T>` | Two threads. `getAndSet` of the thread id into one cell. |
| `CasConsensus<T>` | Any number of threads. One CAS on a `winner` cell. |
| `InterleavingExplorer` | Runs every interleaving of a two-thread protocol written as `Step`s and reports the schedules where a property fails. Single-threaded. |
| `Protocols` | The protocols as explicit steps: two read/write protocols (fail), the CAS, swap and queue protocols (pass), and a CAS protocol that publishes too late (fails). |
| `Demo` | Races each object, runs the explorer, freezes a thread. |

It uses `handbook.common.Hook`, `Workers`, `StallTest` and `Config` (demo and tests), and `LinChecker` and `History` (tests). The three consensus classes use only the JDK and `handbook.common.Hook`. All three expose the pause points `consensus.afterPublish` and `consensus.afterDecide` through a `Hook`.

Examples 6 and 7 do not import this package (examples may only import `handbook.common` and their own package). Their log nodes embed a one-shot CAS cell of their own, which is the same idea as `CasConsensus` with the proposal being the node itself, so nothing here moves to `common.structures`.

## 5. Code walkthrough

**`CasConsensus.decide`.** (comments trimmed to `// ...`)

```java
Objects.requireNonNull(proposal, "proposal");
if (me < 0 || me >= proposals.length()) {
  throw new IllegalArgumentException("me out of range: " + me);
}
// ...
if (!proposals.compareAndSet(me, null, proposal)) {
  throw new IllegalStateException("thread " + me + " has already decided");
}
hook.at("consensus.afterPublish");

// ...
boolean won = winner.compareAndSet(OPEN, me);
hook.at("consensus.afterDecide");
if (won) {
  return proposal;
}

// ...
return proposals.get(winner.get());
```

1. Check the arguments. A bad id or a `null` proposal is a caller bug and throws.
2. **Publish.** Put the proposal in our own slot. The CAS from `null` is not a retry loop: it only catches a second call with the same id, and failing it throws.
3. **Race.** One CAS from `OPEN` to our id. Exactly one thread's CAS succeeds, because the cell never goes back to `OPEN`. That success is the linearization point.
4. The winner returns its own proposal. A loser does **not** retry: it knows the cell holds the winner's id for good, so it reads the winner's slot. The winner published before its CAS, so the slot is filled.

**`QueueConsensus` and `SwapConsensus`** have the same shape, with a different decisive step:

```java
Token token = TOKENS[next.getAndIncrement()];
```

```java
int before = first.getAndSet(me);
```

For the queue the thread that draws `WIN` (index 0) wins and the other draws `LOSE` and reads `proposals[1 - me]`. For swap, a result of `-1` means we were first; otherwise the result is the first thread's id. Both are unconditional single instructions (fetch-and-add, exchange on x86), so there is nothing to retry. Note what the loser learns: "I lost" and, with exactly two threads, "so the other one won". With three threads a loser of the queue could not tell which of the other two won. That is the intuition behind consensus number 2, not a proof of it.

**The explorer.** A protocol is two lists of steps over one state. The explorer builds every merge that keeps each thread's order:

```java
void extend(int position, int done0, int done1) {
  if (position == schedule.length) {
    runSchedule();
    return;
  }
  if (done0 < threads.get(0).size()) {
    schedule[position] = 0;
    extend(position + 1, done0 + 1, done1);
  }
  if (done1 < threads.get(1).size()) {
    schedule[position] = 1;
    extend(position + 1, done0, done1 + 1);
  }
}
```

and for each complete schedule runs the steps on a fresh state and tests agreement and validity. A step is meant to be **one** shared access; that is a convention the explorer cannot check.

**A protocol as steps** (the CAS protocol; the first step publishes, steps 3 and 4 do nothing for the winner):

```java
new Step<>(
    "CAS(winner, none, " + me + ")",
    r -> {
      if (r.cell == NONE) {
        r.cell = me;
        r.decision[me] = r.input[me];
      }
    }),
```

## 6. Picture it

The CAS version with three threads (thread 2 wins):

```
proposals  [ 0:a ][ 1:b ][ 2:c ]     winner = OPEN

thread 2:  publish c ........ CAS(OPEN -> 2) succeeds -> returns c
thread 0:  publish a ........ CAS(OPEN -> 0) fails -> read winner (2) -> proposals[2] -> c
thread 1:  publish b ........ CAS(OPEN -> 1) fails -> read winner (2) -> proposals[2] -> c

after:     winner = 2, everyone returned c
```

The disagreeing schedule of the read/write "decide the minimum" protocol (proposals 100 and 200). Thread 1 runs completely before thread 0 starts, so it sees an empty slot and keeps 200, while thread 0 then sees 200 and takes the smaller value, 100:

```
T1: write prop[1] = 200
T1: read prop[0] -> empty, decide own: 200
T0: write prop[0] = 100
T0: read prop[1] -> 200, decide min(100, 200): 100     200 != 100
```

The same shape explains why publishing *after* the CAS fails: the loser can read the winner's slot in the gap between the winner's CAS and its publish.

## 7. Why it is correct

- **Agreement.** The decisive step picks exactly one winner (one token 0, one first swapper, one successful CAS from `OPEN`). The winner returns its own proposal, and every loser returns the winner's proposal.
- **Validity.** The decision is always some thread's published proposal.
- **Linearization points.** `QueueConsensus`: the `getAndIncrement`. `SwapConsensus`: the `getAndSet`. `CasConsensus`: the successful CAS for the winner; a loser linearizes at its own (failed) CAS, which is after the winner's, so the order "winner, then losers" is a legal one-shot history. The tests check this with the linearizability checker against a model in which the first decide wins (2,000 histories per class).
- **Wait-free.** Each `decide` is a fixed sequence of at most a compare-and-set, a fetch-and-add / swap / CAS and two reads (a `CasConsensus` loser reads `winner` and then the winner's slot). There is no loop and no step waits for another thread, so a frozen thread cannot delay the others. The tests freeze a thread before and after the decisive step. A stall test can only refute a claim, and it cannot see a loop between two hook points; that `decide` has no loop is read from the source. For an honest bound: the count is a constant that does not depend on the number of threads or on scheduling.
- **Why publish first.** If the winner published after its decisive step, a loser could read the empty slot. The explorer's `casPublishTooLate` finds it in the model. In the real class the test `winnerHasPublishedWhenItReachesEachHookPoint` catches it deterministically (at both hook points the caller's own slot must already be filled), and `allThreadsAgreeOnSomeProposal` catches it by chance on any hardware (a loser reads a null slot), because late publishing is a source-level interleaving bug, not a memory-ordering one. The stall tests catch it only if a hook happens to fall inside the window between the CAS and the late publish.
- **What the demo does not prove.** The explorer shows that *these* read/write protocols have a disagreeing schedule, and that the CAS, swap and queue *models* have none for the inputs tried. "No read/write protocol can solve two-thread consensus" is a theorem (Loui and Abu-Amara 1987; Herlihy 1991; Fischer, Lynch and Paterson 1985 is the message-passing analogue). Likewise "a queue cannot solve three-thread consensus" is Herlihy's theorem; no code here proves it.
- **What catches a late publish.** Publishing after the decisive step is an interleaving bug visible in the source (the slots are atomic, so no hardware reordering is involved). The concurrent agreement test can catch it on any hardware when a loser reads the winner's slot inside the window, but only probabilistically; the deterministic catch is the hook-point test above. The stall tests catch it only when a hook falls inside the window.

## 8. Run it

```
java -cp target/classes handbook.ex05_consensus.Demo
```

Sample output (the seed, thread count and win counts differ per run):

```
handbook.seed=-3240212552600652968 (replay with -Dhandbook.seed=-3240212552600652968)
handbook.threads=8, seed -3240212552600652968
== Scenario 1: race each consensus object, 5000 rounds ==
QueueConsensus (2 threads): 5000 rounds, all agreed; wins by thread [2133, 2867]
SwapConsensus (2 threads): 5000 rounds, all agreed; wins by thread [2511, 2489]
CasConsensus (8 threads): 5000 rounds, all agreed; wins by thread [637, 596, 656, 576, 630, 637, 597, 671]
== Scenario 2: every interleaving of a two-thread protocol ==
read/write, adopt the other's value: 4 of 6 schedules disagree
read/write, decide the minimum: 1 of 6 schedules disagree
  the disagreeing schedule of the minimum protocol:
    T1: write prop[1]
    T1: read prop[0], decide
    T0: write prop[0]
    T0: read prop[1], decide
    final state: prop=[100,200] cell=-1 decisions=[100,200]
CAS protocol: 0 of 70 schedules disagree
swap protocol: 0 of 20 schedules disagree
queue protocol: 0 of 20 schedules disagree
CAS, but publishing after the race: 2 of 70 schedules disagree
Note: this shows that THESE read/write protocols fail. That no read/write protocol can work is a theorem; this program does not prove it.
== Scenario 3: a thread frozen inside the object ==
frozen at consensus.afterPublish: thread 1 decided from-1, thread 0 (after release) decided from-1
frozen at consensus.afterDecide: thread 1 decided from-0, thread 0 (after release) decided from-0
OK
```

Notice: every round agreed, and wins are spread over the threads, so the race is real. The explorer finds 4 of 6 schedules disagreeing for the "adopt" protocol, and exactly one for the "minimum" protocol, which looks safer but is not; it prints that schedule. The CAS, swap and queue protocols have 0 disagreements in 70, 20 and 20 schedules, while publishing after the race fails in 2 of 70. In scenario 3, the thread frozen after publishing decides the *other* thread's value after the release, and a thread frozen after winning has its own value adopted by the other.

## 9. Common mistakes

- **Taking the decisive step before publishing.** A loser can read an empty slot and decide nothing. The explorer's `casPublishTooLate` shows it; `winnerHasPublishedWhenItReachesEachHookPoint` catches it in the real class.
- **Retrying a failed CAS.** A failed CAS here is the answer ("someone else won"), not an error. Looping would add a loop and gain nothing.
- **Using the two-thread classes with three threads.** They reject ids other than 0 and 1; a third thread cannot tell who won.
- **Calling `decide` twice with the same id.** The object is one-shot; the second call throws `IllegalStateException`.
- **Reading the explorer as a proof.** It shows that this protocol fails, on these inputs. The impossibility for all read/write protocols is a theorem; describe it, do not claim the code proves it.
- **A step with two shared accesses.** The explorer interleaves between steps, not inside them. A step that reads two registers hides bad schedules.

## 10. When to use it

The closest JDK pieces are `AtomicReference.compareAndSet(null, value)` (one-shot "first wins" for any number of threads, which is `CasConsensus` with the proposal stored directly) and `CompletableFuture.complete` (first completion wins). Prefer them in real code. Use these classes to see why compare-and-set is the primitive the universal constructions of examples 6 and 7 are built on.

## 11. Try it yourself

1. Change `Protocols.readWriteMin` so that each thread reads the other's slot twice before deciding. Does the explorer still find a disagreeing schedule? Predict the count first.
2. Make `QueueConsensus` accept `me == 2` with a token array of three tokens. What does the loser of ticket 2 know? Write the protocol as steps and describe, in words, why it cannot name the winner.
3. Move the publish in `CasConsensus.decide` to after the CAS and run the tests. Which test fails first, and why does the large agreement test not notice on your machine?
