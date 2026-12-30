# Example 17: Skip list set

Package `handbook.ex17_skiplist` (`Demo`). The class `LockFreeSkipList` lives in `handbook.common.structures`, because example 18 reuses it; its tests stay with this example.

## 1. What you will learn

You will build a sorted set with `O(log n)` searches out of the lock-free list of example 15, and see why the **bottom level alone** defines membership while the levels above only help searches. Progress guarantee: `add` and `remove` are **lock-free**; `contains` is **wait-free** when the set of possible elements is finite (the same condition as example 15). AMP chapter: 14.

## 2. The problem

Example 15's list is correct but a search walks about `n / 2` nodes. A balanced tree is fast but rebalancing needs many pointers to change together. A skip list gets logarithmic searches with a trick that needs no rebalancing: every node flips coins to decide how many "express lanes" it joins. The hard part is doing that lock-free: one insert touches several levels, each linked by its own CAS, and a remover can arrive between two of them.

## 3. The idea

Think of a subway line with local and express trains. The local line stops at every station (the bottom level). Some stations are also on an express line, a few on a super-express line. To find a station you ride the fastest line as far as you can without overshooting, drop down a line, and repeat.

Each node has a **height** drawn at random (level `L` with probability `2^-L`), and one markable `next` pointer per level. Three rules make it safe:

1. **The bottom level is the truth.** An element is in the set exactly when its node is linked, and not marked, at level 0. Upper levels may be missing a node or hold a node already removed below; searches still end at the right place because they finish at level 0.
2. **Add links bottom first, then upward.** The bottom CAS is the add. A thread frozen after it has a correct set; upper links are only an optimisation.
3. **Remove marks top down, bottom last.** The bottom mark is the removal, and exactly one remover wins it. Any thread that meets a marked node at some level unlinks it at that level.

## 4. Code structure

| Class | Role |
|---|---|
| `LockFreeSkipList<T extends Comparable<? super T>>` | The set: `add`, `remove`, `contains`; `bottomLevel()`, a sorted iterator over the live elements for example 18; diagnostics `toList`, `levelKeys`, `markedLinked`, `searchSteps`. Private `Node` (key, one markable `next` per level). In `handbook.common.structures`. |
| `Demo` | The level structure and search cost, a frozen adder, a concurrent balance check, a drain with `bottomLevel()`. |

Uses from `handbook.common`: `Hook` (pause points `skip.beforeBottomLink`, `skip.afterBottomLink`, `skip.beforeUpperLink`, `skip.beforeBottomMark`, `skip.afterBottomMark`, `skip.beforeMarkRead`), and in the demo `StallTest`, `Workers`, `Config`. Examples may not import each other, so `find` and the mark-in-the-pointer idea are copied from example 15, and the skip list sits in `common.structures` for example 18 to import (see `DEVIATIONS.md`).

**For example 18 (priority queue).** `bottomLevel()` returns an `Iterator<T>` over the bottom level in increasing order. It never writes, so it cannot block anyone, and it skips marked nodes. It is weakly consistent. `remove(key)` returns true for exactly one caller per element, so `deleteMin` is: walk `bottomLevel()` and return the first key whose `remove` you win (scenario 4 of the demo does exactly this). Example 18 imports the class from `handbook.common.structures`.

## 5. Code walkthrough

**find.** One top-down descent that fills `preds[l]` and `succs[l]` for every level and unlinks every marked node it passes, at the level where it passes it. Written for `level` from the top to 0, inside the `retry` loop:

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

**add, upper levels.** This is where most skip lists go wrong. Each level needs three checks: the node is not being removed, its own pointer at that level aims at the current successor, and the predecessor still points where we expect:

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

The marked check stops the build when a remover got in. A level link can still succeed just after the remover marked the node (the link CAS changes the *predecessor's* pointer, and the node's own mark is not in there), so the cleanup `find` at the end cuts out a marked node left linked above.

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

**contains.** No CAS, no restart, no write: a descent that only reads (`lowerBound`), then one mark read. The descent walks past marked nodes, but it goes down a level only from a node that is not marked:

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

