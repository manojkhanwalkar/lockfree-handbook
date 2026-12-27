# Example 24: Multi-word compare-and-set

## 1. What you will learn

You will change several independent cells together, all or nothing, without a lock. The trick is a *descriptor*: a note left in each cell that says what the whole operation is, so any thread that bumps into it can finish the job. **Progress guarantee:** lock-free (`compareAndSet` and `read`; not wait-free). **AMP chapter:** beyond AMP (Harris, Fraser and Pratt, "A Practical Multi-Word Compare-and-Swap Operation", DISC 2002).

## 2. The problem

One `AtomicReference.compareAndSet` changes one word. To move a unit from account A to account B you must change two words, and nothing in the hardware does that. Two plain CAS calls leave a gap in which another thread sees A reduced and B not yet increased: the total is wrong for a moment, and if the thread dies in the gap, for ever. A lock closes the gap, but a thread frozen inside the lock stops everyone.

## 3. The idea

Think of a shared whiteboard with one box per cell. To make a joint change you write the same sticky note, "operation #7: A from 5 to 4, B from 3 to 4", on each box you need, lowest box number first. The note has a status stamp: *undecided*. When every box carries the note, you stamp it *succeeded* with one atomic action. From that instant the whole change has happened. Then you replace each note with the new value.

Anyone who finds a note on a box they need does not wait. They read the note and finish operation #7 themselves (write the missing notes, stamp it, clean up), then carry on. The lowest-box-first rule stops two operations from each holding a box the other needs and helping each other for ever.

There is one subtlety. A helper may decide to put a note on box B because it saw B hold the old value, then be slow. By the time it acts, operation #7 may be finished and B may have been changed. The helper must not stick an old note on. So the first thing written is only a *small* tentative note (`Install`) that says "put the real note here **if the operation is still undecided**". Whoever finds the small note checks the stamp and turns it into the real note, or takes it away.

## 4. Code structure

| Class | What it does |
|---|---|
| `Cell<T>` | A cell with a unique, increasing `id()` and an atomic slot. It holds the value, or an `Install` or `Descriptor` while an operation is in flight. |
| `Update<T>` | One entry: `cell`, `expected`, `next`. |
| `MultiCas` | `compareAndSet(List<Update<?>>)`, `read(cell)`, and the helping code. |
| `Descriptor` | The entries sorted by cell id, and the status (`UNDECIDED`, `SUCCEEDED`, `FAILED`). Package-private. |
| `Install` | The small conditional-install marker, one new object per placement attempt. Package-private. |
| `UnsortedMultiCas`, `UnconditionalMultiCas` | Broken on purpose: no sorting, no conditional install. Package-private. |
| `Schedule`, `Tag`, `Demo` | The scripted schedules, a value with identity, and the demo. |

From `handbook.common` it uses `Hook`, `StallTest.Gate`, `Workers` and `Config`; the tests add `LinChecker` and `History`.

Cells are separate objects, each with its own `AtomicReference`; unlike the per-thread arrays of example 8 they are not padded, because the program decides which cells exist and a padded cell would double its size for no taught benefit. Two cells allocated next to each other can share a cache line, so a heavily contended pair of cells may be slower than the algorithm suggests.

## 5. Code walkthrough

**compareAndSet** validates, sorts, then runs the same `help` any helper runs. Validation happens before any cell is touched: `null` list or element is a `NullPointerException`; more than `MAX_CELLS` (256) entries, or the same cell twice (even with identical values), is an `IllegalArgumentException`; an empty list returns `true` and touches nothing. The cells are sorted by `Cell.id()`, so equal cells sit next to each other and the duplicate check is one pass.

**help** (verbatim) decides the operation and cleans up. Any number of threads may run it for the same descriptor:

