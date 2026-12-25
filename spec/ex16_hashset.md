### 16. Split-ordered hash set

- **Build:** `SplitOrderedSet<T>`, taking a hash function so that tests can force collisions.
- **How it works:** All items live in one ordered list, sorted by the bit-reversed hash. Buckets are pointers into that list, each to a permanent sentinel node. Doubling the table moves no items, because each bucket splits in place.

```java
int itemKey(int hash)      { return Integer.reverse(hash | 0x80000000); }  // odd
int sentinelKey(int index) { return Integer.reverse(index); }              // even
int parent(int index)      { return index & ~Integer.highestOneBit(index); }
int bucket(int hash)       { return hash & (tableSize.get() - 1); }
```

- **Ordering:** Compare keys with `Integer.compareUnsigned`. Items with equal keys form a run: scan the whole run with `equals`, and insert only at its end. Two racing adds of the same item then collide on the same CAS.
- **Bucket creation:** Initialise a bucket on first use, creating its parent first. Racing threads must agree on one sentinel; a loser adopts the winner’s node.
- **Resizing:** Double `tableSize` by CAS when average load passes 4, up to a fixed maximum of 2^14 buckets.
- **Progress:** Lock-free. A successful resize CAS never blocks readers.
- **Demo:** Print the list with sentinels at sizes 2, 4 and 8, showing that items do not move.
- **Tests:** As example 15, plus a run with `hash = x % 3` to force long collision runs, and a run that crosses several resizes under load.
