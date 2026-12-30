# Example 2: single-producer single-consumer ring

## 1. What you will learn

You will build a bounded queue for exactly one writer thread and one reader thread, with no compare-and-set at all, and see which memory-ordering rule makes an item visible from one thread to the other. Progress guarantee: **wait-free** for `offer` and `poll`. Book chapter: AMP 3 (concurrent objects and correctness). This is also the one example that uses acquire/release instead of `volatile`.

## 2. The problem

A lock-based queue makes both threads queue up for one lock. If the thread holding it is descheduled, the other cannot move. A general lock-free queue (example 13) avoids locks but retries compare-and-set loops under contention. When you know there is only one producer and one consumer, which is common (a network thread feeding a parser, a logger feeding a writer), all that machinery is wasted effort.

## 3. The idea

Think of a circular conveyor belt with numbered slots. One person only puts parcels on the belt, and a counter `tail` records how many they have ever put on. One other person only takes parcels off, and a counter `head` records how many they have ever taken. Each counter has one writer, so nobody ever fights over it. The producer only needs to look at `head` to know if there is room, and the consumer only needs to look at `tail` to know if there is something to take.

The one subtle thing: when the producer bumps `tail`, the consumer must also be able to see the parcel itself. That is a **happens-before edge**: a rule that says "everything the writer did before this write is visible to a reader that sees this write". We use the index write to carry it.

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

(Comments in the source are trimmed to `// ...`: `t` is our own index, read plainly; `h` is the consumer's index; the slot store is a plain write; the `tail` write is the publish.)

1. Read our own `tail`. We are its only writer, so a plain read is enough.
2. Read the consumer's `head` to see how many items are inside: `tail - head`. If that equals the capacity, return `false`. The caller chooses what to do (spin, drop, back off).
3. Store the item with an ordinary write. Nobody can see it yet, because the consumer only reads slots below `tail`.
4. Publish by writing `tail + 1`. This write is the linearization point.

**`poll`** mirrors it: read `head` (own), read `tail` (other side), return `null` if equal, read the item from the slot, **clear the slot**, then publish `head + 1`. Clearing matters: otherwise the ring keeps finished items alive, and the producer may reuse the slot the moment `head` moves.

**Neither method has a loop.** That is why they are wait-free: the number of steps is fixed.

**Assertion mode.** `new SpscRing<>(cap, ordering, true)` records the first thread to call `offer` and the first to call `poll` with a compare-and-set on an `AtomicReference<Thread>`. A different thread afterwards gets an `IllegalStateException`.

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

Which edge makes the item visible? The consumer's acquire read of `tail` sees the value the producer's release write stored, and everything the producer did before that write (storing the item) is visible after it. In the other direction, the consumer's release write of `head` carries "I am done with the slot" to the producer's acquire read of `head`.

## 7. Why it is correct

- **Linearization points.** A successful `offer` takes effect at its write of `tail`; a successful `poll` at its write of `head`. A `false` from `offer` (full) takes effect at its read of `head`; a `null` from `poll` (empty) at its read of `tail`. This holds for `Ordering.VOLATILE`; for `ACQUIRE_RELEASE` see the last point below.
- **No lost or duplicated item.** Slot `i mod n` is written only when `tail - head < n` and read only when `head < tail`, and each index moves forward by one per success, so each item is written once and read once, in order.
- **Stale reads are safe.** Each side sees the other's index possibly out of date, but only too small: the producer sees an old `head` (so thinks there is less room than there is), the consumer sees an old `tail` (so thinks there is less to take). The error is always on the cautious side.
- **Wait-free.** Each call executes a fixed number of steps with no loop and no waiting on the other thread, so a stalled partner cannot delay it. (A full ring is simply reported to the caller.)
- **Why acquire/release is enough to move the items.** The data flow is one-directional per index, so handing over an item needs only the pairing "release write of an index, acquire read of the same index". Every item arrives intact, once and in order.
- **What acquire/release gives up.** `volatile` adds one total order over both indices, and linearizability needs it. Without it a thread's own index write may still be on its way when the thread reads the other index. Take a ring of two that holds one item, `z`. The producer calls `offer(x)`, `offer(y)` while the consumer calls `poll()`, `poll()`. They can return `true`, `false` (full) and `z`, `null` (empty). No order of the four calls explains that: `y` is refused only if `z` is still inside, and then the second `poll` must find `x`. How often this happens depends on the machine and its load: on two x86 test runs of 2 million tries each it was between 0.001% and 2% with `ACQUIRE_RELEASE`, and never with `VOLATILE`. A `false` or `null` is then a little out of date, which a caller that tries again never notices. `fullAndEmptyNeverContradictEachOtherWithVolatile` checks the `VOLATILE` side. The recorded histories do not show the effect for `ACQUIRE_RELEASE`: the shared clock that `History` reads around every call orders the calls more strictly than the ring does.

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

Notice: zero items out of order in both flavours, and the sum of all items received matches. The throughput lines are only indicative (the demo uses a tiny 1024-slot ring and spins on full or empty, so the two threads meet constantly). Last line: a second thread calling `offer` is rejected in assertion mode.

## 9. Common mistakes

- **Two producers (or two consumers).** Both read the same `tail`, write the same slot, and one item overwrites the other, silently. Use assertion mode in tests.
- **Capacity not a power of two.** The mask would map indices to the wrong slots; the constructor rejects it.
- **Publishing before storing.** Writing `tail` first would let the consumer see an empty slot. The order store-then-publish is the whole algorithm.
- **Forgetting to clear the slot on `poll`.** The ring would keep dead items reachable (a leak).
- **Using plain reads of the other side's index.** The compiler or CPU may hoist or reorder them and the item may appear torn or stale. Use acquire or volatile.
- **Treating `false` or `null` as an error.** They mean "full" and "empty right now"; retry, back off or drop.

## 10. When to use it

The closest JDK class is `ConcurrentLinkedQueue` (unbounded, many producers and consumers, lock-free) or `ArrayBlockingQueue` (bounded, blocking). Prefer them when you cannot guarantee exactly one producer and one consumer, or when you need blocking. Use an SPSC ring for a fixed hand-off between two known threads where latency and allocation matter (the JDK has no SPSC class).

## 11. Try it yourself

1. Swap the order of the two lines in `offer` (publish `tail`, then store the item) and run the tests. Which one catches it, and how often?
2. Change `Ordering.ACQUIRE_RELEASE` to plain reads and writes of the indices. Run the payload test (`itemFieldsAreVisibleToTheConsumer`) many times. Does it fail on your machine? (On x86 it may not: replacing the release write of `tail` and the acquire read with plain accesses was not caught on the author's x86 machine in three runs. On ARM it is likelier. Absence of a failure is not proof.)
3. Make the producer cache the last `head` it read and only re-read it when the ring looks full. Why is that still correct?
