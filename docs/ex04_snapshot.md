# Example 4: Atomic snapshot

## 1. What you will learn

You will see how several threads can each own one slot and still let anyone read **all** the slots as they were at a single instant, without a lock, and how a *helping* step turns a retrying read into one that always finishes. **Progress guarantee:** wait-free (`AtomicSnapshot`); the baseline `SimpleSnapshot.scan` is only obstruction-free. **AMP chapter:** 4.

## 2. The problem

Suppose three threads each keep a counter in their own slot, and a monitor wants the total or a consistent view. Reading the slots one by one gives a *torn* view: by the time the monitor reads slot 2, slot 0 may have moved on, so the numbers it holds never existed together. A lock around everything fixes that, but a stalled writer then stops every reader and writer. The simple lock-free fix is the **double collect**: read every slot twice and trust the result only if nothing changed in between. That is correct but not enough: a writer that changes some slot between every two collects keeps the scanner retrying for as long as it likes, even though the writer itself is making progress.

## 3. The idea

**Analogy.** A photographer wants one photo of three people who keep shuffling about. Taking two photos in a row and checking they match is the double collect: it works when everyone stands still for a moment. To make sure the photographer always gets a picture, every person who is about to move first takes a quick group photo of the room and pins it to their own chest. If the photographer sees the same person move *twice* while they are working, that person's second move began after the photographer started, so the photo pinned on them was taken during the photographer's own session: the photographer may hand that one over.

In code:

1. Each slot holds an immutable record of a **stamp** (a per-slot write counter), the **value**, and the **snapshot** its writer took just before writing.
2. `scan` collects all slots again and again. Two consecutive collects with identical stamps are a valid snapshot.
3. If one slot is seen changing a **second** time, return the snapshot stored in that slot's latest record.
4. `update` calls `scan` first, then writes a new record containing the result.

Each slot has exactly one writer, so writing needs no CAS: read your own slot, write the new record.

## 4. Code structure

| Class | What it does |
|---|---|
| `handbook.common.structures.AtomicSnapshot<T>` | The wait-free snapshot: `update(me, v)`, `scan()`, `scanCounted()` (also reports the number of collects), `size()`. Shared with example 25, so it lives in `common.structures`; its tests live here. |
| `SimpleSnapshot<T>` | Baseline. `update` is one write, `scan` only retries the double collect: obstruction-free. Same API. |
| `Demo` | Three scenarios: an adversary that disturbs every collect, writers against a scanner, and a frozen writer. |

Both snapshots take a `handbook.common.Hook` (`snap.afterCollect` after each collect, `snap.beforeWrite` inside `AtomicSnapshot.update`) so tests can place a writer exactly between two collects or freeze one before it writes. Other common classes used: `Workers`, `StallTest`, `Config` (demo and tests), `History` and `LinChecker` (tests).

## 5. Code walkthrough

**The slot content.** One immutable record, so a single volatile write publishes stamp, value and snapshot together:

```java
  private record Entry<T>(long stamp, T value, List<T> snap) {}
```

**`update(me, value)`:**

```java
  public void update(int me, T value) {
    Objects.checkIndex(me, slotCount);
    Objects.requireNonNull(value, "value");
    // Step 1: scan first. HELPING: a scanner that sees this slot move twice borrows this snapshot,
    // which is only safe because it was taken after the slot's previous update finished, so it
    // lies inside any scan that saw both of this slot's changes.
    List<T> snap = scanCounted().values();
    // Test pause point: a thread frozen here has finished helping and not yet written. Everyone
    // else must still finish.
    hook.at("snap.beforeWrite");
    // Step 2: single writer, so reading our own slot cannot race with another write. No CAS needed:
    // nobody else can change the slot between this read and the write.
    Entry<T> old = slots.get(cellIndex(me));
    // LINEARIZATION POINT: the volatile write below makes the new value (and stamp) visible.
    slots.set(cellIndex(me), new Entry<>(old.stamp() + 1, value, snap));
  }
```

The scan comes first and is the helping step: it leaves a fresh snapshot in the record for any scanner that sees this slot move twice. The write that follows is the **linearization point**. There is no CAS because only the owner of slot `me` ever writes it. Slots are `16` array cells apart (`STRIDE`), and slot 0 starts one stride in (`cellIndex(i) = (i + 1) * STRIDE`) so no writer shares a cache line with a neighbour or the array header; that is a performance choice that no test can prove.

**`scanCounted()`** (`scan()` returns just its list):

