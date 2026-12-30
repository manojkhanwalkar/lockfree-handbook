# Example 2: single-producer single-consumer ring

> **Before you start.** Level: intro. Read first: [example 1](ex01_progress.md). Terms used: [volatile](glossary.md#volatile), [happens-before](glossary.md#happens-before), [acquire and release](glossary.md#acquire-and-release), [wait-free](glossary.md#wait-free), [linearization point](glossary.md#linearization-point).

## 1. What you will learn

You will build a bounded queue for exactly one writer thread and one reader thread, with no compare-and-set at all. You will see which memory-ordering rule makes an item visible from one thread to the other. This is the one example that also uses acquire/release instead of `volatile`.

**Progress guarantee:** wait-free, for `offer` and `poll`. **AMP chapter:** 3.

## 2. The problem

One thread produces items, another consumes them: a network thread feeds a parser, a logger feeds a file writer. The general solutions do more than this needs.

- **A queue with a lock** makes both threads compete for the lock. If the thread that holds it stalls, the other cannot move.
- **A lock-free queue for many threads** (example 13) has no lock, but it retries CAS loops when threads collide.

With only two threads we can do better. But one mistake is easy to make. Suppose the producer announces an item *before* it stores the item:

| Step | Producer | Consumer |
|---|---|---|
| 1 | says "slot 0 is filled" | |
| 2 | | sees that slot 0 is filled |
| 3 | | reads slot 0: nothing there yet |
| 4 | stores A in slot 0 | |

Writing the two lines in the right order in the source is not enough either. For ordinary writes, the compiler and the processor may let the other thread see them in a different order.

## 3. The idea

Think of a circular conveyor belt with numbered slots.

- One person only puts parcels on. A counter `tail` records how many they have ever put on.
- Another person only takes parcels off. A counter `head` records how many they have ever taken.

Each counter has **one writer**, so nobody ever fights over it. The producer looks at `head` to see whether there is room. The consumer looks at `tail` to see whether there is something to take.

One thing is subtle. When the consumer sees the new `tail`, it must also see the parcel. Java calls such a promise a **happens-before edge**: everything the writer did before this write is visible to a reader that sees this write. The write of the counter carries that edge.

## 4. Code structure

| Class | What it does |
|---|---|
| `handbook.common.structures.SpscRing<T>` | The ring. `offer`, `poll`, `capacity`, `ordering`. Taught here, reused by example 25, so it lives in `common.structures`. |
| `SpscRing.Ordering` | `VOLATILE` or `ACQUIRE_RELEASE`: which memory-ordering flavour the ring uses. |
| `SpscRing.OwnerGuard` (private) | Assertion mode: remembers the first producer and consumer threads and rejects others. |
| `handbook.ex02_spsc.Demo` | Moves five million items through both flavours and shows the assertion mode. |

It uses `handbook.common.Workers`, `Config`, `Backoff`, `Stopwatch` (demo and tests) and `Conservation` (tests). The ring itself uses only the JDK.

## 5. Code walkthrough

**Construction.** The capacity must be a power of two, so a slot is found with a mask instead of a division: `index & (capacity - 1)`.

```java
this.slots = new Object[capacity];
this.mask = capacity - 1;
```

**`offer`.**

```java
long t = tail;
// ...
long h = acquireRelease ? (long) HEAD.getAcquire(this) : (long) HEAD.getVolatile(this);
// ...
if (t - h >= slots.length) {
  // ...
  return false;
}
// ...
slots[(int) (t & mask)] = item;
// ...
if (acquireRelease) {
  TAIL.setRelease(this, t + 1);
} else {
  TAIL.setVolatile(this, t + 1);
}
return true;
```

The comments in the source are trimmed to `// ...`. Step by step:

1. Read our own `tail` into `t`. We are its only writer, so a plain read is enough.
2. Read the consumer's `head` into `h`. The ring holds `t - h` items. If that equals the capacity, return `false`. The caller chooses what to do: spin, drop or back off.
3. Store the item with an ordinary write. Nobody can see it yet, because the consumer only reads slots below `tail`.
4. Publish by writing `tail + 1`. This write is the linearization point.

**`poll`** is the mirror image:

1. Read `head` (our own) and `tail` (the other side). If they are equal, return `null`.
2. Read the item from its slot, then **clear the slot**. Otherwise the ring would keep finished items alive. Clear it before step 3, because the producer may reuse the slot the moment `head` moves.
3. Publish `head + 1`.

**Neither method has a loop.** That is why they are wait-free: the number of steps is fixed.

**Assertion mode.** `new SpscRing<>(cap, ordering, true)` remembers the first thread that calls `offer` and the first that calls `poll`. A different thread that calls the same method later gets an `IllegalStateException`.

## 6. Picture it

Capacity 4, state before, during and after one `offer` and one `poll`:

```
start        slots [ . ][ . ][ . ][ . ]   head=0 tail=0   (empty)
offer(A)     slots [ A ][ . ][ . ][ . ]   head=0 tail=1   tail written last
offer(B)     slots [ A ][ B ][ . ][ . ]   head=0 tail=2
poll() -> A  slots [ . ][ B ][ . ][ . ]   head=1 tail=2   slot cleared, then head written
```

Two threads, one item (P = producer, C = consumer):

```
P: read head (0)             C: read tail (0) -> empty, return null
P: store A into slot 0
P: release-write tail = 1  ----happens-before---->  C: acquire-read tail (1)
                                                    C: read slot 0 -> A  (guaranteed to see A)
                                                    C: clear slot 0
                                  <----happens-before----  C: release-write head = 1
P: acquire-read head (1): slot 0 is free to reuse
```

Which edge makes the item visible? The consumer's acquire read of `tail` sees the value that the producer's release write stored. So it also sees everything the producer did before that write, including storing the item.

The other direction works the same way. The consumer's release write of `head` tells the producer "I am done with this slot".

## 7. Why it is correct

**Where each call takes effect (linearization points).** This table holds for `Ordering.VOLATILE`. The last part of this section explains `ACQUIRE_RELEASE`.

| Call | Linearization point |
|---|---|
| `offer` returns `true` | its write of `tail` |
| `offer` returns `false` (full) | its read of `head` |
| `poll` returns an item | its write of `head` |
| `poll` returns `null` (empty) | its read of `tail` |

**No item is lost or doubled.** Slot `i mod n` is written only when `tail - head < n` and read only when `head < tail`. Each index moves forward by one per success. So each item is written once and read once, in order.

**An old value is safe.** Each side may see an old value of the other's index, but an old value is only ever too small. With an old `head` the producer sees less room than there is. With an old `tail` the consumer sees fewer items than there are. Both errors are on the careful side.

**Wait-free.** Each call takes a fixed number of steps, with no loop and no waiting. A stalled partner cannot delay it. A full ring is simply reported to the caller.

### What acquire/release keeps, and what it gives up

**It keeps the items safe.** Handing over an item needs only one pairing: a release write of an index and an acquire read of the same index. Every item arrives intact, once and in order.

**It gives up linearizability.** `volatile` adds one total order over both indices, and linearizability needs it. Without it, a thread's own index write may still be on its way when the thread reads the other index.

Take a ring of capacity two that holds one item, `z`:

| Producer | Consumer |
|---|---|
| `offer(x)` returns `true` | `poll()` returns `z` |
| `offer(y)` returns `false` (full) | `poll()` returns `null` (empty) |

No order of these four calls explains the results. `y` is refused only if `z` is still inside. But then the second `poll` must find `x`.

How often this happens depends on the machine and its load. In several x86 runs of 2 million tries each it was between 0.001% and 2% with `ACQUIRE_RELEASE`, and never with `VOLATILE`. The `false` or `null` is then a little out of date, which a caller that tries again never notices.

**What the tests show.** `fullAndEmptyNeverContradictEachOtherWithVolatile` checks the `VOLATILE` side. The recorded histories do not show the effect for `ACQUIRE_RELEASE`. `History` reads a shared clock around every call, and that clock orders the calls more strictly than the ring does.

## 8. Run it

```
java -cp target/classes handbook.ex02_spsc.Demo
```

Sample output (your numbers will differ):

```
handbook.seed=-976454397947332269 (replay with -Dhandbook.seed=-976454397947332269)
Seed -976454397947332269 (replay with -Dhandbook.seed)
VOLATILE ring: 1,084,770 ops/s (indicative only, not a benchmark)
VOLATILE: 5000000 items, out of order 0, ok
ACQUIRE_RELEASE ring: 2,490,166 ops/s (indicative only, not a benchmark)
ACQUIRE_RELEASE: 5000000 items, out of order 0, ok
Second producer rejected in assertion mode: true
OK
```

What to notice:

- No item is out of order in either flavour, and the sum of all items received matches.
- The throughput lines are only indicative. The ring has just 1024 slots and the demo spins when it is full or empty, so the two threads meet constantly.
- In the last line, a second thread that calls `offer` is rejected in assertion mode.

## 9. Common mistakes

- **Two producers (or two consumers).** Both read the same `tail`, write the same slot, and one item overwrites the other, silently. Use assertion mode in tests.
- **Capacity not a power of two.** The mask would map indices to the wrong slots; the constructor rejects it.
- **Publishing before storing.** Writing `tail` first would let the consumer see an empty slot. The order store-then-publish is the whole algorithm.
- **Forgetting to clear the slot on `poll`.** The ring would keep dead items reachable (a leak).
- **Using plain reads of the other side's index.** The compiler or CPU may hoist or reorder them and the item may appear torn or stale. Use acquire or volatile.
- **Treating `false` or `null` as an error.** They mean "full" and "empty right now"; retry, back off or drop.

## 10. When to use it

The JDK has no queue for exactly one producer and one consumer. The closest classes are `ConcurrentLinkedQueue` (unbounded, many threads, lock-free) and `ArrayBlockingQueue` (bounded, blocking). Prefer them when you cannot guarantee one thread on each side, or when you need blocking. Use this ring for a fixed hand-off between two known threads, where latency and allocation matter.

## 11. Try it yourself

1. Swap the order of the two lines in `offer` (publish `tail`, then store the item) and run the tests. Which one catches it, and how often?
2. Change `Ordering.ACQUIRE_RELEASE` to plain reads and writes of the indices. Run the payload test (`itemFieldsAreVisibleToTheConsumer`) many times. Does it fail on your machine? It may not: on the author's x86 machine, plain accesses to `tail` were not caught in three runs. On ARM a failure is likelier. That a test passes is not proof.
3. Make the producer cache the last `head` it read and only re-read it when the ring looks full. Why is that still correct?
