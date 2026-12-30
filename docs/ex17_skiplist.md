# Example 17: Skip list set

Package `handbook.ex17_skiplist` (`Demo`). The class `LockFreeSkipList` lives in `handbook.common.structures`, because example 18 reuses it; its tests stay with this example.

> **Before you start.** Level: advanced. Read first: [example 15](ex15_listset.md); this is the same list on several levels. Terms used: [logical deletion and mark](glossary.md#logical-deletion), [helping](glossary.md#helping), [linearization point](glossary.md#linearization-point), [weakly consistent](glossary.md#weakly-consistent), [wait-free](glossary.md#wait-free).

## 1. What you will learn

You will build a sorted set with `O(log n)` searches on top of the ideas of example 15. You will see why the **bottom level alone** says what is in the set, while the levels above only make searches faster.

**Progress guarantee:** `add` and `remove` are lock-free. `contains` is wait-free when the set of possible elements is finite, the same condition as in example 15. **AMP chapter:** 14.

## 2. The problem

Example 15's list is correct but slow: a search walks about `n / 2` nodes. A balanced tree is fast, but rebalancing must change many pointers together.

A **skip list** gets fast searches without rebalancing. Every node flips coins to decide how many "express lanes" it joins. The new difficulty is that one insert now touches several levels, each with its own CAS, and a remover can arrive in between:

| Step | Adder: `add(5)` | Remover: `remove(5)` | Where 5 is linked |
|---|---|---|---|
| 1 | links 5 at level 0 | | level 0 |
| 2 | *stalls* | finds 5 and removes it | nowhere |
| 3 | links 5 at level 1 | | level 1, although it was removed |

Without care, a removed node becomes reachable again.

## 3. The idea

Think of a subway with local and express trains. The local line stops at every station. Some stations are also on an express line, and a few on a super-express line. To find a station, ride the fastest line as far as you can without overshooting, change down one line, and repeat.

Each node has a random **height** (it reaches level `L` with probability `2^-L`) and one markable `next` pointer per level. Three rules make this safe:

1. **The bottom level is the truth.** An element is in the set exactly when its node is linked, and not marked, at level 0. Every search ends at level 0. So it does not matter if an upper level misses a node, or still holds one that was removed.
2. **Add from the bottom up.** The link at level 0 *is* the add. The upper links only make searches faster. If a thread freezes after the first link, the set is correct.
3. **Remove from the top down.** Mark the upper levels first and the bottom last. The mark at level 0 *is* the removal, and exactly one remover wins it. Any thread that meets a marked node on some level unlinks it there.

## 4. Code structure

| Class | Role |
|---|---|
| `LockFreeSkipList<T extends Comparable<? super T>>` | The set: `add`, `remove`, `contains`; `bottomLevel()`, a sorted iterator over the live elements for example 18; diagnostics `toList`, `levelKeys`, `markedLinked`, `searchSteps`. Private `Node` (key, one markable `next` per level). In `handbook.common.structures`. |
| `Demo` | The level structure and search cost, a frozen adder, a concurrent balance check, a drain with `bottomLevel()`. |

Uses from `handbook.common`: `Hook` (pause points `skip.beforeBottomLink`, `skip.afterBottomLink`, `skip.beforeUpperLink`, `skip.beforeBottomMark`, `skip.afterBottomMark`, `skip.beforeMarkRead`), and in the demo `StallTest`, `Workers`, `Config`. Examples may not import each other, so `find` and the mark-in-the-pointer idea are copied from example 15, and the skip list sits in `common.structures` for example 18 to import (see `DEVIATIONS.md`).

**For example 18 (priority queue).** Two methods matter there:

- `bottomLevel()` returns an iterator over the bottom level in increasing order. It never writes, it skips marked nodes, and it is weakly consistent.
- `remove(key)` returns true for exactly one caller per element.

So "delete the smallest" is: walk `bottomLevel()` and return the first key whose `remove` you win. Scenario 4 of the demo does exactly this.

## 5. Code walkthrough

**find.** One descent from the top level to the bottom. On every level it records the nodes before and after the key (`preds[level]`, `succs[level]`), and it unlinks every marked node it passes. This runs inside the `retry` loop:

```java
for (int level = MAX_LEVELS - 1; level >= 0; level--) {
  Node<T> curr = pred.next[level].getReference();
  while (curr != null) {
    // Read curr's successor at this level together with curr's mark at this level.
    Node<T> succ = curr.next[level].get(marked);
    if (marked[0]) {
      // curr is deleted at this level: cut it out. pred.next[level] must still be
      // (curr, unmarked); if not, our view is stale, so start again from the head.
      if (!pred.next[level].compareAndSet(curr, succ, false, false)) {
        continue retry;
      }
      curr = succ;
    } else if (curr.key.compareTo(key) < 0) {
      pred = curr;
      curr = succ;
    } else {
      break;
    }
  }
  preds[level] = pred;
  succs[level] = curr;
}
```

If an unlink CAS fails, `pred` changed or was marked, so the descent restarts from the head. Only the bottom level's answer says whether the key is present.

**add, bottom level.** The new node is built privately with every pointer aimed at what `find` saw, then one CAS at level 0:

```java
// LINEARIZATION POINT (true): once this CAS succeeds the item is in the set. It fails if
// preds[0] was marked or changed; nothing was published, so retry from a fresh find.
if (!preds[0].next[0].compareAndSet(succs[0], node, false, false)) {
  continue;
}
// A stall test freezes the thread here: in the set, upper levels not yet linked.
hook.at("skip.afterBottomLink");
linkUpperLevels(item, node, top, preds, succs);
```

**add, upper levels.** This is the most delicate part. Before each link, three things must hold:

- the node is not being removed;
- its own pointer at that level aims at the current successor;
- the predecessor still points where we expect.

```java
build:
for (int level = 1; level <= top; level++) {
  while (true) {
    // Re-read our own pointer at this level; a remover marks them from the top down.
    Node<T> expected = node.next[level].get(marked);
    if (marked[0]) {
      break build; // being removed: stop building, do not link a deleted node
    }
    // An equal key ahead of us at this level is an older node of the same element that a
    // remover is deleting: find stops at the first live node with key >= ours, so it never
    // reaches a dead node hidden behind us. Cut it out before linking in front of it.
    if (succs[level] != null && succs[level].key.compareTo(item) == 0) {
      find(item, preds, succs);
      if (succs[0] != node) {
        break build; // the node is no longer at the bottom: it was removed
      }
      continue;
    }
    // find may have shown new neighbours since we set our pointer: aim at them. This CAS fails
    // only if a remover marked the pointer in between.
    if (expected != succs[level]
        && !node.next[level].compareAndSet(expected, succs[level], false, false)) {
      break build;
    }
    hook.at("skip.beforeUpperLink");
    // Link into this level: preds[level] must still point at succs[level] and be unmarked.
    if (preds[level].next[level].compareAndSet(succs[level], node, false, false)) {
      break;
    }
    // The window at this level is stale: look again.
    find(item, preds, succs);
    if (succs[0] != node) {
      break build; // the node is no longer at the bottom: it was removed
    }
  }
}
// A remover may have marked the node while we were linking a level: that level's CAS can
// succeed after the mark, leaving a marked node linked above. One find unlinks it.
if (node.next[0].isMarked()) {
  find(item, preds, succs);
}
```

The check of the mark stops the build when a remover got in. One gap remains. The link CAS changes the *predecessor's* pointer, and the new node's own mark is not part of that. So a link can still succeed just after the remover marked the node. The `find` at the end repairs this: it cuts out a marked node that is still linked above.

**remove.** Mark from the top down, then win or lose the bottom mark:

```java
// Mark from the top down. Upper marks are only an announcement ("do not build on this node");
// several removers may all mark them, so attemptMark is fine here.
for (int level = victim.topLevel(); level >= 1; level--) {
  Node<T> succ = victim.next[level].get(marked);
  while (!marked[0]) {
    victim.next[level].attemptMark(succ, true);
    succ = victim.next[level].get(marked);
  }
}
Node<T> succ = victim.next[0].get(marked);
// A stall test freezes the thread here: victim found, upper levels marked, bottom not yet.
hook.at("skip.beforeBottomMark");
while (true) {
  if (marked[0]) {
    // LINEARIZATION POINT (false): another remover's bottom mark CAS came first.
    return false;
  }
  // LINEARIZATION POINT (true): the bottom mark decides who removed the item. compareAndSet,
  // not attemptMark: attemptMark also succeeds on an already marked node, so two removers
  // would both report true.
  if (victim.next[0].compareAndSet(succ, succ, false, true)) {
    // A stall test freezes the thread here: removed, not yet unlinked anywhere.
    hook.at("skip.afterBottomMark");
    // Unlink the victim at every level; find cuts out every marked node it passes.
    find(item, preds, succs);
    return true;
  ...
```

The upper marks only announce "do not build on this node", so `attemptMark` is fine there. The bottom mark uses `compareAndSet(succ, succ, false, true)` for the reason example 15 gave.

**contains.** No CAS, no restart, no write. It is a descent that only reads (`lowerBound`), then one read of the mark. The descent may walk *past* marked nodes, but it goes *down* a level only from a node that is not marked:

```java
Node<T> succ = curr.next[level].get(marked);
// Go down only from a node that is not marked. A late upper link can show a removed node
// here until its adder's cleanup find has run (see linkUpperLevels).
if (!marked[0]) {
  pred = curr;
}
curr = succ;
```

Then, back in `contains`:

```java
Node<T> curr = lowerBound(item, null);
// A stall test freezes the thread here: node found, mark not yet read.
hook.at("skip.beforeMarkRead");
// LINEARIZATION POINT (true): this mark read found the mark clear. Not the point for false.
return curr != null && curr.key.compareTo(item) == 0 && !curr.next[0].isMarked();
```

**bottomLevel.** The iterator keeps one node of look-ahead and skips nodes whose bottom mark is set:

```java
private final class BottomIterator implements Iterator<T> {
  private Node<T> ahead = liveAfter(head);

  @Override
  public boolean hasNext() {
    return ahead != null;
  }

  @Override
  public T next() {
    Node<T> returned = ahead;
    if (returned == null) {
      throw new NoSuchElementException();
    }
    ahead = liveAfter(returned);
    return returned.key;
  }

  /** First node after {@code node} at the bottom whose mark is clear, or null. */
  private Node<T> liveAfter(Node<T> node) {
    Node<T> curr = node.next[0].getReference();
    while (curr != null && curr.next[0].isMarked()) {
      curr = curr.next[0].getReference();
    }
    return curr;
  ...
```

## 6. Picture it

```
level 2:  head ----------------------> [7] ----------------------> null
level 1:  head ---------> [3] -------> [7] ------> [12] ---------> null
level 0:  head -> [1] --> [3] -> [5] -> [7] -> [9] -> [12] -> [15] -> null
```

Adder and remover racing over node 5 (height 2) after the bottom link:

```
adder: add(5)                          remover: remove(5)
links 5 at level 0   <- 5 is in the set now
  ... frozen ...                       marks 5 at level 2, 1, then 0  <- 5 is out
                                       unlinks 5 at level 0 (not linked above yet)
resumes: level 1 pointer of 5 is marked -> stop building
         cleanup find: nothing left to cut
```

## 7. Why it is correct

**Where each call takes effect (linearization points).** Only level 0 counts.

| Call | Linearization point |
|---|---|
| `add` returns true | its bottom link CAS |
| `add` returns false | the read in `find` that saw an equal live node at the bottom |
| `remove` returns true | its bottom marking CAS |
| `remove` returns false, no such element | the read in `find` that saw none; if the node it read from had been removed meanwhile, the moment that node was marked |
| `remove` returns false, another remover won | that remover's marking CAS |
| `contains` returns true | its read of the bottom mark, which was clear |
| `contains` returns false, matching node found but marked | the moment that node was marked |
| `contains` returns false, no matching node | the read of the pointer that skipped the key; if the node holding that pointer had been removed, the moment that node was marked |

If a marking in the last two rows came before the call, take the call's start. A `contains` that returns false does **not** take effect at its last read, for the reason given in example 15: by then the key may have been added again, elsewhere.

**Progress.**

- `add`, `remove` and `find` are lock-free. They retry only when a CAS fails, and a failed CAS means that another thread's CAS succeeded.
- A thread frozen at any pause point blocks nobody. After the bottom link its node is already in the set. After the bottom mark the next `find` that passes unlinks the node.
- `contains` takes at most one step per node on its path and never waits. It is wait-free only if finitely many elements are possible. Otherwise it finishes if other threads stop adding ahead of it.

**Why the upper levels may be wrong.** They only choose where the walk on level 0 starts. A node missing above makes a search slower, never wrong. A removed node still linked above is marked there, so `find` unlinks it and `contains` steps past it.

**Why `contains` must not go down from a removed node.** The lower pointers of a removed node are frozen at the moment of its removal. A node added later cannot be seen from there, so `contains` would report a present element as absent. `StaleUpperLinkContainsTest` builds this interleaving. Going down from a node whose mark is clear at an upper level is safe: the bottom is marked last, so that node was still linked at the bottom at that moment.

**Why the adder looks for an equal key.** A new node could be linked in front of a removed old node with an *equal* key. `find` stops at the first live node with a key not smaller than its own, so it would never reach the dead node behind. The adder therefore cuts out an equal neighbour at each level before it links. `EqualKeyStuckNodeTest` builds exactly this interleaving.

**No ABA problem.** Garbage collection never reuses an unlinked node while a thread holds it.

**What the tests can and cannot show.**

- Three stall tests freeze one thread (before the bottom link, after it, and after the bottom mark) and require the others to finish. Each was shown to fail, by a named assertion, against a version with `synchronized` on `add` or `remove`.
- Deterministic tests freeze a thread at the other three points and check the exact state.
- At rest, every test checks that no level has a marked node linked and that each level is a sub-sequence of the one below.
- No test can show the absence of a loop. That `contains` is wait-free rests on the argument above.

## 8. Run it

```
java -cp target/classes handbook.ex17_skiplist.Demo
```

```
handbook.seed=7903488875604173688 (replay with -Dhandbook.seed=7903488875604173688)
handbook.threads=8, seed 7903488875604173688
== Scenario 1: levels and search cost ==
level 3: [2, 23]
level 2: [1, 2, 6, 7, 9, 17, 23]
level 1: [1, 2, 6, 7, 8, 9, 11, 12, 16, 17, 20, 22, 23]
level 0: [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24]
1024 keys: a search steps over 8.3 nodes on average; the plain list of example 15 steps over about n/2 = 512
== Scenario 2: an adder is frozen between its levels ==
adder linked 5 at the bottom and froze: contains(5)=true, level 1=[1, 9], level 0=[1, 5, 9]
after remove(5) and release: add returned true, level 1=[1, 9], level 0=[1, 9]
== Scenario 3: 8 threads, 64 keys ==
400000 operations: every key's adds minus removes matches contains; 37 keys present; marked nodes still linked at rest: 0
== Scenario 4: 8 threads drain 2000 keys ==
2000 keys removed, each exactly once; the set is empty: true
OK
```

What to notice:

- **Scenario 1.** The levels of 24 keys. In a list of 1,024 keys a search steps over 8.3 nodes on average, against about 512 for example 15's list.
- **Scenario 2.** 5 is in the set (`contains(5)=true`) although level 1 does not list it yet.

The seed, the shape of the levels and the key count in scenario 3 differ per run.

## 9. Common mistakes

- **Linking upper levels without re-checking the mark.** A remover may be deleting the node; linking it above leaves a deleted node reachable.
- **Not aiming the node's own pointer at the new successor.** After a `find` refresh the successor at that level may have changed, and the node would skip over live nodes.
- **No cleanup `find` after a stopped build.** A level link that lands after the mark leaves a marked node linked above.
- **Going down from a removed node in `contains`.** Its lower pointers are frozen, so the search misses everything added after the removal.
- **`attemptMark` for the bottom mark.** Two removers of one element would both report success.
- **Unlinking in `contains`.** It must never write, or it loses its wait-free claim.
- **Treating upper levels as membership.** Only level 0 counts; asking an upper level "is it there?" gives wrong answers for nodes that are half-built or half-removed.

## 10. When to use it

The JDK's `ConcurrentSkipListSet` and `ConcurrentSkipListMap` are production skip lists; use them in real code. This one allocates a small pair per CAS inside `AtomicMarkableReference` and one array per node, which a tuned implementation avoids. It is the right model for a lock-free sorted set, for range scans (`bottomLevel()`) and, in example 18, for a priority queue.

## 11. Try it yourself

1. In `linkUpperLevels` delete the final `if (node.next[0].isMarked())` cleanup. Which test fails, and what state does it show?
2. Make `contains` return `curr != null && key equal` without reading the mark. Which two tests fail?
3. Lower the probability of a taller node to `1/4`. How do the numbers in scenario 1 change, and why?
