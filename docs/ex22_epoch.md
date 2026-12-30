# Example 22: Epoch-based reclamation

## 1. What you will learn

You will see the second classic answer to "when may a pooled node be reused?": instead of publishing every node a thread uses (example 21), a thread announces only *when* it started reading, and a retired node is recycled once every announced reader has moved on by two epochs. **Progress guarantee:** `pin`, `unpin`, `retire`, `tryAdvance`, `collect` and `peek` are wait-free, `push` and `pop` are lock-free, and reclamation is **not robust**: one thread that stays pinned stops all recycling. **AMP chapter:** 19.

Java's garbage collector makes this unnecessary for ordinary heap nodes. Examples 21 and 22 pool nodes on purpose, so you can see what C++ and off-heap Java code must handle.

## 2. The problem

The problem is the one from example 21: a thread that has read a pointer to a node may still be *using* the node when another thread unlinks and recycles it. In this example recycling overwrites the node's value with a poison marker (`Long.MIN_VALUE`), so a use after free shows up as that value.

Hazard pointers pay on every access (publish, then re-read) and bound the garbage. Epochs do less work per access (one volatile write per *operation*, against a publish plus a re-read for every node a hazard pointer protects) and give up the bound. This guide counts operations; it did not measure speed.

## 3. The idea

Think of a bus with numbered shifts. Passengers (readers) board by writing the current shift number on a card. The depot (the epoch) may move to the next shift only when every boarded passenger's card shows the current number. A node removed from the road is tagged with the shift number at the moment it was removed. Once the depot is two shifts ahead, nobody who could have seen the node is still on board, so it can be scrapped.

In code: **pin** copies the global epoch into your cell; **unpin** clears it. **retire** puts an unlinked node on your private list tagged with a *fresh read* of the global epoch. **tryAdvance** moves the global epoch up by one if every pinned thread's cell equals it. **collect** recycles the nodes whose tag is at least two behind.

The catch is in "every pinned thread": one thread that never leaves its critical section keeps the epoch from moving, so nothing retired from then on is ever recycled.

## 4. Code structure

| Class | What it does |
|---|---|
| `EpochDomain<N>` | `pin`, `unpin`, `retire`, `tryAdvance`, `collect`; the epoch cells, the retired lists, the counters. Takes a `Recycler` that receives each node that is safe to reuse. |
| `EpochStack` | A Treiber stack of `long` values (`push`, `pop`, `peek`) whose nodes come from per-thread free lists and are poisoned when recycled. |
| `BrokenEpochDomain<N>` | Tags a retired node with the retiring thread's *pinned* epoch instead of a fresh read. Package-private, broken on purpose. |
| `Schedule` | The scripted early-recycle schedule (package-private), used by `Demo` and the tests. |
| `Demo` | The schedule on the broken and the correct domain, a frozen reader, and a random load. |

From `handbook.common` it uses `Hook`, `StallTest.Gate`, `Workers`, `Conservation` and `Config`; the tests add `LinChecker`. Nothing is shared with example 21: `EpochStack` has the same `push(me, value)`, `pop(me)`, `peek(me)`, `POISON` and `nodesAllocated()`, so the two demos can be compared without importing each other. Example 21's guide has the hazard-pointer numbers.

The epoch cells and statistics are arrays with a stride of 16 longs and a stride of padding at both ends, so one thread's hot cell never shares a cache line with another's or with the array header.

## 5. Code walkthrough

**pin** (`EpochDomain.pin`, verbatim):

```java
  public void pin(int me) {
    checkThread(me);
    int c = cell(me);
    if (cells.getPlain(c) != INACTIVE) {
      throw new IllegalStateException("thread " + me + " is already pinned");
    }
    cells.set(c, global.get());
  }
```

One read of the global epoch and one volatile write; the plain read of the own cell only rejects a double pin.

**tryAdvance** (verbatim):

