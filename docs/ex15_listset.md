# Example 15: Ordered list set

Package `handbook.ex15_listset`. Source: `LockFreeListSet.java`, `BrokenFlagListSet.java`, `Demo.java`.

> **Before you start.** Level: core. Read first: [example 13](ex13_msqueue.md). Terms used: [logical deletion and mark](glossary.md#logical-deletion), [sentinel](glossary.md#sentinel), [helping](glossary.md#helping), [linearization point](glossary.md#linearization-point), [lock-free](glossary.md#lock-free).

## 1. What you will learn

You will build a sorted set as a linked list that many threads can change at once without locks. You will see why a "deleted" flag must live inside the pointer it protects.

**Progress guarantee:** `add` and `remove` are lock-free. `contains` is wait-free when the set of possible elements is finite. **AMP chapter:** 9.

## 2. The problem

The list is 5 → 9. One thread adds 7 after 5 while another removes 5:

| Step | Adder: `add(7)` | Remover: `remove(5)` | List from the head |
|---|---|---|---|
| 1 | finds its place: after 5 | | 5, 9 |
| 2 | *stalls* | cuts 5 out of the list | 9 |
| 3 | CAS on 5's pointer: 5 → 7 succeeds | | 9 |

The adder reports success, but 7 hangs behind a node that is no longer in the list. **7 is lost.**

A separate "deleted" flag on node 5 does not help. The adder checks the flag, the remover sets it, and then the adder links its node. The check and the action are two steps, and anything can happen in between.

One lock around the list would avoid all this, but a thread that stalls inside the lock stops everyone.

## 3. The idea

Think of a guest list on paper, where each line ends with an arrow to the next line. To strike a guest off:

1. **Mark.** Write "cancelled" *on the arrow that leaves the guest's line*. From now on the guest is off the list.
2. **Unlink.** Redraw the arrow of the line before, so that it skips the cancelled line.

Whoever wants to add a guest after a cancelled line must change that very arrow. They find it stamped "cancelled" and look for another place. And anyone who walks the list and meets a cancelled line may do step 2 for you.

In code, the word "cancelled" is the mark bit of an `AtomicMarkableReference`: a pointer and a boolean that one CAS checks and changes together. So "check the flag" and "change the pointer" become a single step.

Elements are compared with `compareTo`, never by hash code, so two different elements with equal hashes stay different.

## 4. Code structure

| Class | Role |
|---|---|
| `LockFreeListSet<T extends Comparable<? super T>>` | The set: `add`, `remove`, `contains`, plus two diagnostics, `toList()` and `physicalLength()`. Private `Node` (key and a markable `next`) and `Window` (pred, curr). |
| `BrokenFlagListSet<T>` | The pitfall, deliberately wrong: a separate `deleted` flag. Used by the demo and tests only. |
| `Demo` | Frozen remover, the lost insert, a concurrent balance check. |

Uses from `handbook.common`: `Hook` (pause points `add.beforeCas`, `remove.beforeMark`, `remove.afterMark` and `contains.beforeMarkRead`), and in the demo `StallTest`, `Workers`, `Config`. Examples may not import each other, so the hash set and skip list examples copy the `find` pattern rather than call this class.

## 5. Code walkthrough

**find.** Walks from the head sentinel. It reads a node's successor and mark together, and unlinks every marked node it meets.

```java
boolean[] marked = {false};
Node<T> succ = curr.next.get(marked);
while (marked[0]) {
  // curr is logically deleted. Unlink it: pred.next must still be (curr, unmarked); ...
  if (!pred.next.compareAndSet(curr, succ, false, false)) {
    continue retry;
  }
  // Unlinked (by us). curr is gone; look at its successor.
  curr = succ;
  ...
}
// curr is live. Stop at the first key that is not smaller than the target.
if (curr.key.compareTo(key) >= 0) {
  return new Window<>(pred, curr);
}
```

If the unlink CAS fails, `pred` changed or was itself marked, so the walk restarts from the head.

**add.** Find the window, build the node privately, then one CAS.

```java
Node<T> node = new Node<>(item, w.curr());
// A stall test freezes the thread here: window found, link not yet attempted.
hook.at("add.beforeCas");
// Step 3: link it, only if pred still points at curr and pred is not marked.
// LINEARIZATION POINT (true): when this CAS succeeds the element is in the set.
if (w.pred().next.compareAndSet(w.curr(), node, false, false)) {
  return true;
}
```

The CAS expects "points at `curr`, **not marked**". If `pred` has been marked meanwhile, the CAS fails and `add` starts again. This is what saves the 7 of section 2.

**remove.** Mark first, then try once to unlink.

```java
if (!victim.next.compareAndSet(succ, succ, false, true)) {
  continue;
}
// A stall test freezes the thread here: marked, not yet unlinked.
hook.at("remove.afterMark");
// Step 3: try once to unlink. ...
w.pred().next.compareAndSet(victim, succ, false, false);
return true;
```

The mark CAS is the linearization point. It is `compareAndSet(succ, succ, false, true)` and not `attemptMark`. The method `attemptMark` also reports success when the node is already marked, so two removers could both return true.

**contains.** No CAS, no restart, no write:

```java
Node<T> curr = head.next.getReference();
while (curr != null && curr.key.compareTo(item) < 0) {
  curr = curr.next.getReference();
}
...
return curr != null && curr.key.compareTo(item) == 0 && !curr.next.isMarked();
```

A marked node is still linked, so `contains` reads its mark and answers `false`.

## 6. Picture it

```
quiescent:        head -> [1] -> [2] -> [3] -> null
remove(2) marks:  head -> [1] -> [2]* -> [3] -> null     (* mark on 2's next; 2 is already gone)
a later find:     head -> [1] -> [3] -> null             (pred 1's next CAS (2,false) -> (3,false))
```

Two threads interleaving (the pitfall, then the fix):

```
adder: add(7), pred = [5]          remover: remove(5)
reads 5.next = null
  ... frozen before its CAS ...    marks 5 (CAS 5.next null,false -> null,true)
                                   unlinks 5 from the head
resumes: CAS 5.next expects (null,false)
  fixed set: sees (null,true), CAS fails, retries, 7 goes after the head
  separate flag: 5.next still null, CAS succeeds, 7 hangs behind an unlinked node: lost
```

## 7. Why it is correct

**Where each call takes effect (linearization points).** A marked node counts as absent. Unlinking it later changes nothing that a caller can see.

| Call | Linearization point |
|---|---|
| `add` returns true | its link CAS |
| `add` returns false | the read during `find` that showed an equal live element |
| `remove` returns true | its marking CAS |
| `remove` returns false | the read during `find` that showed no such element |
| `contains` returns true | its read of the mark of the matching node; the mark was clear |
| `contains` returns false | *not* its last read; see below |

**Why `contains` = false is special.** A walk can stand on a node that has been removed, while an adder links the key elsewhere. So the element can be present at the moment of the last read, although "false" is a correct answer for the call as a whole. The point is instead:

- **The walk found the matching node, but marked:** the moment that node was marked.
- **The walk found no matching node:** the read of the pointer that skipped the key. If the node that holds this pointer had itself been removed, it is the moment that node was marked.

If the marking came before the call, take the call's start.

**Progress.**

- `add`, `remove` and `find` are lock-free. They retry only when a CAS fails, and a failed CAS means that another thread's CAS succeeded.
- A thread frozen after marking blocks nobody. The next `find` that passes the node unlinks it.
- `contains` makes at most one step per node on its path and never waits. With finitely many possible elements the path is bounded, so it is wait-free. With unlimited elements, other threads can keep linking new nodes ahead of it. Then it is only guaranteed to finish if they stop.

**Why the mark must be in the pointer.** The link CAS expects the exact pair (successor, unmarked). Marking changes that pair. So a link CAS prepared before the mark cannot succeed after it. There is no gap between "check" and "act".

**No ABA problem.** Garbage collection never reuses an unlinked node while a thread still holds it. The price of keeping pointer and mark together in plain Java: each CAS allocates a new immutable pair inside `AtomicMarkableReference`.

## 8. Run it

```
java -cp target/classes handbook.ex15_listset.Demo
```

```
handbook.seed=-7771057878844381742 (replay with -Dhandbook.seed=-7771057878844381742)
handbook.threads=8, seed -7771057878844381742
== Scenario 1: a remover freezes after marking ==
victim marked 2 and froze: contains(2)=false, live=[1, 3], nodes still linked=3
another thread added 4: live=[1, 3, 4], nodes still linked=3
== Scenario 2: separate flag versus mark in the pointer ==
after add(7) raced with remove(5): separate flag keeps 7 = false, marked pointer keeps 7 = true
== Scenario 3: 8 threads, 64 keys ==
400000 operations: every key's adds minus removes matches contains; 33 keys present, sorted=true
OK
```

What to notice:

- **Scenario 1.** `contains(2)` is already `false` while three nodes are still linked: the marked node is still there. After another thread's `add(4)`, the list is again exactly as long as its contents, because that `add` unlinked node 2 on its way.
- **Scenario 2.** The same interleaving on both sets. Only the marked pointer keeps the 7.

The seed and the thread count depend on your machine. The key count in scenario 3 varies by run.

## 9. Common mistakes

- **A separate deleted flag.** Checking a flag and then changing the pointer are two steps. A remover that slips in between makes the new node land behind an unlinked one (`BrokenFlagListSet`).
- **`attemptMark` for the remove.** It succeeds on an already marked node, so two removers of one element could both report success. For that, both must be past `find` before either marks. `removerThatLostTheMarkRaceReportsFalse` forces exactly this by freezing one remover at `remove.beforeMark`.
- **Unlinking in `contains`.** `contains` never writes; it passes marked nodes and reads their mark. Adding writes would make it restart on failure and lose the wait-free claim.
- **Comparing hash codes.** Two elements with equal hashes would collapse into one. Always use `compareTo`; elements that compare equal are the same element.
- **Forgetting the restart in `find`.** If the unlink CAS fails and `find` just goes on, it may return a window whose `pred` is itself marked.

## 10. When to use it

The closest JDK class is `ConcurrentSkipListSet`, a sorted lock-free set with `O(log n)` operations; use it in real code. This list is `O(n)` per operation, so it suits learning and as the bottom layer of a skip list (example 17) or a bucket of a hash set (example 16).

## 11. Try it yourself

1. In `add`, replace the link CAS by one that ignores the mark (read `isMarked()` and pass it as expected). Which test fails, and what does it show?
2. Freeze three removers at `remove.afterMark` (`maxFrozen` 3). Can one other thread still add and remove? How many nodes are linked afterwards?
3. Why must `toList()` be called weakly consistent rather than as a snapshot? Construct a run in which it returns a list that was never the set's content.