```java
  public Scan<T> scanCounted() {
    // moved[i] is true once slot i has been seen to change during this scan. Local, so private to
    // this scan: no other thread can disturb it.
    boolean[] moved = new boolean[slotCount];
    // Two arrays are reused turn about so a scan allocates no garbage per collect.
    Entry<T>[] previous = newArray();
    Entry<T>[] current = newArray();
    collect(previous);
    int collects = 1;
    hook.at("snap.afterCollect");
    while (true) {
      collect(current);
      collects++;
      hook.at("snap.afterCollect");
      boolean clean = true;
      for (int i = 0; i < slotCount; i++) {
        // Equal stamps mean slot i was not written between its two reads (stamps only grow, so no
        // ABA: a changed slot can never show the old stamp again).
        if (previous[i].stamp() != current[i].stamp()) {
          clean = false;
          if (moved[i]) {
            // HELPING: slot i changed a second time during this scan. Its writer started that
            // second update after our scan began (it had to finish the first one, which we
            // observed after our first collect), so the snapshot embedded in its latest record was
            // taken inside our scan. Pitfall avoided: seeing a slot change ONCE is not enough,
            // because its embedded scan may have started before ours.
            return new Scan<>(current[i].snap(), collects);
          }
          moved[i] = true;
        }
      }
      if (clean) {
        // Every slot had the same stamp in both collects: nothing was written between the two
        // reads of each slot. LINEARIZATION POINT: any instant between the two collects.
        return new Scan<>(valuesOf(current), collects);
      }
      // Something moved but nobody moved twice yet. Make the newer collect the baseline and try
      // again. The loop is bounded: each failed round marks one more slot as moved, and a slot
      // marked twice ends the scan, so at most n failed rounds happen.
      Entry<T>[] swap = previous;
      previous = current;
      current = swap;
      Thread.onSpinWait();
    }
  }
```

Reading the loop: `previous` and `current` are two reusable arrays, so a scan allocates no garbage per collect. A slot whose stamp differs between the two collects *moved*. If it had already moved earlier in this scan, we borrow its snapshot (the helping step). Otherwise we remember it moved once. If nothing moved, the collect is a clean snapshot. A failed round always marks one more slot as moved, which is why the loop is bounded.

**`collect`**, the volatile reads:

```java
  private void collect(Entry<T>[] into) {
    for (int i = 0; i < slotCount; i++) {
      into[i] = slots.get(cellIndex(i));
    }
  }
```

**`SimpleSnapshot.scanCounted`**: the same loop with no `moved` bookkeeping and no borrowing, so the only exit is a quiet round:

```java
  public Scan<T> scanCounted() {
    int n = slots.length();
    Cell<T>[] previous = collect(n);
    int collects = 1;
    hook.at("snap.afterCollect");
    while (true) {
      Cell<T>[] current = collect(n);
      collects++;
      hook.at("snap.afterCollect");
      boolean clean = true;
      for (int i = 0; i < n && clean; i++) {
        // Stamps only grow, so equal stamps mean slot i was not written between the two reads.
        clean = previous[i].stamp() == current[i].stamp();
      }
      if (clean) {
        // No slot changed between the collects. LINEARIZATION POINT: any instant between them.
        return new Scan<>(valuesOf(current), collects);
      }
      // A slot changed: this is the only retry, and the reason the scan is merely obstruction-free.
      // It ends only when a whole collect passes with no write.
      previous = current;
      Thread.onSpinWait();
    }
  }
```

## 6. Picture it

Three slots, each showing (stamp, value). The scanner is S; writer 0 is W0.

```
 before   slot0 (4, A)   slot1 (9, B)   slot2 (1, C)
 collect  S reads  4        9              1
 W0 runs  update(0, A2): scans [A B C], then writes slot0 = (5, A2, snap [A B C])
 collect  S reads  5        9              1      slot0 moved once: remember, collect again
 W0 runs  update(0, A3): scans [A2 B C], then writes slot0 = (6, A3, snap [A2 B C])
 collect  S reads  6        9              1      slot0 moved twice: return [A2 B C]
 after    the returned snapshot is the one W0's second update took, inside S's scan
```

Timeline of the pitfall (why once is not enough). W0 scans and is frozen before its write, then slot 1 changes:

```
 time ->
 W0     |--update(0,5): scan sees [0,0]--| frozen ............ write slot0 (snap [0,0]) |
 W1                                             update(1,7) |
 S                                                            |--collect 1: [0,7]-- ...
```

S sees slot 0 change once. The snapshot pinned to that record is `[0, 0]`, taken before S started and already out of date (slot 1 is 7). Borrowing it would return a state that never existed during S's scan. S must keep going: the next two collects are `[5, 7]` and `[5, 7]`, a clean snapshot.