```java
  private void help(Descriptor d) {
    if (d.status.get() == Status.UNDECIDED) {
      Status verdict = Status.SUCCEEDED;
      for (int i = 0; i < d.entries.length; i++) {
        Step step = install(d, i);
        if (step == Step.DECIDED) {
          verdict = null; // someone else decided; nothing for us to write
          break;
        }
        if (step == Step.MISMATCH) {
          verdict = Status.FAILED;
          break;
        }
      }
      if (verdict != null) {
        // Every cell holds d (descriptors leave a cell only after the status is decided), or one
        // holds a mismatch. One CAS decides for everybody; if it fails, someone decided first.
        hook.at("mcas.beforeStatus");
        // LINEARIZATION POINT of a successful call (verdict SUCCEEDED). For verdict FAILED this CAS
        // picks the winner: the mismatch read of the thread whose CAS wins is the call's point.
        d.status.compareAndSet(Status.UNDECIDED, verdict);
      }
    }
    hook.at("mcas.afterStatus");
    // The status is decided now (by us or another thread). Swap the descriptor out of each cell.
    boolean won = d.status.get() == Status.SUCCEEDED;
    for (Update<?> u : d.entries) {
      Object finalValue = won ? u.next() : u.expected();
      // Fails if another helper already swapped it, or if the cell never held d; both are fine.
      u.cell().slot.compareAndSet(d, finalValue);
    }
  }
```

**install** (verbatim) is the loop for one cell. It is where helping happens:

```java
  @SuppressWarnings("ReferenceEquality") // identity is the point: the very reference we expect
  private Step install(Descriptor d, int index) {
    Update<?> u = d.entries[index];
    AtomicReference<Object> slot = u.cell().slot;
    Object expected = u.expected();
    while (true) {
      // The status check on every pass is what lets a helper that was slow stop at once.
      if (d.status.get() != Status.UNDECIDED) {
        return Step.DECIDED;
      }
      Object seen = slot.get();
      if (seen == d) {
        return Step.INSTALLED; // a helper already placed our descriptor here
      }
      if (seen instanceof Install other) {
        complete(other); // HELPING: someone's tentative placement; settle it, then look again
        continue;
      }
      if (seen instanceof Descriptor other) {
        help(other); // HELPING: another operation owns this cell; finish it, then retry
        continue;
      }
      if (seen != expected) {
        return Step.MISMATCH; // a plain value that is not the expected reference
      }
      // The cell holds the expected reference. Try to claim it conditionally.
      hook.at(BEFORE_PLACE[index]);
      if (place(new Install(d, u.cell(), expected))) {
        hook.at("mcas.afterInstall");
      }
      // Whether or not the CAS won, look again: the cell now says what happened.
    }
  }
```

**place** and **complete** (verbatim) are the conditional install:

```java
  boolean place(Install a) {
    // The CAS compares identity: the cell must still hold the very reference we read earlier. A
    // fresh Install per attempt means a stale helper can never reuse an old placement.
    if (!a.cell.slot.compareAndSet(a.expected, a)) {
      return false; // another thread changed the cell first; the caller looks again
    }
    hook.at("mcas.afterPlace");
    complete(a);
    return true;
  }

  // ... (Javadoc of complete omitted)

  private void complete(Install a) {
    boolean open = a.descriptor.status.get() == Status.UNDECIDED;
    hook.at("mcas.beforeSettle"); // a stall here makes the status we just read stale
    // If the status was decided before we read it, the operation is over and must not come back:
    // restore what the cell held. If it was open when we read it, place the descriptor. The CAS
    // fails if another thread already settled this very Install (it never matches a newer one).
    a.cell.slot.compareAndSet(a, open ? a.descriptor : a.expected);
  }
```

**read** (verbatim) never returns an internal object:

```java
  public <T> T read(Cell<T> cell) {
    Objects.requireNonNull(cell, "cell");
    while (true) {
      // One volatile read. A plain value is the answer: no operation in flight covers this cell.
      Object seen = cell.slot.get();
      if (seen instanceof Install a) {
        complete(a); // HELPING: finish the tentative placement, then look again
      } else if (seen instanceof Descriptor d) {
        help(d); // HELPING: decide and clean up that operation, then look again
      } else {
        // LINEARIZATION POINT: the read above returned a plain value.
        @SuppressWarnings("unchecked") // only values of type T are ever stored by the callers
        T value = (T) seen;
        return value;
      }
    }
  }
```

### Guarantees, one by one

