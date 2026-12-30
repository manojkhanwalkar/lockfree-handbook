# Example 16: Split-ordered hash set

Packages `handbook.common.structures` (`SplitOrderedSet.java`, shared with example 25; its tests live in `handbook.ex16_hashset`) and `handbook.ex16_hashset` (`Demo.java`).

> **Before you start.** Level: advanced. Read first: [example 15](ex15_listset.md), whose list this one uses. Terms used: [sentinel](glossary.md#sentinel), [logical deletion and mark](glossary.md#logical-deletion), [CAS](glossary.md#cas), [lock-free](glossary.md#lock-free), [linearization point](glossary.md#linearization-point).

## 1. What you will learn

You will build a hash set that can double its table while other threads are using it, without locks and without moving a single item. The trick is to keep every item in one list, sorted by the *bit-reversed* hash.

**Progress guarantee:**

- `add` and `remove` are lock-free. The resize is one CAS and blocks nobody.
- `contains` never writes and never waits. It is lock-free. It is wait-free only when there are finitely many possible elements and no two of them share a key (the key is the hash without its top bit).

**AMP chapter:** 13.

## 2. The problem

A normal hash table is an array of buckets. When it gets crowded, you allocate a bigger array and move every item to its new bucket. With a lock that is easy: stop everyone, move, resume. Without one, a reader can look at the wrong moment:

| Step | Resizer moves item 6 from bucket 2 to bucket 6 | Reader: `contains(6)` |
|---|---|---|
| 1 | takes 6 out of bucket 2 | |
| 2 | | looks in bucket 2: not there |
| 3 | | looks in bucket 6: not there |
| 4 | puts 6 into bucket 6 | |

The reader answers "no", although 6 was in the set all the time. Moving items safely would need many careful CASes while everyone else keeps going.

## 3. The idea

**Do not move items at all.** Keep them all in one sorted list, and choose a sort order that suits every future table size at once.

Think of a book shelf. With 2 buckets, a book's bucket is the *last* binary digit of its number. With 4 buckets, it is the last *two* digits, and so on. So sort the shelf by the last digit first, then by the one before it, and so on. Now the books of each bucket stand together, for every table size:

| Table size | The items 0 to 7 in shelf order, grouped by bucket |
|---|---|
| 2 | (0 4 2 6) (1 5 3 7) |
| 4 | (0 4) (2 6) (1 5) (3 7) |
| 8 | (0) (4) (2) (6) (1) (5) (3) (7) |

Doubling the table moves no book. It only puts a new bookmark in the middle of each group. That is a **split**.

In code:

- **The sort key** is the hash with its bits reversed (`Integer.reverse`).
- **A bookmark** is a permanent *sentinel* node in the list: it has no item, and its key marks where the bucket starts.
- **A bucket** is just a pointer to its sentinel. A lookup starts there instead of at the head, so it walks only a short stretch.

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

Forcing the top bit on makes the reversed key odd. `parent` is the bucket that this one splits from: bucket 3 of 4 splits from bucket 1 of 2.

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

Different items can have the same key, when their hashes are equal. Those nodes form a *run*. The walk compares with `equals` and passes the unequal ones. So for "not found", the window it returns sits at the **end** of the run.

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

**remove** marks, then tries once to unlink, exactly as in example 15: `compareAndSet(succ, succ, false, true)`, not `attemptMark`.

**contains** never writes. It starts at the nearest sentinel that already exists, the bucket's own or an ancestor's. It walks past marked nodes and reads the mark of an equal node. It does not create sentinels, so a lookup in a never-used bucket costs a longer walk, not a write.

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

**Where each call takes effect (linearization points).** Creating a sentinel and resizing change no element, so they need no point.

| Call | Linearization point |
|---|---|
| `add` returns true | its link CAS |
| `remove` returns true | its marking CAS |
| `add` or `remove` returns false | the read in `find` that showed an equal live node, or none |
| `contains` returns true | the read of the mark of an equal node; the mark was clear |
| `contains` returns false | a point inside the call at which no equal element was present; see below |

**Why `contains` = false is special.** Neither of the two obvious reads is right:

- *The mark read* alone would be wrong. A remover and an adder can replace a node by an equal new one while the reader is on its way.
- *The read that showed the next larger key* (or the end of the list) alone would be wrong too. An equal element can be linked after the walk passed an unequal node.

So take the **earlier** of two moments: the read that showed the larger key or the end, and the moment just before an equal node is linked during the call. This is the form that Herlihy and Shavit use for the lock-free list. If the walk passed equal nodes, that point is no earlier than the moment the last of them was marked (or the start of the call).

**Why nobody notices a resize.** An `add` reads the table size once. The table only grows. So the bucket picked at the old size is an ancestor of the bucket at any later size. Its sentinel is already in the list, with a key not larger than the item's. A walk from an ancestor is longer, never wrong. No item changes position, so no reader can miss one.

**Progress of `add` and `remove`: lock-free.** They, `find` and the creation of buckets retry only when a CAS fails, and a failed CAS means that another thread's CAS succeeded. A frozen thread blocks nobody:

| Frozen | What the others do |
|---|---|
| after marking | the next `find` unlinks the marked node |
| before linking a node or a sentinel | they link theirs; if that changed the same spot, the frozen thread's CAS fails later and it looks again |
| before the resize CAS | any other adder that sees the load limit passed makes the same CAS; the old one then fails harmlessly |

**Progress of `contains`: lock-free, sometimes wait-free.** It writes nothing and retries nothing. It finishes unless others keep adding nodes ahead of it. It is wait-free only when there are finitely many possible elements and no two of them share a key. If two share a key, one of them can be removed and added again, which puts a fresh node at the end of the run. A walk can follow such fresh nodes for as long as others keep doing that. A probe test saw 1,001 steps for one `contains`, with two possible elements of one hash.

**No ABA problem.** Garbage collection never reuses an unlinked node while a thread holds it.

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

What to notice:

- **Scenario 1.** From one line to the next, the old items keep their order: `0 4 2 6` becomes `0 8 4 ... 2 10 6`. Only sentinels and new items (here 8 and 10) appear between them.
- **Scenario 2.** The frozen thread never doubled the table, yet it grew to 64.

The seed, the thread count and the key count in scenario 3 depend on your machine and run.

## 9. Common mistakes

- **Moving items on resize.** Defeats the design; with split ordering the resize is one CAS.
- **Not reversing the hash.** Sorted by plain hash, an old bucket's items are scattered through the list, so a bigger table would have to move them.
- **No top bit on item keys.** An item whose reversed hash is even could equal or precede a sentinel key and be lost behind the wrong bucket. Item keys are odd, sentinel keys even.
- **Signed key comparison.** Sentinel 1 has key `0x80000000`, negative as an `int`; compare with `Integer.compareUnsigned`.
- **Two sentinels for one bucket.** The loser of a creation race must adopt the winner's node.
- **Inserting inside a run of equal keys.** New items go to the end of the run, so two racing adds of one item hit the same CAS. An `add` that stops at the first node with an equal key, without comparing the rest of the run with `equals`, would add duplicates, because it never finds the later items.
- **Forgetting the counter on remove.** Add-then-remove cycles would then look like growth and double the table without bound (up to the cap).

## 10. When to use it

The closest JDK class is `ConcurrentHashMap`. It resizes cooperatively with per-bin locks and is the right choice in real code. This set is for learning how a lock-free table can grow without moving items.

It has two limits. The bucket array is allocated once, with 2^14 entries, so the table stops growing at 16,384 buckets and the load then rises. And each CAS allocates a pair inside `AtomicMarkableReference`.

## 11. Try it yourself

1. Change `itemKey` to `Integer.reverse(hash)`. Which tests fail, and why can an item then collide with a sentinel?
2. Run the demo's scenario 2 with the gate at `bucket.beforeLink` instead. Let the gate do nothing until the setup is finished; otherwise the main thread freezes itself in the first `add`. Let the victim add the first odd item. Which threads can still finish? Which cannot?
3. Make `contains` call `sentinelFor` instead of `nearestSentinel`. What does `containsAndRemoveDoNotCreateSentinels` show, and what does `contains` lose?
