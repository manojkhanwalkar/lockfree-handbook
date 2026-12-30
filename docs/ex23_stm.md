# Example 23: software transactional memory

> **Before you start.** Level: advanced. Read first: [example 11](ex11_treiber.md); [example 4](ex04_snapshot.md) helps with consistent views. Terms used: [obstruction-free](glossary.md#obstruction-free), [livelock](glossary.md#livelock), [descriptor](glossary.md#descriptor), [snapshot](glossary.md#snapshot), [linearization point](glossary.md#linearization-point).

## 1. What you will learn

You will build a small software transactional memory (STM). A block of code reads and writes several shared objects, and either all of its writes happen at once or none do.

**Progress guarantee:** obstruction-free. A transaction that runs alone finishes; two can keep aborting each other. **AMP chapter:** 20.

## 2. The problem

A thread moves 10 from account A to account B while an auditor adds up both. Each account is changed with its own CAS:

| Step | Transfer | Auditor | A | B |
|---|---|---|---|---|
| 1 | | | 60 | 40 |
| 2 | A: 60 → 50 | | 50 | 40 |
| 3 | | reads A = 50 and B = 40: total **90** | 50 | 40 |
| 4 | B: 40 → 50 | | 50 | 50 |

The true total was always meant to be 100.

Locks can fix this, at a price. With one lock per account you must always lock in a fixed order, and a stalled holder blocks everyone who needs that account. One lock around everything makes all transfers wait for each other.

## 3. The idea

Treat the block like a draft contract.

1. The transaction works on **private copies** of the objects it opens. Nobody else uses these drafts.
2. **Commit** is one atomic step: the transaction's status goes from `ACTIVE` to `COMMITTED`. That turns all its drafts into the real values together.
3. A rival that needs an object you are drafting may flip your status to `ABORTED` instead. Then all your drafts are void, and you start again.

Nobody waits for a lock. The rival waits at most for a short, bounded time before it aborts you. So a frozen thread cannot hold anyone up for long.

## 4. Code structure
| Class | Role |
|---|---|
| `Transaction` | One attempt. Its status is one `AtomicReference`; it moves from `ACTIVE` to `COMMITTED` or `ABORTED` once. |
| `TxObject<T>` | A shared object. One `AtomicReference` to an immutable locator (owner, old version, new version). `open()` and `peek()`. |
| `ContentionManager` | Policy when an object is owned by an active rival: wait or abort it. `Aggressive` (never waits) and `Polite` (bounded random waits, then abort). |
| `Atomically` | `run(Supplier<T>)`: runs the body in a transaction, retries aborted attempts, at most `maxAttempts`. Counts commits and aborts. |
| `TransactionAbortedException` | Control flow: tells a doomed body to stop. |
| `Bank`, `Cell` | The demo workload and its value type (package-private). |

It uses `handbook.common.Hook` (pause points `stm.afterOpen`, `stm.beforeCommit`). The tests and the demo add `Workers`, `StallTest`, `LinChecker` and `Config`. `run` is a method of an `Atomically` instance, because the manager and the hook belong to the instance (see [`DEVIATIONS.md`](../DEVIATIONS.md)).

## 5. Code walkthrough
**Opening an object** (`TxObject.open`). Each shared object points to an immutable **locator**: its owner, the old version and the new version.

1. Read the locator. If its owner committed, the new version is current. If the owner aborted, the old version is.
2. If the owner is still active, ask the contention manager: wait, or abort the owner?
3. Copy the current value and CAS in a locator that names you as the owner.
4. Check your *own* status again.

```java
    int attempt = 0;
    while (true) {
      // Step 1: read the locator. It may be replaced the moment after, which the CAS in step 3
      // detects.
      Locator<T> seen = locator.get();
      T version;
      if (seen.owner() == me) {
        // Reopening an object this transaction already owns: its draft is the current version.
        version = seen.newVersion();
      } else {
        Transaction.Status ownerStatus = seen.owner().status();
        if (ownerStatus == Transaction.Status.ACTIVE) {
          // Step 2: somebody else is mid-transaction on this object. Ask the contention manager
          // whether to wait or to abort that owner; either way re-read afterwards.
          if (me.recheck() && !me.isActive()) {
            throw new TransactionAbortedException();
          }
          if (manager.abortOther(me, seen.owner(), attempt++)) {
            // A failed abort means the owner committed first; the re-read then sees that.
            seen.owner().abort();
          }
          continue;
        }
        // The owner is finished, so its status will not change again: COMMITTED means its draft
        // is current, ABORTED means the value it replaced is.
        T current =
            ownerStatus == Transaction.Status.COMMITTED ? seen.newVersion() : seen.oldVersion();
        T draft = Objects.requireNonNull(copy.apply(current), "copy function returned null");
        // Step 3: take ownership by CAS. It fails if anyone replaced the locator since step 1,
        // in which case our "current" may be stale and we start over with a fresh read.
        // LINEARIZATION POINT of taking ownership: no other transaction can change this object
        // without first aborting this one.
        if (!locator.compareAndSet(seen, new Locator<>(me, current, draft))) {
          continue;
        }
        version = draft;
      }
      me.hook().at("stm.afterOpen");
      // Step 4: re-check our own status. If another thread aborted us earlier, the objects we
      // opened before may have changed and this one may belong to a newer moment, so the body
      // would see a mix of times. Throwing here means it never sees this version.
      if (me.recheck() && !me.isActive()) {
        throw new TransactionAbortedException();
      }
      return version;
```

**Commit** is one CAS; every locator this transaction owns now reads as "new version":

```java
  boolean commit() {
    hook.at("stm.beforeCommit");
    // LINEARIZATION POINT: every locator this transaction owns now reads as "new version".
    return status.compareAndSet(Status.ACTIVE, Status.COMMITTED);
  }
```

**The retry loop** (`Atomically.run`).

- A body that throws aborts its attempt, and the exception goes to the caller without a retry.
- An attempt that a rival aborted is retried, with the manager's delay in between. After `maxAttempts` aborted attempts the call gives up with a `ContentionException`.
- The bound counts attempts, not time. `open` loops inside one attempt while the owner stays active. So a manager must eventually answer true for the same owner. One that always answers false can hang `open` for as long as that owner is active.

```java
    for (int attempt = 0; attempt < maxAttempts; attempt++) {
      Transaction tx = begin();
      try {
        T result = tx.within(body);
        if (tx.commit()) {
          commits.increment();
          return result;
        }
      } catch (TransactionAbortedException e) {
        // Aborted by a rival and noticed by the body: nothing to undo, drafts are private.
      } catch (Throwable t) {
        // The user's code failed: abort so none of its writes can ever be seen, and propagate.
        tx.abort();
        throw t;
      }
      // Reaching here means this attempt was aborted (by the CAS failing or by the exception).
      tx.abort();
      aborts.increment();
      if (attempt + 1 < maxAttempts) {
        manager.beforeRetry(attempt);
      }
    }
```

**The manager** decides in bounded time. `Polite` waits up to `maxWaits` times, then tells the caller to abort the rival:

```java
  @Override
  public boolean abortOther(Transaction me, Transaction other, int attempt) {
    if (attempt < maxWaits) {
      waiter.accept(attempt);
      return false;
    }
    return true;
  }
```

## 6. Picture it
```
TxObject a ──▶ Locator[ owner = T1 (ACTIVE) | old = 60 | new = 50 ]
   T1 commits: status ACTIVE → COMMITTED     a is now 50 (read new)
   T1 aborted: status ACTIVE → ABORTED       a is now 60 (read old)
```
Two threads, one object, the manager is `Aggressive`:
```
T1: open(a) [owner T1]
T2:                     open(a) sees T1 ACTIVE → abort(T1), CAS locator [owner T2]
T1: re-check status → ABORTED → throw, retry
T1: open(a) sees T2 ACTIVE → abort(T2), CAS locator [owner T1]
T2:                     re-check status → ABORTED → throw, retry   ... and so on
```

## 7. Why it is correct

**Atomic commit.** Every object a transaction wrote points to a locator that names it. Its status flips once, so all its writes become current at the one CAS in `commit`. An aborted transaction's drafts are never read as current.

**A consistent view, without validation.** Once a transaction owns an object, nobody can change that object without first aborting the transaction. So if the transaction is still `ACTIVE` after it opened its latest object, none of its objects changed since it opened them. Together they show one consistent moment.

**The price of this simplification.** Reading an object also takes ownership. So two transactions that only read the same object still abort or wait for each other. A production STM lets readers share, and pays for that with a validation pass at commit.

**Zombies.** A zombie is a transaction that was aborted but has not noticed.

- Step 4 stops it at its next `open`. So it never receives a version from a different moment than the objects it already holds.
- Until then it may keep running on its earlier copies: a view that is old but consistent. In any case its commit CAS fails.
- A body that loops without ever opening an object or returning can keep running on that view. Do not write such bodies.
- A body must have no side effects outside transactional objects, because it may run several times.

**Where each call takes effect (linearization points).**

| Call | Linearization point |
|---|---|
| `run`, when it returns normally | the status CAS in its `commit` |
| `open`, taking ownership | the locator CAS |
| `abort` | its CAS |
| `peek` | the read of the locator, or the owner's commit CAS if the owner commits between `peek`'s two reads |

**Progress.**

- `abort`, `commit` and `peek` are wait-free: one CAS, or reads without a loop.
- `open` is obstruction-free. Alone it finishes. In a conflict it waits, bounded by the manager, or aborts the rival.
- `run` is obstruction-free. Two transactions can abort each other forever. The manager makes that unlikely, not impossible. `maxAttempts` turns endless aborting into an exception, but it does not bound a manager that never aborts an active owner.

**What the tests can see.** The linearizability test covers the committed operations. The invariants (the total of all accounts, and the sum of a pair checked inside every attempt) cover atomicity and consistent views. The stall test freezes an owner and needs the others to finish; it can refute obstruction-freedom, never prove it. The livelock in the demo is scripted. How often real threads livelock is not measured by any test.

## 8. Run it
```
java -cp target/classes handbook.ex23_stm.Demo
```
Output of a real run (pinned to one CPU with `taskset -c 0`; the numbers in scenario 1 vary from run to run):
```
handbook.seed=-1100875437591924601 (replay with -Dhandbook.seed=-1100875437591924601)
seed -1100875437591924601
== Scenario 1: transfers while auditors add up all balances ==
  commits 4293, aborted attempts 2, audits 293, total 10000 (expected 10000)
== Scenario 2: two transactions abort each other (scripted) ==
  aggressive: 20 aborted attempts, 0 commits, gave up: true
  polite: waited, the rival committed first, then we committed 101 with 0 aborts
== Scenario 3: a thread frozen mid-transaction ==
  others finished while one owner was frozen: true; the frozen transaction ran 2 attempts (aborted, then retried after release)
== Scenario 4: the pitfall, no status re-check after open ==
  without the re-check the body saw a sum of 110 (never 100)
  with the re-check the body was stopped before it saw y: true
```
What to notice:

- **Scenario 1.** The total never changes.
- **Scenario 2.** The scripted aggressive pair commits nothing and gives up. The polite manager lets the same rival finish and then commits with no abort.
- **Scenario 3.** The frozen owner is aborted, and the others finish.
- **Scenario 4.** Without step 4 the body sees 110, a sum that never existed.

## 9. Common mistakes
- **Skipping the status re-check after `open`** (step 4). A doomed transaction then computes with objects from different moments; scenario 4 shows the sum 110.
- **A copy function that shares state** (copying a reference instead of the contents). Drafts then change committed values before commit.
- **Keeping a draft after the transaction** or mutating it from another thread.
- **Side effects in the body** (printing, sending): the body can run more than once.
- **Catching `TransactionAbortedException` or all exceptions in the body.** An abort swallowed this way is still caught at commit, but the body keeps running on a stale view.
- **Assuming the manager guarantees progress.** It does not; `maxAttempts` is the backstop.

## 10. When to use it
The JDK has no STM.

- For one variable use `AtomicReference`.
- For several values that change together, a lock or an immutable snapshot swapped by one CAS is usually simpler and faster.
- Consider an STM when combining atomic operations on many independent objects matters more than raw speed. Real STMs (Clojure refs, Haskell STM) let readers share.

## 11. Try it yourself
1. Add a `Greedy` manager: the transaction with the lower id wins and the younger waits. Can you script a livelock for it?
2. Add a read-only open that records a version and validates at commit, and measure what it does for read-heavy workloads.
3. Make `TxObject.peek` take a snapshot of two objects: what would you have to validate?