```java
  public long tryAdvance(int me) {
    checkThread(me);
    long current = global.get();
    for (int t = 0; t < threads; t++) {
      long pinned = cells.get(cell(t));
      if (pinned != INACTIVE && pinned != current) {
        return current; // t is pinned in an older epoch: it may still use nodes retired in it
      }
    }
    hook.at("epoch.beforeAdvance");
    // LINEARIZATION POINT when it succeeds. Failure: someone else advanced from the same epoch.
    return global.compareAndSet(current, current + 1) ? current + 1 : global.get();
  }
```

**collect** (comments trimmed, `...` marks the statistics):

```java
    long now = global.get();
    ...
    while (head < tail && tags[me][head] + 2 <= now) {
      N node = (N) nodes[me][head];
      nodes[me][head] = null; // do not keep recycled nodes reachable from the list
      head++;
      recycler.recycle(me, node);
      recycled++;
    }
```

A thread's tags never decrease (the epoch only grows), so the list is sorted and `collect` stops at the first node that is too young.

**pop** (`EpochStack.pop`, verbatim):

```java
  public Long pop(int me) {
    domain.pin(me);
    try {
      while (true) {
        Node node = top.get();
        if (node == null) {
          return null; // LINEARIZATION POINT for an empty stack: this read of null
        }
        hook.at("epoch.whilePinned");
        // Safe to read: we pinned before reading top, so nobody recycles the node.
        Node below = node.next;
        long value = node.value;
        hook.at("stack.beforePopCas");
        // LINEARIZATION POINT when it succeeds: the node is unlinked.
        if (top.compareAndSet(node, below)) {
          domain.retire(me, node); // tagged with a fresh read of the epoch, after the unlink
          return value;
        }
        // Lost the race: another thread changed the top. We stay pinned and read it again.
      }
    } finally {
      domain.unpin(me);
    }
  }
```

**The recycler** poisons the node (`node.value = POISON; node.next = null`) and puts it on the free list of the thread whose `collect` found it. Free lists are per thread, so taking a node from one needs no CAS. A free list holds at most `4 * batch` nodes; extra nodes go to the garbage collector. The price: a recycled node belongs to the thread that popped it, so a thread that only pushes never gets one back and allocates every time.

**The list cap.** A thread's retired list holds at most `limit` nodes (default 65,536). A node retired past the cap is dropped for the garbage collector and counted by `dropped()`. In Java that is safe; in C++ it would be a leak. It is a safety net, not a bound by design: the cap test shows the list growing to the cap first (the demo's scenarios stay under it).

**The pitfall.** `retire` must tag the node with a *fresh read* of the global epoch, taken after the unlink (`tagFor`). `BrokenEpochDomain` tags with the retiring thread's pinned epoch, which may lag the global one by one.

