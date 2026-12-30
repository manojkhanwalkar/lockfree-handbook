# Example 3: Building stronger registers

> **Before you start.** Level: core. Read first: [example 1](ex01_progress.md). Terms used: [register](glossary.md#register), [stamp](glossary.md#stamp), [linearizable](glossary.md#linearizable), [wait-free](glossary.md#wait-free), [slot](glossary.md#slot-and-thread-id).

## 1. What you will learn

You will build a register that many threads can read and write correctly, out of nothing stronger than a register with one reader and one writer. Three layers do it:

1. a cell with one reader and one writer;
2. a register with many readers and one writer, made of a table of such cells;
3. a register with many readers and many writers, made of one layer-2 register per writer.

**Progress guarantee:** every method is wait-free: a fixed number of its own steps, whatever the other threads do. **AMP chapter:** 4.

This is a construction exercise, not something to use. A Java `volatile` field is already an atomic register with many readers and writers (see section 10).

## 2. The problem

A **register** is a shared variable with `read` and `write`. Registers differ in what a read may return while a write is running:

| Kind | A read that overlaps a write returns |
|---|---|
| Safe | anything |
| Regular | the old value or the new one |
| Atomic | the old value or the new one, and later reads never go back: every call takes effect at one instant (it is linearizable) |

The gap between regular and atomic is easy to miss. Suppose the writer must store the new value once for each reader:

| Step | Writer | Reader A | Reader B |
|---|---|---|---|
| 1 | stores *new* for A | | |
| 2 | *stalls* | reads *new*, returns | |
| 3 | | | starts now, reads *old*, returns |
| 4 | stores *new* for B | | |

Each read alone was allowed by "old or new". But B started after A had returned, and still got an older value. Time went backwards. An atomic register must never do that.

## 3. The idea

Think of a teacher who tells a class the new homework by whispering to one student at a time. There is one extra rule: **before a student tells anyone the answer, they leave a note with it on every classmate's desk.** So nobody who asks later can get an older answer than one already given.

**One writer, many readers.** The rule above is the **copy step**. Before a reader returns a value, it copies the value into a cell that every other reader will look at. Each value carries a **stamp**, a number that grows with every write. So a reader can always tell which value is newer: it takes the highest stamp it finds.

**Many writers.** Each writer owns one single-writer register. To write:

1. Look at all the registers.
2. Pick a stamp one larger than the largest seen.
3. Write value and stamp into your own register.

Two writers that look at the same moment pick the same stamp. So the stamp is paired with the writer's id. The label **(stamp, id)** is compared by stamp first, then by id, and everyone agrees on that order.

## 4. Code structure

| Class | What it does |
|---|---|
| `SrswCell<V>` | Layer 0. One `volatile` field with one writer and one reader. A small `Owner` check rejects a second writer or reader thread. |
| `Owner` | Binds a role (writer or reader of a cell) to the first thread that uses it and rejects others. Can be switched off. |
| `Stamped<T>` | Immutable record `(stamp, value)`. |
| `Mrsw<T>` | Interface: `write(value)`, `read(reader)`. |
| `MrswRegister<T>` | Layer 1. An `n x n` table of `SrswCell<Stamped<T>>`; one writer, `n` readers. Atomic, wait-free. |
| `BrokenMrswRegister<T>` | The same interface without the copy step: only `n` cells. Regular, not atomic. For the demo and tests. |
| `MrmwRegister` | Layer 2. `n` `MrswRegister`s holding `Label(stamp, writer, value)` records; `n` writers and readers, one slot each. Atomic, wait-free. |
| `RegisterModel` | The sequential specification used with `LinChecker`: reads return the latest write. |
| `Demo` | Three scenarios (section 8). |

Each layer uses only the layer below. From `handbook.common` the code uses `Hook`; the demo and tests also use `History`, `LinChecker`, `StallTest`, `Workers` and `Config`.

## 5. Code walkthrough

**MrswRegister.write** (verbatim). The writer stores the new stamped value in each reader's diagonal cell, one after the other:

```java
  public void write(T value) {
    // Only one thread may write: the stamp counter below is a plain field.
    writerOwner.check();
    // A new, larger stamp lets readers tell this write from all earlier ones.
    Stamped<T> stamped = new Stamped<>(++lastStamp, value);
    for (int i = 0; i < readers; i++) {
      // Reader i can see the new value from this volatile store on. Readers further down the
      // diagonal still see the old one; the readers' copy step covers that gap.
      cell(i, i).write(stamped);
      hook.at("mrsw.write.afterCell");
    }
  }
```

**MrswRegister.read** (verbatim). Collect, then copy:

```java
  public T read(int reader) {
    if (reader < 0 || reader >= readers) {
      throw new IndexOutOfBoundsException("reader " + reader + " of " + readers);
    }
    // Step 1: collect column `reader`: the writer's diagonal cell and every other reader's copy.
    // Each cell is one volatile read; another thread may change a cell right after we read it,
    // which is fine because stamps only grow and we keep the highest one we saw.
    Stamped<T> best = cell(0, reader).read();
    for (int row = 1; row < readers; row++) {
      Stamped<T> seen = cell(row, reader).read();
      // Strictly greater: equal stamps carry the same value, so keeping either is the same.
      if (seen.stamp() > best.stamp()) {
        best = seen;
      }
    }
    hook.at("mrsw.read.afterCollect");

    // Step 2: copy the winner into our row, for every other reader's benefit. This is the step the
    // broken version leaves out. The diagonal cell is the writer's, so we skip it.
    // Our row cells only ever receive stamps that are at least as large as before (see the guide),
    // so overwriting is safe.
    for (int col = 0; col < readers; col++) {
      if (col != reader) {
        cell(reader, col).write(best);
      }
    }
    return best.value();
  }
```

The copy is the whole point. Before returning stamp s, reader `reader` writes it into every cell of its own row. Any reader that starts later looks at the cell this reader wrote, so it finds a stamp of at least s.

**BrokenMrswRegister.read** (verbatim). Without the table there is nothing to look at but the reader's own cell:

```java
  public T read(int reader) {
    return cells.get(reader).read().value();
  }
```

**MrmwRegister.collect and write** (verbatim). Every slot reads all `n` single-writer registers and keeps the latest label. A write then publishes a label one stamp larger in its own register:

```java
  private Label collect(int me) {
    Label best = registers.get(0).read(me);
    for (int j = 1; j < slots; j++) {
      Label seen = registers.get(j).read(me);
      if (seen.after(best)) {
        best = seen;
      }
    }
    return best;
  }
```

```java
  public void write(int me, int value) {
    // Step 1: find the biggest label anyone has published. Other writers may publish a bigger one
    // right after we looked; then both of us pick the same or similar stamp, and the id order
    // makes the two labels differ, so they are ordered, which is all that matters.
    Label latest = collect(me);
    hook.at("mrmw.write.afterCollect");
    // Step 2: publish a label one stamp larger in our own register. Only slot `me` writes
    // registers.get(me), which is what makes that register single-writer.
    registers.get(me).write(new Label(latest.stamp() + 1, me, value));
  }
```

A read is just `collect(me).value()`.

## 6. Picture it

The `MrswRegister` table for three readers. Cell `[row][col]` is written by `row` and read by `col`. The writer owns the diagonal.

```
            col 0       col 1       col 2
  row 0   [ W stores ] [ R0 copies ] [ R0 copies ]
  row 1   [ R1 copies ] [ W stores ] [ R1 copies ]
  row 2   [ R2 copies ] [ R2 copies ] [ W stores ]

  reader r: read column r (max stamp)  ->  copy into row r (not the diagonal)  ->  return
```

The bad interleaving, and how the copy step stops it (stamp 1 is the new value; this is exactly scenario 1 of the demo):

```
Writer                   Reader 0                    Reader 1
store [0][0] = (1,new)
  ... paused ...
                         read col 0: (1,new) wins
                         copy (1,new) to [0][1]
                         returns new
                                                     starts after reader 0 returned
                                                     read col 1: [0][1]=(1,new), [1][1]=(0,old)
                                                     max stamp is 1 -> returns new
store [1][1] = (1,new)
```

Without the copy, reader 1 sees only `[1][1] = (0,old)` and returns the old value: new, then old.

For `MrmwRegister`, two writers that collect at the same time:

```
Writer 0                         Writer 1
collect: biggest label (0,0)
                                 collect: biggest label (0,0)
                                 store (1, id 1, 22) in register 1
store (1, id 0, 11) in register 0
read -> biggest label is (1, id 1) -> 22
```

Both used stamp 1, so the id decides: (1, 1) is later than (1, 0), and the register holds 22. The two writes overlapped, so either order was allowed.

## 7. Why it is correct

**The bottom layer.** `SrswCell` is atomic because a `volatile` read returns the latest volatile write. The layers above are built to be atomic too.

**Progress: wait-free.** Every loop runs a fixed number of times, and no loop waits for another thread.

| Call | Steps |
|---|---|
| `MrswRegister.write` | `n` cell stores |
| `MrswRegister.read` | `n` loads and `n - 1` stores |
| `MrmwRegister` read or write | about `n` layer-1 reads, plus one layer-1 write for a write |

The stall tests freeze a thread in the middle of a call and require the others to finish. That can refute wait-freedom but not prove it. The proof is the code: there is nothing to wait for.

**Why `MrswRegister` is atomic.** No single line is the linearization point; that is usual for register constructions. Instead we give an order for all calls: writes by stamp, and each read right after the write whose stamp it returned. That order is legal for a register. It also respects real time, because of two facts:

1. A read that starts after a write returned finds that write's stamp in its own diagonal cell. So it returns at least that stamp.
2. A read that starts after another read returned stamp s finds s in the cell that the first reader copied to. So it returns at least s.

Both facts need the stamps in each cell only ever to increase. The writer's stamps grow. By induction on time, every reader's successive results grow too, because each read collects a column whose cells only grow.

**Why `MrmwRegister` is atomic.** Order the writes by label, and put each read after the write whose label it returned. A write that starts after another write returned collects that write's label, because layer 1 is atomic. So its own label is larger. Two overlapping writes may share a stamp, and the id then gives them a fixed order. Reads cannot go backwards, for the same reason as in layer 1.

**What the tests show.**

- The deterministic test `realRegisterNeverShowsNewThenOld` uses a pause point and always catches a missing copy step.
- `LinChecker` runs 2,000 recorded histories on each register. It also caught a missing copy step on the 8-CPU test machine, in 5 of 5 runs, within the first dozen histories. That depends on timing and is not guaranteed on every machine, so it is a second net.
- A hand-recorded "new, then old" history is rejected for the broken register.

**Not padded.** The cells are separate small objects, and neighbours may share a [cache line](glossary.md#cache-line-and-false-sharing). This is a teaching construction; speed is not the point.

## 8. Run it

```
java -cp target/classes handbook.ex03_registers.Demo
```

Sample output (a real run; it takes under a second, also with `taskset -c 0`):

```
handbook.seed=-8918436359630357995 (replay with -Dhandbook.seed=-8918436359630357995)
handbook.threads=8, seed -8918436359630357995
== Scenario 1: reader A sees new, then reader B must not see old ==
  broken (no copy step): A read 1, then B read 0
  real   (with copy)   : A read 1, then B read 1
== Scenario 2: 300 recorded histories per register ==
  MrswRegister (1 writer, 3 readers): 0 bad histories
  MrmwRegister (4 writers and readers): 0 bad histories
== Scenario 3: the writer freezes in the middle of a write ==
  readers finished while the writer was frozen: true
  after release every reader sees 1
OK
```

What to notice:

- **Scenario 1.** The broken register goes from new (1) to old (0). The real one stays at new.
- **Scenario 2.** No bad history for either register.
- **Scenario 3.** The writer is frozen after it stored one cell. The readers still finish. A lock around the register would prevent that.

## 9. Common mistakes

- **Leaving out the copy step.** The register is then regular only: a later reader can return an older value than an earlier reader did (scenario 1).
- **Writing the diagonal from a reader.** The diagonal belongs to the writer; a second writer breaks the single-writer assumption of the cell. `Owner` turns this into an `IllegalStateException`.
- **Sharing a slot between threads.** Two threads using reader slot `i` both write row `i` and read column `i`. The ownership check rejects it; switching the check off and sharing a slot gives wrong answers, not errors.
- **Comparing stamps the wrong way, or with `>=` and different values.** Taking the lowest stamp returns old values; the stamp must be strictly ordered, and in layer 2 the id must break ties.
- **Trusting hook counts.** A test that counts steps shows the shape of one call, not that no loop could wait; the claim of wait-freedom comes from the code and the stall tests.

## 10. When to use it

Do not use it. A `volatile` field is already an atomic register with many readers and many writers, and `AtomicReference`, `AtomicInteger` and their relatives add compare-and-set on top. The example shows what that hardware guarantee gives you, and how atomic behaviour can be assembled from weaker pieces.

## 11. Try it yourself

1. In `MrswRegister.read` copy only to the cell of the next reader instead of the whole row (`n >= 3`). Which scenario breaks, and which test finds it?
2. Make `MrmwRegister` break ties by the smaller id. Which test fails? Is the register still atomic with that rule, and why?
3. Freeze two readers at `mrsw.read.afterCollect` (`maxFrozen` 2) and let the writer and a third reader run. Do they finish?