| Method | Progress | Linearization point |
|---|---|---|
| `compareAndSet`, success | lock-free | the CAS of the status to `SUCCEEDED`, possibly executed by a helper, always inside the call |
| `compareAndSet`, failure | lock-free | the mismatch read (a cell seen holding a plain value other than the expected one) of the thread whose CAS of the status to `FAILED` wins; a losing thread's mismatch read is not a linearization point. Nothing changes |
| `compareAndSet`, empty list | wait-free (no shared access) | none needed; any instant of the call |
| `read` | lock-free | the read of the slot that returned a plain value |

A cell that holds a descriptor or an `Install` still *logically* holds its expected value while the operation is undecided, and its new value once the operation succeeded. That is what lets `read` and a failed call pick a consistent instant.

## 6. Picture it

One operation on two cells, `A: a0 -> a1`, `B: b0 -> b1`:

```
          before        placing        both placed       decided        cleaned up
cell A:   [ a0 ]   -> [ Install ] -> [ Descriptor ] -> [ Descriptor ] -> [ a1 ]
cell B:   [ b0 ]   -> [ b0       ] -> [ Install    ] -> [ Descriptor ] -> [ b1 ]
status:   UNDECIDED  ...............................  SUCCEEDED (LP)
```

Two threads: T1 runs the operation and is frozen right after A. T2 only reads A.

```
T1: place Install in A, make it the descriptor, ... frozen
T2: read(A) sees the descriptor   -> help: place B, status UNDECIDED -> SUCCEEDED (LP)
T2: swap descriptors for a1 and b1, read(A) returns a1
T1: resumes, finds the status decided, returns true
```

## 7. Why it is correct

**Atomicity.** The status leaves `UNDECIDED` once. It becomes `SUCCEEDED` only after the helper saw its own descriptor in every cell, and a descriptor leaves a cell only after the status is decided. So at the instant of the status CAS every cell held its expected value (logically) and from then on its new one: one atomic step.

**Failure.** A plain value that is not the expected reference means that at that read the call could not have succeeded; the status goes to `FAILED` and every cell goes back to its expected value.

**The conditional install.** The placement CAS puts a fresh `Install` in the cell, then `complete` reads the status. If the operation is already decided, the `Install` is replaced by the expected value, so a finished operation never returns. Each attempt makes a new object, so a stale helper's old `Install` can never match a newer one. Without this step, a helper that read "B holds b0" long ago could place the descriptor of a finished operation after B had been changed back to the same `b0` reference, and the cleanup would write the finished operation's value over newer data. Scenario 2 of the demo shows it.

**Helping terminates.** Entries are installed in increasing cell id. When an operation meets another one's descriptor in cell *k*, that operation already holds every shared cell below *k* (it also went in id order) or is already decided and only cleans up. So the chain of helping moves to cells with higher ids, or stops. Without the fixed order two operations listing the same two cells in opposite orders help each other for ever; in this code that shows up as a `StackOverflowError` (scenario 3). Under a runtime that tolerated unbounded recursion it would be a livelock.

**Why not wait-free.** A thread can lose its CAS or have to help again each time a new rival appears. Each such event means another operation moved forward, so the system always progresses, but one thread can in principle be delayed for a long time.

**The ABA-like risk.** Comparison is by identity, as for `AtomicReference`. If a cell returns to a reference it held before, a caller who read that reference earlier cannot tell, and its call can succeed: exactly as with one CAS, and the guarantee is the one CAS gives (at the linearization point every cell held the expected reference). What the design adds is that *stale helpers* cannot exploit it to corrupt a finished operation, because of the conditional install and the status checks. To avoid the caller-level risk, store a fresh object for every write, as the demo does with `Units`.

**No descriptors left behind, once everyone has finished.** A call returns after one pass that swaps its descriptor out of every cell, but that does not mean no cell holds an internal object at that instant: a stale helper may still have an `Install` of the finished operation in a cell (it undoes it itself, and any `read` or rival that meets it completes it earlier), and a concurrent completer can put the descriptor back after the owner's pass, to be swapped out again by whoever runs `help` next. So the cells are plain once every helper has finished. The tests assert that no cell holds an internal object after each scenario and after every stress run (all threads joined), and `staleHelperCleansUpItsInstallAfterTheOperationIsDecided` covers the stale-helper path.