**The schedule.** Three thread ids: reader 0, rival 1, helper 2 (only advances the epoch). The rival pushes 7 and starts `pop`: it pins at epoch 0 and reads the top node. At `stack.beforePopCas` the epoch advances to 1 (the rival is at 0, the current epoch, so nothing stops it) and the reader starts `peek`: it pins at epoch 1, reads the same node and freezes at `epoch.whilePinned`. The rival pops the node and retires it: the correct domain tags it 1, the broken one 0 (the rival's pinned epoch). The epoch advances to 2 (the only pinned thread, the reader, is at 1) and the rival collects. Tag 1 needs epoch 3, so the correct domain keeps the node. Tag 0 needs only 2, so the broken domain recycles the node under the pinned reader. The reader resumes and reads the node's value: 7, or the poison marker. `peek` is used because it has no CAS; this guide makes no claim about what the same bug does to `pop`, because no test here shows it.

## 6. Picture it

```
 epoch 0                         epoch 1                      epoch 2
 rival pinned at 0               rival (still 0), reader 1    reader (1) is the only pin
 reads node N                    reader reads N, frozen       rival retired N (tag 1 or 0)
                                                              correct: 1 + 2 = 3 > 2, keep N
                                                              broken:  0 + 2 = 2 <= 2, recycle N
```

```
 cells: [0] reader: 1   [1] rival: -   [2] helper: -        global epoch: 2
 rival's list: (N, tag 1)                correct: wait.  broken: recycled, value = POISON
```

The stall that epochs cannot avoid:

```
 cells: [0] reader: 0 (frozen)   [1] -   [2] -   ...        global epoch: 1, can never reach 2
 thread 1's list: (n1, 0) (n2, 1) (n3, 1) (n4, 1) ...       growing with every pop, nothing recycled
```

## 7. Why it is correct

**The two-epoch rule.** A node a reader can still reach was unlinked after the reader's pin became visible, at a moment when the global epoch was some `g`; the retiring thread read its tag after the unlink, so the tag is at least `g`, and the node may be recycled only at epoch `g + 2`. While the reader stays pinned the epoch cannot get there. It can reach `g + 1` in two ways: the reader's cell equals `g`, or another thread had already read the cell, before the pin, in an advance that is still to finish. It cannot reach `g + 2`: that advance has to read the cell after the pin and finds a value of at most `g`, not `g + 1`. (The cell can be older than `g`, if the epoch moved between the reader's read and its write. That only makes the check stricter.) That is why the tag must come from a fresh read after the unlink: a tag taken from the retirer's own pinned epoch can be too small, as the schedule shows.

**Why `pin` must be a volatile write.** The reads of shared pointers that follow `pin` must not move before the write of the cell, or a thread could read a node before it announces itself. A release store would permit that reordering on hardware that reorders a store with a later load. No test here can show the difference, because x86 does not reorder that pair the way a weaker store would allow.

**Linearization points.** `push` and `pop`: the successful CAS on `top`, and for an empty pop the read of null. `peek`: the read of `top`. `tryAdvance`: the successful CAS on the epoch. `pin`, `unpin`, `retire` and `collect` have none: they touch only thread-private data and the thread's own cell.

**Progress.** `pin` is wait-free: one read, one volatile write, no loop. `unpin` is one release store. `tryAdvance` reads `threads` cells and does at most one CAS; a failed CAS means another thread advanced the epoch, which is what it wanted. `collect` and `retire` take a bounded number of steps (at most `limit` nodes) if the `Recycler` is wait-free. `peek` is wait-free; `push` and `pop` are lock-free because a CAS can lose to another thread forever. **Reclamation is not robust:** a thread frozen while pinned lets the epoch advance at most once more, so no node retired afterwards is recycled, and the retired lists grow until the thread unpins or the cap is reached. Example 21's hazard pointers keep at most `2H` nodes waiting per thread however long a reader is frozen; here the only bound is the cap.

**What the tests cannot show.** The use-after-free is shown under a scripted schedule: on the broken domain `peek` returns the poison marker, and the same schedule on the correct domain returns 7; a second test replays the same epoch sequence on the domain alone, with no threads. Random runs check conservation, no poison and linearizability, and cannot prove the absence of a race. The stall tests refute a progress claim, never prove one, and cannot tell lock-free from wait-free. The stall is shown with exact counts: while the reader is frozen `recycledTotal()` stays 0 and the retired count equals the number of pops, then recycling resumes after the unpin. A test that freezes a reader whose path the others never touch would prove nothing; here the others pop, retire and scan the frozen reader's cell, and the test was checked against a mutant that serialises the hook under a lock, which makes it time out.

## 8. Run it

```
java -cp target/classes handbook.ex22_epoch.Demo
```

Sample output (seed and counts vary):

```
== Scenario 1: tag with the pinned epoch (broken) ==
  rival is pinned at epoch 0, read the node, and the epoch advanced to 1
  reader pinned at epoch 1, read the same node, and is frozen
  rival popped the node and retired it; the reader is still pinned
  epoch advanced to 2 (the reader is at 1) and the rival collected: 1 node(s) recycled while the reader is pinned
  reader resumed and its peek returned -9223372036854775808
  peek returned the poison marker: it read a recycled node
== Scenario 2: tag with a fresh read of the epoch (correct) ==
  rival is pinned at epoch 0, read the node, and the epoch advanced to 1
  reader pinned at epoch 1, read the same node, and is frozen
  rival popped the node and retired it; the reader is still pinned
  epoch advanced to 2 (the reader is at 1) and the rival collected: 0 node(s) recycled while the reader is pinned
  reader resumed and its peek returned 7
  the node waited one more epoch and peek returned 7
== Scenario 3: a reader frozen while pinned, 8 threads ==
  while the reader was frozen, the others pushed and popped 21000 times in 126 ms
  nodes recycled meanwhile: 0, waiting on retired lists: 21000, nodes allocated in all: 21001, epoch: 1 (the reader is pinned at 0)
  after the reader resumed: recycled 21000, still waiting 0
handbook.seed=-8410159592344236507 (replay with -Dhandbook.seed=-8410159592344236507)
== Scenario 4: mixed load, 8 threads, seed -8410159592344236507
  160000 pushes used 104273 nodes; recycled 159805; longest retired list 1457 (no algorithmic bound; the cap is 65536)
OK
```

What to notice: in scenario 1 the reader's `peek` returns `-9223372036854775808`, the poison marker, because the node was recycled while the reader was pinned; in scenario 2 the same schedule returns 7 and the node is recycled only after the reader unpins. In scenario 3, with the reader frozen, 21,000 pops recycle nothing: 21,000 nodes wait and 21,001 were allocated (the epoch is stuck at 1, one past the reader's 0). After the reader resumes, all 21,000 are recycled. Example 21's demo ran the same workload shape with its reader frozen and kept the retired count at most `threads * 2H` (49 waiting, bound 128, 112 nodes allocated in all). Scenario 4 shows the no-stall case: most nodes are recycled and the longest list stays far below the cap, but nothing in the algorithm bounds it. The demo runs in about one second, also pinned to one CPU with `taskset -c 0`.

## 9. Common mistakes

- **Tagging with the pinned epoch:** the classic bug. A node retired by a thread pinned at `e` while the epoch is `e + 1` looks one epoch older than it is, and is recycled while a reader pinned at `e + 1` may still use it. `BrokenEpochDomain` shows it; the same schedule on `EpochDomain` is safe.
- **Reading the tag before the unlink:** the tag could be older than the epoch of a reader that found the node in between.
- **Staying pinned too long:** a pin around a slow call, a blocking wait or a debugger breakpoint stops reclamation for everyone. Keep the pinned section short and never block in it.
- **Not pinning before reading a pointer:** a read outside the pin is unprotected.
- **Using a release-only write in `pin`:** it may be reordered after the first read of a shared pointer. This needs a volatile write (or a fence).
- **Pinning twice:** one cell holds one epoch, so `pin` throws if the thread is already pinned, and `unpin` throws if it is not.
- **Retiring a node twice:** the node would be recycled twice and handed to two pushes. The caller must unlink exactly once (a successful CAS gives that).
- **Sharing a thread id:** two threads on one id share a cell and a retired list, which are single-writer by design.

## 10. When to use it

In Java, do not recycle nodes; let the garbage collector do it. When you must pool (off-heap memory, native interop, buffers) and every thread leaves its critical section quickly, epochs do the least work per operation: one volatile write per operation, no re-read, and a batch scan. Use hazard pointers (example 21) when a thread can stall while holding a node and the memory a stall can pin must be bounded. The trade-off is robustness against per-operation work: epochs do less work and lose when one reader stalls (speed was not measured here). Real systems mix the two or add a way to eject a stalled thread. The JDK has no epoch class; Linux RCU and Rust's `crossbeam-epoch` use the same idea.

## 11. Try it yourself

1. Make `tryAdvance` run on every `retire` (`batch` 1). What does a retire cost now, and what does the longest retired list become without a stalled reader?
2. Recycle at tag plus one instead of plus two. Which test fails? The scripted schedule fails it too (demo scenario 2 reports the wrong result), so ask why: what does the frozen reader's pinned epoch have to do with the tag? Then write a smaller schedule that fails it.
3. Add an `unpinIfSlow` that unpins a thread that has stayed pinned for too long and makes its next read restart. What must the reader check before it uses a node?
