# Example 4: Atomic snapshot

> **Before you start.** Level: core. Read first: [example 1](ex01_progress.md), above all its `StablePair`. Terms used: [snapshot](glossary.md#snapshot), [torn read](glossary.md#torn-read), [helping](glossary.md#helping), [stamp](glossary.md#stamp), [wait-free](glossary.md#wait-free).

## 1. What you will learn

Several threads each own one slot. You will let anyone read **all** the slots as they were at a single instant, without a lock. You will also see how a *helping* step turns a read that may retry forever into one that always finishes.

**Progress guarantee:** wait-free (`AtomicSnapshot`). The baseline `SimpleSnapshot.scan` is only obstruction-free. **AMP chapter:** 4.

## 2. The problem

Two threads each keep a number in their own slot, and a monitor reads the slots one by one:

| Step | Monitor | Writers | Slots |
|---|---|---|---|
| 1 | reads slot 0: 0 | | [0, 0] |
| 2 | | slot 0 becomes 1 | [1, 0] |
| 3 | | slot 1 becomes 1 | [1, 1] |
| 4 | reads slot 1: 1 | | [1, 1] |

The monitor reports [0, 1]. The slots never held that combination. This is a **torn read**.

- **A lock** fixes it, but then one stalled writer stops every reader and writer.
- **The double collect** is the simple fix without a lock: read every slot twice, and trust the result only if nothing changed in between. The answers are correct. But if some slot changes between every two collects, the reader retries for as long as that goes on.

## 3. The idea

A photographer wants one photo of three people who keep moving. Taking two photos and checking that they match is the double collect. It works only if everyone stands still for a moment.

So we add a rule: **everyone who is about to move first takes a group photo and pins it to their chest.** If the photographer sees the same person move *twice* during the session, that person's second move began after the session started. So the photo pinned on them was also taken during the session, and the photographer may use it.

In code:

1. Each slot holds an immutable record: a **stamp** (how often this slot was written), the **value**, and the **snapshot** its writer took just before writing.
2. `scan` collects all slots again and again. Two collects in a row with identical stamps are a valid snapshot.
3. If one slot is seen to change a **second** time, `scan` returns the snapshot stored in that slot's latest record.
4. `update` calls `scan` first, then writes a new record that contains the result.

Each slot has exactly one writer. So writing needs no CAS: read your own slot, then write the new record.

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

The scan comes first and is the helping step: it leaves a fresh snapshot in the record, for any scanner that sees this slot move twice. The write that follows is the **linearization point**.

The slots are 16 array cells apart (`STRIDE`), and slot 0 starts one stride in: `cellIndex(i) = (i + 1) * STRIDE`. So no writer shares a [cache line](glossary.md#cache-line-and-false-sharing) with a neighbour or with the array header. That is a choice for speed, and no test can prove it.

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

Reading the loop:

- A slot *moved* if its stamp differs between the two collects.
- **Nothing moved:** the collect is a clean snapshot. Return it.
- **A slot moved for the second time in this scan:** borrow its snapshot. This is where the scanner is helped.
- **Slots moved, but each for the first time:** remember them and collect again.

A failed round always marks at least one more slot as moved. That is why the loop is bounded. The two arrays are reused, so a scan allocates no garbage per collect.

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

Why is one change not enough? In this timeline W0 scans and is frozen before its write, and then slot 1 changes:

```
 time ->
 W0     |--update(0,5): scan sees [0,0]--| frozen ............ write slot0 (snap [0,0]) |
 W1                                             update(1,7) |
 S                                                            |--collect 1: [0,7]-- ...
```

S sees slot 0 change once. The snapshot in that record is `[0, 0]`. It was taken before S started and is already out of date, because slot 1 is 7. Borrowing it would return a state that never existed during S's scan. So S must keep going. The next two collects are both `[5, 7]`: a clean snapshot.

## 7. Why it is correct

**Where each call takes effect (linearization points).**

- **`update`:** the volatile write of the new record, not the scan inside it.
- **`scan`, clean case:** any instant between the two identical collects. Stamps only grow, so every slot held the returned value from its read in the first collect to its read in the second.
- **`scan`, borrowed case:** the linearization point of the scan that produced the borrowed snapshot.

**Why the borrowed snapshot is recent enough.** Call the two changes we saw in one slot the first and the second update.

1. The first update was written after our first collect read that slot.
2. The same thread made both updates, one after the other. So the second update, and the scan inside it, began after our scan began.
3. That inner scan ended before the second record was written, so before we saw the record.

So the inner scan ran completely inside ours. By induction it returned a state that held at some instant inside its own interval, and that instant is also inside ours.

**Progress: wait-free.** Each failed round marks at least one more slot as moved, and a slot that moves a second time ends the scan. With `n` slots, at most `n` rounds can fail.

| Who scans | Most collects needed |
|---|---|
| A thread that is not a writer | `n + 2` (the first, plus `n + 1` more) |
| A writer, inside `update` | `n + 1`, because its own slot cannot move meanwhile |

The rest of `update` is one read and one write, so `update` is wait-free too. The spec says "within `n + 1` collects"; a test pins the exact numbers above from both sides (see [`DEVIATIONS.md`](../DEVIATIONS.md)).

**What the tests can and cannot show.** The collect-bound tests drive the worst case with a scripted adversary and assert the exact counts. A stall test freezes a writer before its write and requires the others to finish. It can refute hidden waiting but cannot prove that no loop exists. On x86 no test can detect a missing `volatile`, because the hardware already orders these accesses.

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

What to notice:

- **First scenario.** The adversary writes after every collect. The simple scan needs 1002 collects and returns only when the adversary stops. The helping scan returns after 5 collects (`n + 2` for three slots), while the adversary is still going.
- **Second scenario.** With real writers the helping scan stays within its bound of 6. The simple scan has no bound; here it once needed 529.
- **Third scenario.** The frozen writer holds no lock, so the others finish.

The seed line, the thread count and the simple scan's maximum depend on your machine.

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

The JDK has no atomic snapshot of several independent variables. Iterating over a `ConcurrentHashMap` is only weakly consistent. `AtomicReferenceArray` makes single elements atomic, not a view of all of them.

If blocking is acceptable, a read-write lock is simpler. If all writers can share one variable, so is one immutable object swapped through a single `AtomicReference`. Both are usually faster too. Use `AtomicSnapshot` when each thread owns a slot, readers must see a true instant, and nobody may block.

## 11. Try it yourself

1. Change the adversary in `AtomicSnapshotTest` so it writes the same slot every time. How many collects does a pure scan need now? (Hint: it ends as soon as that slot has moved twice.)
2. In a scratch copy, make `scan` borrow on the first change and run `AtomicSnapshotTest`. Which test names the bug?
3. Make each writer write a pair of values to its slot instead of one number, and show that a scanner can never see half of a pair, because a record is published by one reference write.