**Test limits.** Stall tests prove that other threads finish while one is frozen at a hook point; they cannot show lock-freedom in general. The tests also cannot detect a missing release/acquire edge on the status or the slot: on x86 plain loads and stores are already ordered the way the algorithm needs, so a mutant that weakened those accesses would pass here.

## 8. Run it

```
java -cp target/classes handbook.ex24_mcas.Demo
```

Real output (the final lines depend on the seed and the machine):

```
== Scenario 1: a frozen thread, and a rival that completes its call ==
  victim: change A a0->a1 and B b0->b1; frozen with its descriptor in A
  rival: read(A) returned a1 (it helped: installed B, decided, cleaned up); then B b1->b2 returned true
  victim resumed: its call returned true
== Scenario 2: the slow helper, without and with the conditional install ==
  [broken] victim: change A a0->a1 and B b0->b1; holds A, has read b0 in B, then freezes
  [broken] rival: finished the victim's operation (A=a1, B=b1), then wrote B back to b0
  [broken] victim resumed with its stale reading; final A=a1, B=b1
  [correct] victim: change A a0->a1 and B b0->b1; holds A, has read b0 in B, then freezes
  [correct] rival: finished the victim's operation (A=a1, B=b1), then wrote B back to b0
  [correct] victim resumed with its stale reading; final A=a1, B=b0
== Scenario 3: opposite orders, without and with sorting by id ==
  [broken] first: A a0->a1 and B b0->b1, listed A then B; frozen with its descriptor in A
  [broken] second: B b0->b2 and A a0->a2, listed B then A; died with StackOverflowError
  [correct] first: A a0->a1 and B b0->b1, listed A then B; frozen with its descriptor in A
  [correct] second: B b0->b2 and A a0->a2, listed B then A; returned false
handbook.seed=-8007541471933335316 (replay with -Dhandbook.seed=-8007541471933335316)
== Scenario 4: 8 threads, 6 cells, seed -8007541471933335316
  70178 moves and 414 all-cell audits in 159 ms; total still 6000, no descriptor left in any cell
OK
```

What to notice: in scenario 1 the rival's `read` returned `a1` while the victim was still frozen with its descriptor in A, and the victim's call still returned `true`. In scenario 2 the broken variant ends with `B=b1`: the rival's write back to `b0` was lost; the correct one ends with `B=b0`. In scenario 3 the unsorted variant dies with `StackOverflowError`; the sorted one returns `false` cleanly (the first call won). In scenario 4 the total never changes, and the audits (a multi-word CAS that "changes" every cell to the value it already holds) only succeed when all six cells held those values at one instant.

## 9. Common mistakes

| Mistake | What goes wrong |
|---|---|
| Passing a re-boxed number as `expected` | Identity differs, the call returns `false` forever (`expectedIsComparedByIdentityNotEquals`). Use the reference `read` returned. |
| Installing in the caller's order | Opposite orders on shared cells help each other for ever (`UnsortedMultiCas`, scenario 3). |
| Putting the descriptor straight into the cell | A slow helper can plant a finished operation's descriptor (`UnconditionalMultiCas`, scenario 2). |
| Reading a cell with `slot.get()` | You may see a descriptor. Always use `read`. |
| Listing a cell twice | `IllegalArgumentException`; nothing changes. |
| Reusing the same value object for different writes | Two different states look the same; a caller's stale read can then succeed. |

## 10. When to use it

The JDK has no multi-word CAS. For two or three fields that always change together, put them in one immutable object behind a single `AtomicReference` (copy on write): it is simpler and faster. Use multi-word CAS when the cells must stay independent objects (for example nodes of different structures) or when the operation spans too many words to copy. Locks (or `StampedLock`) are the practical choice when contention is high and the structure is small.

## 11. Try it yourself

1. Add a `size(List<Cell<?>>)`-style snapshot method that reads many cells with a no-op `compareAndSet` (the demo's audit) and retries until it succeeds. Is it lock-free?
2. Make `read` look through descriptors instead of helping (return the expected value of an undecided descriptor). What must a descriptor offer to make that fast? What is its progress guarantee now?
3. Change `Cell` ids to something that is not unique (for example a hash). Which test fails, and why?
