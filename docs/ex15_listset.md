# Example 15: Ordered list set

Package `handbook.ex15_listset`. Source: `LockFreeListSet.java`, `BrokenFlagListSet.java`, `Demo.java`.

## 1. What you will learn

You will build a sorted set as a linked list that many threads can change at once without locks, and see why a "deleted" flag must live inside the pointer it protects. Progress guarantee: `add` and `remove` are **lock-free**; `contains` is **wait-free** when the set of possible elements is finite. AMP chapter: 9.

## 2. The problem

A list guarded by one lock is simple, but a thread descheduled inside the lock stops everyone. The lock-free version has two hard parts. First, a node cannot be cut out with one CAS if a neighbour may be changing at the same moment. Second, a thread that checks "is this node deleted?" and then acts on the answer can be wrong a nanosecond later: the check and the action are two steps.

## 3. The idea

Think of a guest list on a clipboard, where each line ends with an arrow to the next line. To strike a guest off, you do not erase the line at once: first you write "cancelled" *on the arrow leaving that line* (step one, **mark**). Anyone who now tries to add a guest after that line finds the arrow stamped and knows the line is going away. Then someone redraws the arrow of the previous line to skip it (step two, **unlink**). Anyone walking the list who meets a cancelled line may do step two for you.

In code the stamp is the mark bit of an `AtomicMarkableReference`: a pointer and one boolean that a single CAS reads and changes together. Elements are compared with `compareTo`, never by hash code, so equal hashes cannot make two different elements look the same.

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

The CAS expects "points at `curr`, **not marked**". If `pred` has been marked meanwhile, the CAS fails and `add` starts again.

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

The mark CAS is the linearization point. It uses `compareAndSet(succ, succ, false, true)` and not `attemptMark`, because `attemptMark` also reports success when the node is already marked, and two removers would both return true.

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

*Linearization points:* a successful `add` at its link CAS; a successful `remove` at its marking CAS; an unsuccessful call at the read during `find` that showed an equal live element (for `add`) or none (for `remove`); `contains` returning true at its read of the mark of the first node not smaller than the key (the mark was clear). A `contains` returning false does not linearize at that mark read: it linearizes at the moment the matching node was marked. If there was no matching node, it linearizes at the read of the pointer that skipped the key or, when the node holding that pointer had itself been removed, at the moment that node was marked. (If the marking came before the call, take the call's start.) Reason: a traversal can stand on a removed node while an adder links the key elsewhere, so the element can be present at the last read although the call correctly returns false. Unlinking changes nothing a caller can see, because a marked node already counts as absent.

*Progress:* `add`, `remove` and `find` retry only when a CAS fails, and a failed CAS means another thread's CAS succeeded, so some call always finishes (lock-free). A thread frozen after marking blocks nobody: the next `find` that passes the node unlinks it. `contains` makes at most one step per node on its path and never waits, so it is wait-free if only finitely many elements are possible (a bounded list). With unlimited elements, other threads can keep linking new nodes ahead of it, so it is then guaranteed to finish only if they stop.

*Why the mark is in the pointer:* the link CAS expects the exact pair (successor, unmarked). Marking changes that pair, so a link CAS prepared before the mark cannot succeed after it. There is no moment between "check" and "act".

*ABA:* garbage collection keeps an unlinked node from being reused while a thread still holds it. Each CAS also allocates a new immutable pair inside `AtomicMarkableReference`; that is the cost of keeping pointer and mark together in plain Java.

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

Notice in scenario 1 that `contains(2)` is already `false` while three nodes are still linked (the marked node is still there), and that after another thread's `add(4)` the list is again exactly as long as its contents. Scenario 2 is the same interleaving on both sets. The seed and thread count depend on your machine; the key count in scenario 3 varies by run.

## 9. Common mistakes

- **A separate deleted flag.** Checking a flag, then CASing the pointer, is two steps. A remover that slips in between makes the insert land behind an unlinked node and vanish (`BrokenFlagListSet`).
- **`attemptMark` for the remove.** It succeeds on an already marked node, so two removers of one element both report success. The double success needs both removers past `find` before either marks; `removerThatLostTheMarkRaceReportsFalse` forces exactly that by freezing one remover at `remove.beforeMark`.
- **Unlinking in `contains`.** `contains` never writes; it passes marked nodes and reads their mark. Adding writes would make it restart on failure and lose the wait-free claim.
- **Comparing hash codes.** Two elements with equal hashes would collapse into one. Always use `compareTo`; elements that compare equal are the same element.
- **Forgetting the restart in `find`.** If the unlink CAS fails and `find` just goes on, it may return a window whose `pred` is itself marked.

## 10. When to use it

The closest JDK class is `ConcurrentSkipListSet`, a sorted lock-free set with `O(log n)` operations; use it in real code. This list is `O(n)` per operation, so it suits learning and as the bottom layer of a skip list (example 17) or a bucket of a hash set (example 16).

## 11. Try it yourself

1. In `add`, replace the link CAS by one that ignores the mark (read `isMarked()` and pass it as expected). Which test fails, and what does it show?
2. Freeze three removers at `remove.afterMark` (`maxFrozen` 3). Can one other thread still add and remove? How many nodes are linked afterwards?
3. Why must `toList()` be called weakly consistent rather than as a snapshot? Construct a run in which it returns a list that was never the set's content.
