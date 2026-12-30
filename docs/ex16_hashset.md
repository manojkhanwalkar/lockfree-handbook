# Example 16: Split-ordered hash set

Packages `handbook.common.structures` (`SplitOrderedSet.java`, shared with example 25; its tests live in `handbook.ex16_hashset`) and `handbook.ex16_hashset` (`Demo.java`).

## 1. What you will learn

You will build a hash set that can double its table while other threads are using it, without locks and without moving a single item. The trick is to keep every item in one sorted list and sort it by the *bit-reversed* hash. Progress guarantee: `add` and `remove` are **lock-free**; `contains` never writes and never waits (lock-free; wait-free only when there are finitely many possible elements and no two share a key, that is, a hash ignoring its top bit). The resize is one CAS and blocks nobody. AMP chapter: 13.

## 2. The problem

A normal hash table is an array of buckets, each holding a few items. When it gets crowded you allocate a bigger array and re-file every item into its new bucket. Under locks that is easy: stop the world, move, resume. Without locks it is a nightmare: an item is in flight between two buckets, and a concurrent `contains` can look in the wrong one and miss it. Moving items safely means moving them one CAS at a time while everyone else keeps going.

## 3. The idea

Do not move items. Keep them all in **one** sorted list, and make the list's sort order agree with every future table size at once.

Think of a book shelf sorted by the *last* digits of each book's number first. A table of 2 buckets is "last digit even or odd". A table of 4 buckets looks at one more digit. Because the shelf is already sorted from the last digit inwards, the books of each old bucket already sit together, and the bigger table only needs to put a new bookmark in the middle of each group. That is a **split**: the old group is cut where the new bookmark goes.

In code, the sort key is the hash with its bits reversed (`Integer.reverse`). A bucket is not a list of its own but a pointer to a permanent **sentinel** node in the shared list: a node with no item whose key marks where that bucket starts. A lookup begins at its bucket's sentinel instead of at the head, so it walks only a short stretch.

## 4. Code structure

| Class | Role |
|---|---|
| `SplitOrderedSet<T>` | The set: `add`, `remove`, `contains`, plus diagnostics `toList()`, `describe()`, `tableSize()`, `approximateSize()`. Private `Node` (int key, item, markable `next`) and `Window` (pred, curr, match). Takes a `ToIntFunction<T>` hash so tests can force collisions. |
| `Demo` | Prints the list at sizes 2, 4 and 8; a thread frozen before the resize CAS; a concurrent balance check across many resizes. |

Uses from `handbook.common`: `Hook` (pause points `add.beforeCas`, `remove.beforeMark`, `remove.afterMark`, `contains.beforeMarkRead`, `bucket.beforeLink`, `resize.beforeCas`), and in the demo `StallTest`, `Workers`, `Config`. Examples may not import each other, so the node, the `find` walk and the mark-inside-the-pointer pattern are copied from example 15 (`LockFreeListSet`), not called.

## 5. Code walkthrough

**Keys.** An item's key is odd, a sentinel's key is even, so they never collide. Keys compare as *unsigned* ints.

```java
public static int itemKey(int hash) {
  return Integer.reverse(hash | 0x80000000);
}
public static int sentinelKey(int index) {
  return Integer.reverse(index);
}
public static int parent(int index) {
  return index & ~Integer.highestOneBit(index);
}
```

Forcing the top bit on makes the reversed key odd. `parent` is the bucket this one splits from (bucket 3 of 4 splits from bucket 1 of 2).

**find.** Walks from a sentinel, unlinking every marked node on the way (as in example 15). It stops at a live match, or at the first live node with a larger key.

```java
int cmp = Integer.compareUnsigned(curr.key, key);
if (cmp > 0) {
  return new Window<>(pred, curr, null);
}
if (cmp == 0 && matches(curr, item)) {
  return new Window<>(pred, curr, curr);
}
// Smaller key, or an unequal item inside the run: keep walking.
pred = curr;
curr = succ;
```

Different items can have the same key (equal hashes). Those nodes form a *run*. The walk passes the unequal ones using `equals`, so the window it returns for "not found" sits at the **end** of the run.

