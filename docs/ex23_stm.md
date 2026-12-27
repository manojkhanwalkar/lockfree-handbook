# Example 23: software transactional memory

## 1. What you will learn
You will build a small transactional memory: a block of code reads and writes several shared objects and either all of its writes happen at once or none do. **Progress guarantee:** obstruction-free (a transaction that runs alone finishes; two can keep aborting each other). **AMP chapter:** 20.

## 2. The problem
Moving money between two accounts needs two writes. With a lock per account you must lock in a fixed order, a stalled holder blocks everyone, and a lock around everything serialises all work. With plain CAS on each account an auditor can add up one account before the transfer and the other after it, and see a total that never existed.

## 3. The idea
Treat the block like a draft contract. Each transaction works on private copies of the objects it opens. Nobody sees a draft. One atomic step, flipping the transaction's status from `ACTIVE` to `COMMITTED`, turns all its drafts into the real values together. If a rival needs an object you are drafting, the rival may flip your status to `ABORTED` instead, and all your drafts vanish. Nobody ever waits for a lock, so a frozen thread cannot hold anyone up for more than a short, bounded wait.

## 4. Code structure
| Class | Role |
|---|---|
| `Transaction` | One attempt. Its status is one `AtomicReference`; it moves from `ACTIVE` to `COMMITTED` or `ABORTED` once. |
| `TxObject<T>` | A shared object. One `AtomicReference` to an immutable locator (owner, old version, new version). `open()` and `peek()`. |
| `ContentionManager` | Policy when an object is owned by an active rival: wait or abort it. `Aggressive` (never waits) and `Polite` (bounded random waits, then abort). |
| `Atomically` | `run(Supplier<T>)`: runs the body in a transaction, retries aborted attempts, at most `maxAttempts`. Counts commits and aborts. |
| `TransactionAbortedException` | Control flow: tells a doomed body to stop. |
| `Bank`, `Cell` | The demo workload and its value type (package-private). |

It uses `handbook.common.Hook` (points `stm.afterOpen`, `stm.beforeCommit`), plus `Workers`, `StallTest`, `LinChecker` and `Config` in the tests and demo. The spec writes `Atomically.run(...)`; here `run` is a method of an instance, because the manager and the hook belong to the instance (see `DEVIATIONS.md`).

## 5. Code walkthrough
**Opening an object** (`TxObject.open`). Read the locator; the current value is the new version if its owner committed and the old version if it aborted. If the owner is still active, ask the contention manager. Otherwise copy the current value, CAS in a locator that names you as owner, then re-check your own status.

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

**The retry loop** (`Atomically.run`). A body that throws aborts its attempt and the exception propagates without a retry. An abort found by the body or by the commit CAS retries, with the manager's delay between attempts, and after `maxAttempts` aborted attempts the call gives up with `ContentionException`. The bound counts attempts, not time: `open` loops inside one attempt while the owner stays active, so a manager must eventually answer true for the same owner (a manager that always answers false can hang `open` for as long as that owner is active).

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
- **Atomic commit.** Every object a transaction wrote points to a locator naming it. Its status flips once, so all writes become current at the one CAS in `commit` (the linearization point of the whole transaction, and of `run` when it returns normally). An aborted transaction's drafts are never read as current.
- **Exclusive ownership of every object, reads included.** Once a transaction owns an object nobody can change it without first aborting that transaction. So if the transaction is still `ACTIVE` after opening its latest object, all objects it holds were unchanged since it opened them, and they form one consistent moment. That is why there is no read set and no validation.
- **The trade-off (simplification).** Because a read also takes ownership, two transactions that only read the same object abort or wait for each other. There is no read parallelism. A production STM lets readers share and pays for that with a validation pass at commit. Here, reads cost parallelism and validation is gone.
- **Zombies.** A transaction that was aborted but has not noticed is a zombie. Step 4 stops it at its next `open`, so it never receives a version from a different moment than the objects it already holds. Until then it may keep running on its earlier copies: a stale but consistent view. A body that loops without ever opening an object or returning can keep running on that view; do not write such bodies. Its commit CAS fails in any case. A body must also have no side effects outside transactional objects, because it may run several times.
- **Progress.** `abort`, `commit` and `peek` are wait-free (one CAS or read). `open` is obstruction-free: alone it finishes, a conflict makes it wait (bounded by the manager) or abort. `run` is obstruction-free; two transactions can abort each other forever, and the manager makes that unlikely, not impossible. The attempt bound turns endless abort-and-retry into an exception; it does not bound a manager that never aborts an active owner.
- **Linearization points.** `open` taking ownership: the locator CAS. `commit`: the status CAS. `abort`: its CAS. `peek`: the read of the locator (or the owner's commit CAS, if the owner commits between peek's two reads; the status read only picks the version of that moment).
- **What the tests can see.** The linearizability test (`LinChecker`) covers the committed operations; the invariants (total of all accounts, sum of a pair checked inside every attempt) cover atomicity and consistent views; the stall test freezes an owner and needs the others to finish. A stall test can refute obstruction-freedom, never prove it. The scripted livelock needs no luck, but how often real threads livelock is not measured by any test.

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
Notice: the total never changes; the scripted aggressive pair commits nothing and gives up, while the polite manager lets the same rival finish and commits with no abort; a frozen owner is aborted and the others finish; and without step 4 the body sees 110, a sum that never existed.

## 9. Common mistakes
- **Skipping the status re-check after `open`** (step 4). A doomed transaction then computes with objects from different moments; scenario 4 shows the sum 110.
- **A copy function that shares state** (copying a reference instead of the contents). Drafts then change committed values before commit.
- **Keeping a draft after the transaction** or mutating it from another thread.
- **Side effects in the body** (printing, sending): the body can run more than once.
- **Catching `TransactionAbortedException` or all exceptions in the body.** An abort swallowed this way is still caught at commit, but the body keeps running on a stale view.
- **Assuming the manager guarantees progress.** It does not; `maxAttempts` is the backstop.

## 10. When to use it
The JDK has no STM. For one variable use `AtomicReference`; for several values that change together, a lock or an immutable snapshot swapped by one CAS is usually simpler and faster. Use an STM design when composing atomic operations on many independent objects matters more than raw speed. Real STMs (Clojure refs, Haskell STM) let readers share.

## 11. Try it yourself
1. Add a `Greedy` manager: the transaction with the lower id wins and the younger waits. Can you script a livelock for it?
2. Add a read-only open that records a version and validates at commit, and measure what it does for read-heavy workloads.
3. Make `TxObject.peek` take a snapshot of two objects: what would you have to validate?
