### 17. Skip list set

- **Build:** `LockFreeSkipList<T extends Comparable<? super T>>` with `add`, `remove`, `contains`, and a bottom-level traversal that example 18 needs.
- **How it works:** Every node has a markable `next` per level. The bottom level alone defines membership; higher levels are shortcuts. Add links the bottom first, then upward. Remove marks from the top down, and the bottom mark decides which thread removed the item.
- **Linking upper levels:** This is where most implementations go wrong. A concurrent `find` can return new successors, or the node may already be deleted.

```java
// after the bottom-level CAS has succeeded, for each level 1 .. height-1
while (true) {
    Node expected = node.next[level].get(marked);
    if (marked[0]) break build;                        // being removed
    if (expected != succs[level]
            && !node.next[level].compareAndSet(expected, succs[level], false, false))
        break build;                                   // lost to a remover
    if (preds[level].next[level].compareAndSet(succs[level], node, false, false)) break;
    find(value, preds, succs);                         // refresh neighbours
    if (succs[0] != node) break build;                 // already removed
}
// after the build loop: clean up if a remover got in
if (node.next[0].isMarked()) find(value, preds, succs);
```

- **Progress:** `add` and `remove` are lock-free. `contains` is wait-free under the same finite-key condition as example 15.
- **Hook:** `skip.afterBottomLink`, `skip.afterBottomMark`.
- **Demo:** Print the level structure, and the average nodes visited per search against example 15’s expected `n / 2`.
- **Tests:** As example 15, with 8 keys (high conflict) and 1,000 keys. At rest, no level may contain a marked node, and each level must be a sub-sequence of the one below.