**add.** Start at the bucket's sentinel (creating it if needed), find the window, then one CAS.

```java
Node<T> node = new Node<>(key, item, w.curr());
// A stall test freezes the thread here: window found, link not yet attempted.
hook.at("add.beforeCas");
// LINEARIZATION POINT (true): when this CAS succeeds the element is in the set. ...
if (w.pred().next.compareAndSet(w.curr(), node, false, false)) {
  grow(count.incrementAndGet());
  return true;
}
```

Two racing adds of the same item both aim at the end of the run, so exactly one CAS succeeds; the loser re-finds, sees the winner's node and returns false.

**Bucket creation.** A bucket is created on first use, parent first. Several threads may race to create the same sentinel; the loser adopts the winner's node.

```java
Node<T> start = sentinelFor(parent(index));
int key = sentinelKey(index);
...
  Window<T> w = find(start, key, null);
  if (w.match() != null) {
    // Another thread linked sentinel `index` first: adopt its node. ...
    sentinel = w.match();
    break;
  }
  Node<T> fresh = new Node<>(key, null, w.curr());
  ...
  if (w.pred().next.compareAndSet(w.curr(), fresh, false, false)) {
    sentinel = fresh;
    break;
  }
```

If two sentinels with one key were linked, a bucket's items would be split between them and a `contains` could miss one.

**Resize.** One CAS, no loop.

```java
if (items > MAX_LOAD * size && size < MAX_BUCKETS) {
  // A stall test freezes the thread here: the decision is made, the table not yet doubled.
  hook.at("resize.beforeCas");
  // The new buckets start empty (null) and fill in on first use; no item is touched.
  tableSize.compareAndSet(size, size << 1);
}
```

**remove and contains.** `remove` marks, then tries once to unlink, exactly as in example 15 (`compareAndSet(succ, succ, false, true)`, not `attemptMark`). `contains` never writes: it starts at the nearest sentinel that already exists (the bucket's own or an ancestor's), walks passing marked nodes, and reads the mark of an equal node. It does not create sentinels, so a lookup in a never-used bucket costs a longer walk, not a write.

## 6. Picture it

Table size 2, items 0 to 7, hash equal to the value (`S` is a sentinel):

```
S0 -> 0 -> 4 -> 2 -> 6 -> S1 -> 1 -> 5 -> 3 -> 7
```

Size 4: new sentinels `S2` (splits from `S0`) and `S3` (splits from `S1`) are linked in place; every old item stays where it was.

```
S0 -> 0 -> 4 -> S2 -> 2 -> 6 -> S1 -> 1 -> 5 -> S3 -> 3 -> 7
```

Two threads racing to create sentinel 1:

```
thread A: add(1)                        thread B: add(3)
parent S0 found; find: window (S0,null)  parent S0 found; find: window (S0,null)
  ... frozen before the link CAS ...      ... frozen before the link CAS ...
A releases: CAS S0.next null -> S1  OK
                                         B releases: CAS fails (S0.next changed)
                                         B re-finds: match S1, adopts it
both then add their item behind S1
```

## 7. Why it is correct

*Linearization points:* a successful `add` at its link CAS; a successful `remove` at its marking CAS; an unsuccessful `add` or `remove` at the read in `find` that showed an equal live node or none. `contains` returning true: the read of the mark of an equal node, which was clear. `contains` returning false: not the mark read. It is a point inside the call at which no equal element was present: the earlier of the read that showed the next larger key or the end, and the moment just before an equal node is linked during the call (the form used for the lock-free list in Herlihy and Shavit). If the walk passed equal nodes, that point is no earlier than the moment the last of them was marked (or the start of the call). A remover and an adder can replace a node by an equal new one while the reader is on its way, so the mark read alone would be wrong; and an equal element can be linked after the walk passed an unequal node, so "the read that showed the larger key" alone would be wrong too. Sentinel creation and resizing change no element, so they need no point.

*Why a resize is invisible:* an add reads the table size once. The table only grows, so the bucket it picks at the old size is an ancestor of the bucket at any later size, and its sentinel is already in the list with a key not larger than the item's. A walk from an ancestor is only longer, never wrong. No item changes position, so no reader can miss one.

