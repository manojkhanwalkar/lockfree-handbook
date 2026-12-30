# Example 5: consensus

> **Before you start.** Level: core. Read first: [example 1](ex01_progress.md). Terms used: [consensus](glossary.md#consensus), [CAS](glossary.md#cas), [fetch-and-add](glossary.md#fetch-and-add), [interleaving and schedule](glossary.md#interleaving), [wait-free](glossary.md#wait-free).

## 1. What you will learn

You will build a one-shot **consensus object**: every thread proposes a value, and every thread gets back the same one of those proposals.

You will build it in three ways: with a two-token queue, with `getAndSet`, and with compare-and-set. You will see why the first two stop at two threads while compare-and-set works for any number. A small explorer then finds a schedule in which a protocol that only reads and writes disagrees.

**Progress guarantee:** wait-free (no loop in any `decide`). **AMP chapter:** 5.

## 2. The problem

Two threads must agree on one value, for example "which of us owns this job". With ordinary reads and writes they might try this: write your proposal, look at the other's, and take the smaller one.

| Step | Thread 1 (proposes 200) | Thread 0 (proposes 100) |
|---|---|---|
| 1 | writes 200 | |
| 2 | looks at the other slot: empty | |
| 3 | decides 200 | |
| 4 | | writes 100 |
| 5 | | looks at the other slot: 200 |
| 6 | | decides 100, the smaller one |

They disagree. Cleverer protocols that only read and write, and never wait, also fail: there is always a bad schedule. A lock would fix it, but then one stalled thread stops the other.

So the question is: **which atomic operations are strong enough to agree without waiting, and for how many threads?**

## 3. The idea

Two people choose a restaurant by phone. Each first writes their pick on a shared whiteboard (**publish**). Then they need one irreversible event that says "you were first" (the **decisive step**). This example builds three such events:

- **Queue:** two tokens wait in a line, WIN in front and LOSE behind it. Whoever takes a token first always gets WIN.
- **`getAndSet`:** a mailbox. Swap your name in and see whose name was there before.
- **Compare-and-set:** a sign-up line where only the first signature counts, and everyone can read it later.

The first person decides their own pick. The other reads the whiteboard and adopts the first person's pick. The order matters: **publish before the decisive step**. Then whoever sees that you won can always find your pick.

**How strong is each event?** Its **consensus number** is the largest number of threads for which it can solve wait-free consensus:

| Operation | Consensus number |
|---|---|
| Read and write | 1: not even two threads |
| Queue, `getAndSet`, fetch-and-add | 2 |
| Compare-and-set | infinity: any number of threads |

These numbers are theorems (Herlihy, 1991). This example shows the *constructions* and some failing protocols. The code proves none of the impossibilities.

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

The three consensus classes use only the JDK and `handbook.common.Hook`, with the pause points `consensus.afterPublish` and `consensus.afterDecide`. The demo and tests also use `Workers`, `StallTest` and `Config`, and the tests `LinChecker` and `History`.

Examples 6 and 7 build on the same idea but do not import this package. They use the shared cell `handbook.common.structures.OneShotCas`, in which the proposal itself is stored by the CAS.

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
2. **Publish.** Put the proposal in our own slot. This CAS from `null` is not a retry loop. It only catches a second call with the same id, which then throws.
3. **Race.** One CAS from `OPEN` to our id. Exactly one thread's CAS succeeds, because the cell never goes back to `OPEN`. That success is the linearization point.
4. The winner returns its own proposal. A loser does **not** retry. The cell holds the winner's id for good, so the loser reads the winner's slot. The winner published before its CAS, so that slot is filled.

**`QueueConsensus` and `SwapConsensus`** have the same shape, with a different decisive step:

```java
Token token = TOKENS[next.getAndIncrement()];
```

```java
int before = first.getAndSet(me);
```

- **Queue:** the thread that draws `WIN` (index 0) wins. The other draws `LOSE` and reads `proposals[1 - me]`.
- **Swap:** a result of `-1` means we were first. Otherwise the result is the first thread's id.

Both steps are unconditional single instructions on x86 (fetch-and-add, exchange), so there is nothing to retry.

Note what the loser of the queue learns: "I lost", and with exactly two threads therefore "the other one won". With three threads it could not tell which of the other two won. That is the intuition behind consensus number 2, not a proof of it.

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

The schedule from section 2, in the explorer's terms (proposals 100 and 200):

```
T1: write prop[1] = 200
T1: read prop[0] -> empty, decide own: 200
T0: write prop[0] = 100
T0: read prop[1] -> 200, decide min(100, 200): 100     200 != 100
```

The same shape explains why publishing *after* the CAS fails: the loser can read the winner's slot in the gap between the winner's CAS and its publish.

## 7. Why it is correct

**Agreement.** The decisive step picks exactly one winner: one token 0, one first swapper, one successful CAS from `OPEN`. The winner returns its own proposal, and every loser returns the winner's.

**Validity.** The decision is always some thread's published proposal.

**Where each call takes effect (linearization points).**

| Class | Linearization point |
|---|---|
| `QueueConsensus` | the `getAndIncrement` |
| `SwapConsensus` | the `getAndSet` |
| `CasConsensus`, winner | its successful CAS |
| `CasConsensus`, loser | its own failed CAS, which comes after the winner's |

So "winner first, then the losers" is a legal order. The tests check this with 2,000 histories per class, against a model in which the first `decide` wins.

**Progress: wait-free.** Each `decide` is a short fixed sequence: one CAS to publish, one decisive step, and at most two reads. (A `CasConsensus` loser reads `winner` and then the winner's slot.) The number of steps does not depend on the number of threads or on the schedule. No step waits for another thread, so a frozen thread delays nobody. The tests freeze a thread before and after the decisive step. A stall test can only refute a claim, and it cannot see a loop between two pause points. That there is no loop you read from the source.

**Why publish first.** If the winner published after its decisive step, a loser could read an empty slot in the gap. This is a mistake in the order of steps, not a memory-ordering effect, so it can show up on any hardware. Several checks look for it:

- `casPublishTooLate` in the explorer finds it in the model.
- `winnerHasPublishedWhenItReachesEachHookPoint` catches it in the real class every time: at both pause points the caller's own slot must already be filled.
- `allThreadsAgreeOnSomeProposal` catches it only by chance, when a loser happens to read in the gap.
- The stall tests catch it only if a pause point falls inside the gap.

**What the demo does not prove.** The explorer shows that *these* read/write protocols have a disagreeing schedule, and that the CAS, swap and queue *models* have none for the inputs tried. Two stronger statements are theorems that no code here proves:

- No read/write protocol can solve two-thread consensus (Loui and Abu-Amara 1987; Herlihy 1991; Fischer, Lynch and Paterson 1985 is the message-passing analogue).
- A queue cannot solve three-thread consensus (Herlihy).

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

What to notice:

- **Scenario 1.** Every round agreed. The wins are spread over the threads, so the race is real.
- **Scenario 2.** The "adopt" protocol disagrees in 4 of 6 schedules. The "minimum" protocol looks safer but still fails in one, which is printed. The CAS, swap and queue protocols never disagree, in 70, 20 and 20 schedules. Publishing after the race fails in 2 of 70.
- **Scenario 3.** A thread frozen after publishing decides the *other* thread's value once it is released. A thread frozen after winning has its own value adopted by the other.

## 9. Common mistakes

- **Taking the decisive step before publishing.** A loser can read an empty slot and decide nothing. The explorer's `casPublishTooLate` shows it; `winnerHasPublishedWhenItReachesEachHookPoint` catches it in the real class.
- **Retrying a failed CAS.** A failed CAS here is the answer ("someone else won"), not an error. Looping would add a loop and gain nothing.
- **Using the two-thread classes with three threads.** They reject ids other than 0 and 1; a third thread cannot tell who won.
- **Calling `decide` twice with the same id.** The object is one-shot; the second call throws `IllegalStateException`.
- **Reading the explorer as a proof.** It shows that this protocol fails, on these inputs. The impossibility for all read/write protocols is a theorem; describe it, do not claim the code proves it.
- **A step with two shared accesses.** The explorer interleaves between steps, not inside them. A step that reads two registers hides bad schedules.

## 10. When to use it

The closest JDK pieces are:

- `AtomicReference.compareAndSet(null, value)`: one-shot "first wins" for any number of threads. It is `CasConsensus` with the proposal stored directly.
- `CompletableFuture.complete`: the first completion wins.

Prefer them in real code. Use these classes to see why examples 6 and 7 build their universal constructions on compare-and-set.

## 11. Try it yourself

1. Change `Protocols.readWriteMin` so that each thread reads the other's slot twice before deciding. Does the explorer still find a disagreeing schedule? Predict the count first.
2. Make `QueueConsensus` accept `me == 2` with a token array of three tokens. What does the loser of ticket 2 know? Write the protocol as steps and describe, in words, why it cannot name the winner.
3. Move the publish in `CasConsensus.decide` to after the CAS and run the tests. Which tests fail, which of them fail on every run, and which only by chance?