## 7. Why it is correct

**Linearization points.**

- `update`: the volatile write of the new record. The embedded scan is not the linearization point.
- `scan`, clean case: any instant between the two identical collects. Every slot kept the same stamp from its read in the first collect to its read in the second, stamps only grow, so every slot held the returned value at the moment between the two collects.
- `scan`, borrowed case: the linearization point of the scan that produced the borrowed snapshot. That scan ran inside our scan: the second change we saw was an update call that began after the first change (a thread's calls are sequential), and the first change was written after our first collect read that slot. So that scan began after ours began and ended before our scan saw its record. By induction that scan returned a state that held at some instant inside its own interval, hence inside ours.

**Progress.** Each failed round marks at least one more slot as moved once, and a slot seen moving a second time ends the scan. So at most `n` rounds can fail and round `n + 1` must end the scan: at most `n + 2` collects (the first plus `n + 1` re-collects) for a scanner that is not itself a writer. Inside `update` the caller's own slot cannot move, so the embedded scan needs at most `n + 1` collects. Everything else in `update` is one read and one write, so `update` is wait-free. The spec says "within `n + 1` collects"; the exact worst case, which a test pins from both sides, is `n + 2` for a pure scanner and `n + 1` inside `update` (see `DEVIATIONS.md`).

**What the tests can and cannot show.** The collect-bound tests drive the worst case with a rotating adversary and assert the exact counts. A stall test freezes a writer before its write and requires the others to finish; it refutes hidden waiting but cannot prove the absence of a loop. On x86 no test can detect a missing `volatile`, because the hardware already orders these accesses.

## 8. Run it

```
java -cp target/classes handbook.ex04_snapshot.Demo
```

```
handbook.seed=42 (replay with -Dhandbook.seed=42)
handbook.threads=8, seed 42
== A writer disturbs every collect (3 slots) ==
  SimpleSnapshot: 1002 collects, returned [999, 1000, 998] (writer quit)
  AtomicSnapshot: 5 collects, returned [3, 1, 2] (the writer had 1000 rounds in it)
== 4 writers update constantly, one thread scans ==
  AtomicSnapshot: most collects one scan needed = 5 (bound n + 2 = 6)
  SimpleSnapshot: most collects one scan needed = 529 (no bound)
== Freeze one writer just before its write ==
  other threads finished while it was frozen: YES
OK
```

Notice: the simple scan needs 1002 collects while the adversary writes after every collect and returns only when it stops; the helping scan returns after 5 (`n + 2` for three slots) while the same adversary is still going. With real writers the helping scan stays within `n + 2` (here 5, the bound is 6), and the simple scan's worst case has no bound. The frozen writer holds no lock, so the others finish. (The seed line, thread count and the simple scan's maximum depend on your machine.)

## 9. Common mistakes

| Mistake | What goes wrong |
|---|---|
| Borrowing the embedded snapshot when a slot has changed **once** | The writer's scan may have started before yours and be stale. It can return a state that never existed during your scan. The test `singleChangeIsNotEnoughToBorrowSnapshot` builds exactly this case. |
| Skipping the scan in `update` | Then there is nothing to borrow and a scan can starve. |
| Letting two threads write the same slot | The read-then-write in `update` is not atomic; stamps repeat and a scanner can miss a change. |
| Comparing values instead of stamps | A slot that goes A, B, A looks unchanged (ABA). Stamps only grow. |
| Returning a mutable list | A later caller could change a snapshot another thread is holding or an embedded snapshot a scanner will borrow. Lists here are immutable. |
| Reading the slots with plain reads | A scanner might never see a write. Slots are read and written through `AtomicReferenceArray` (volatile). |

## 10. When to use it

The JDK has no atomic snapshot of several independent variables. `ConcurrentHashMap` iteration is weakly consistent, and `AtomicReferenceArray` gives atomic single elements but no atomic view of all. If writers can share one lock, a read-write lock or one immutable object swapped with a single `AtomicReference` is simpler and usually faster: use `AtomicSnapshot` when each thread owns a slot, readers must see a true instant, and nobody may block.

## 11. Try it yourself

1. Change the adversary in `AtomicSnapshotTest` so it writes the same slot every time. How many collects does a pure scan need now? (Hint: it ends as soon as that slot has moved twice.)
2. In a scratch copy, make `scan` borrow on the first change and run `AtomicSnapshotTest`. Which test names the bug?
3. Make each writer write a pair of values to its slot instead of one number, and show that a scanner can never see half of a pair, because a record is published by one reference write.