*Progress:* `add`, `remove`, `find` and bucket creation retry only when a CAS fails, and a failed CAS means another thread's CAS succeeded: lock-free. A thread frozen after marking, before a link, before a sentinel link, or before the resize CAS blocks nobody: the next `find` unlinks the marked node, the others re-find after a failed CAS, and any other adder that sees the load limit passed makes the same resize CAS (the stale one then fails harmlessly). `contains` writes nothing and retries nothing, so it is lock-free: it finishes unless others keep adding nodes ahead of it. It is wait-free only when there are finitely many possible elements and no two of them share a key. If elements share a key, a remove and a re-add of one of them puts a fresh node at the end of the run, and a walk can keep following fresh nodes for as long as others keep doing that (a probe test saw 1,001 steps for one `contains` with two possible elements of one hash).

*ABA:* garbage collection keeps an unlinked node from being reused while a thread holds it.

## 8. Run it

```
java -cp target/classes handbook.ex16_hashset.Demo
```

```
handbook.seed=1789410343822726446 (replay with -Dhandbook.seed=1789410343822726446)
handbook.threads=8, seed 1789410343822726446
== Scenario 1: doubling the table moves no item ==
size 2: S0 0 4 2 6 S1 1 5 3 7
size 4: S0 0 8 4 S2 2 10 6 S1 1 9 5 S3 3 11 7
size 8: S0 0 16 8 S4 4 20 12 S2 2 18 10 S6 6 22 14 S1 1 17 9 S5 5 21 13 S3 3 19 11 S7 7 23 15
each line's items appear in the next line in the same order: nothing moved
== Scenario 2: a thread freezes before the resize CAS ==
victim froze before doubling: table size 2
two other threads added 200 items: table size 64, items present 209 of 209
== Scenario 3: 8 threads, 4096 keys ==
400000 operations: every key's adds minus removes matches contains; 2034 keys present, table size 1024
OK
```

Notice in scenario 1 that between two lines only sentinels appear: `0 4 2 6` stays `0 8 4 ... 2 10 6` (with new items 8 and 10 added into their buckets). Notice in scenario 2 that the frozen thread never doubled the table, yet it grew to 64. The seed, thread count and the key count in scenario 3 depend on your machine and run.

## 9. Common mistakes

- **Moving items on resize.** Defeats the design; with split ordering the resize is one CAS.
- **Not reversing the hash.** Sorted by plain hash, an old bucket's items are scattered through the list, so a bigger table would have to move them.
- **No top bit on item keys.** An item whose reversed hash is even could equal or precede a sentinel key and be lost behind the wrong bucket. Item keys are odd, sentinel keys even.
- **Signed key comparison.** Sentinel 1 has key `0x80000000`, negative as an `int`; compare with `Integer.compareUnsigned`.
- **Two sentinels for one bucket.** The loser of a creation race must adopt the winner's node.
- **Inserting inside a run of equal keys.** New items go at the run's end, so two racing adds of one item hit the same CAS. Stopping at the first node with an equal key, without scanning the run with `equals`, duplicates items, because the later items of the run are never found. Linking at the end of the run also keeps insertion order.
- **Forgetting the counter on remove.** Add-then-remove cycles would then look like growth and double the table without bound (up to the cap).

## 10. When to use it

The closest JDK class is `ConcurrentHashMap`, which resizes cooperatively with per-bin locks and is the right choice in real code. This set is for learning how a lock-free table can grow without moving items. Limits: the bucket array is allocated once at 2^14 entries (so the table stops growing at 16,384 buckets and the load then rises), and each CAS allocates a pair inside `AtomicMarkableReference`.

## 11. Try it yourself

1. Change `itemKey` to `Integer.reverse(hash)`. Which tests fail, and why can an item then collide with a sentinel?
2. Run the demo's scenario 2 with the gate at `bucket.beforeLink` instead. Let the gate do nothing until the setup is finished (otherwise the main thread freezes itself in the first `add`), and let the victim add the first odd item. Which threads can still finish? Which cannot?
3. Make `contains` call `sentinelFor` instead of `nearestSentinel`. What does `containsAndRemoveDoNotCreateSentinels` show, and what does `contains` lose?