*Linearization points:* a successful `add` at its bottom link CAS; a successful `remove` at its bottom marking CAS; an unsuccessful `add` at the `find` read that saw an equal live bottom node; an unsuccessful `remove` at the `find` read that saw none (or, if the node it read from had been removed meanwhile, when that node was marked), or, when a concurrent remover won the bottom mark, at that remover's marking CAS. `contains` returning true linearizes at its read of the bottom mark (clear). `contains` returning false does **not** linearize at that read: it linearizes when the matching node was marked. With no matching node, it linearizes at the read of the pointer that skipped the key, or when the node holding that pointer was marked, if it had been removed. (If the marking came before the call, take the call's start.) The reason is the one in example 15: the key can have been added again, elsewhere, before the last read.

*Progress:* `add`, `remove` and `find` retry only when a CAS fails, and a failed CAS means another thread's CAS succeeded, so some call always finishes (lock-free). A thread frozen at any hook point blocks nobody: after the bottom link its node is already in the set; after the bottom mark the next `find` that passes unlinks it. `contains` takes at most one step per node on its path and never waits; it is wait-free only if just finitely many elements are possible, otherwise it finishes if other threads stop adding ahead of it.

*Why upper levels may lie:* the descent only uses them to choose where to start at level 0. A node missing above makes a search slower, never wrong. A node still linked above after being removed is marked at that level, so `find` unlinks it and `contains` steps past it. `contains` must not go *down* from such a node: its lower pointers froze when it was removed, so a node added later is invisible from there, and `contains` would report a present element as absent (`StaleUpperLinkContainsTest` builds this interleaving). A node whose mark is clear at an upper level was still linked at the bottom at that moment, because the bottom is marked last, so going down from it is safe. One more case needs care: a new node of an *equal* key could be linked in front of a removed old one, and `find` stops at the first live node with a key not smaller than its own, so it would never reach the dead node behind. The adder therefore cuts out an equal-key neighbour at each level before linking (`EqualKeyStuckNodeTest` builds exactly this interleaving).

*What the tests can see:* three stall tests freeze one thread (after the bottom mark, before the bottom link, after the bottom link) and require other threads to finish; each was shown to fail against a version with `synchronized` on `add` or `remove`, by a named assertion (every call made while a thread is frozen runs under `assertTimeoutPreemptively`). Deterministic tests freeze a thread at the other three points and check the exact state. They cannot show the absence of a loop, and the claim that `contains` is wait-free rests on the argument above, not on a test. At rest every test checks the example's invariants: no level has a marked node linked, and each level is a sub-sequence of the one below. Garbage collection removes ABA: an unlinked node is not reused while a thread holds it.

## 8. Run it

```
java -cp target/classes handbook.ex17_skiplist.Demo
```

```
handbook.seed=-6854709606103991563 (replay with -Dhandbook.seed=-6854709606103991563)
handbook.threads=8, seed -6854709606103991563
== Scenario 1: levels and search cost ==
level 3: [3, 4, 11, 13, 21, 22]
level 2: [3, 4, 5, 11, 13, 21, 22, 24]
level 1: [2, 3, 4, 5, 7, 11, 12, 13, 17, 19, 20, 21, 22, 24]
level 0: [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24]
1024 keys: a search steps over 8.3 nodes on average; the plain list of example 15 steps over about n/2 = 512
== Scenario 2: an adder is frozen between its levels ==
adder linked 5 at the bottom and froze: contains(5)=true, level 1=[1, 9], level 0=[1, 5, 9]
after remove(5) and release: add returned true, level 1=[1, 9], level 0=[1, 9]
== Scenario 3: 8 threads, 64 keys ==
400000 operations: every key's adds minus removes matches contains; 30 keys present; marked nodes still linked at rest: 0
== Scenario 4: 8 threads drain 2000 keys ==
2000 keys removed, each exactly once; the set is empty: true
OK
```

Scenario 1 prints the levels of 24 keys and the average number of nodes a search steps over in a 1,024-key list (about 8 here) against the `n / 2 = 512` of example 15's list. Scenario 2 shows 5 in the set (`contains(5)=true`) while level 1 does not list it yet. The seed, the shape of the levels and the key count in scenario 3 differ per run.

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
