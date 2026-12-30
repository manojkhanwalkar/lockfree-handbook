# Example 22: Epoch-based reclamation

> **Before you start.** Level: advanced. Read first: [example 21](ex21_hazard.md), which solves the same problem in another way. Terms used: [node pool](glossary.md#node-pool), [retire](glossary.md#retire), [reclamation](glossary.md#reclamation), [use after free](glossary.md#use-after-free), [wait-free](glossary.md#wait-free).

## 1. What you will learn

When may a pooled node be reused? In example 21 every thread publishes each node it uses. Here a thread announces only *when* it started reading. Time is counted in **epochs**, numbers that go up one by one. A retired node is recycled once every announced reader has moved on by two epochs.

**Progress guarantee:**

- `pin`, `unpin`, `retire`, `tryAdvance`, `collect` and `peek` are wait-free.
- `push` and `pop` are lock-free.
- Reclamation is **not robust**: one thread that stays pinned stops all recycling.

**AMP chapter:** 19.

Java's garbage collector makes this unnecessary for ordinary heap nodes. Examples 21 and 22 pool nodes on purpose, so you can see what C++ and off-heap Java code must handle.

## 2. The problem

The problem is the one from example 21: a thread may still be using a node when another thread recycles it.

| Step | Reader: `peek()` | Rival |
|---|---|---|
| 1 | reads `top`: node N | |
| 2 | *stalls* | pops N, recycles it |
| 3 | reads N's value: garbage | |

Here too, recycling overwrites the value with a poison marker (`Long.MIN_VALUE`), so the bug becomes visible.

Hazard pointers pay on every access: publish, then re-read, for every node. In return they bound the garbage. Epochs need only one volatile write per *operation*, and give up the bound. This guide counts such steps; it did not measure speed.

## 3. The idea

Think of a museum that counts its days. A visitor who enters writes the current day number on a card and hands the card back on leaving. The museum may start the next day only when every card in use shows the *current* day.

An exhibit that is taken off display is labelled with the day it was removed. Visitors who were already inside may still be looking at it. Two days later, all of them must have left. So the exhibit can be destroyed.

In code:

| Step | What it does |
|---|---|
| **pin** | copies the global epoch into your own cell |
| **unpin** | clears your cell |
| **retire** | puts an unlinked node on your private list, tagged with a *fresh read* of the global epoch |
| **tryAdvance** | raises the global epoch by one, if every pinned thread's cell equals it |
| **collect** | recycles the nodes whose tag is at least two behind the global epoch |

**The catch** is in "every pinned thread". One thread that never unpins keeps the epoch from moving. From then on nothing that is retired is ever recycled.

## 4. Code structure

| Class | What it does |
|---|---|
| `EpochDomain<N>` | `pin`, `unpin`, `retire`, `tryAdvance`, `collect`; the epoch cells, the retired lists, the counters. Takes a `Recycler` that receives each node that is safe to reuse. |
| `EpochStack` | A Treiber stack of `long` values (`push`, `pop`, `peek`) whose nodes come from per-thread free lists and are poisoned when recycled. |
| `BrokenEpochDomain<N>` | Tags a retired node with the retiring thread's *pinned* epoch instead of a fresh read. Package-private, broken on purpose. |
| `Schedule` | The scripted early-recycle schedule (package-private), used by `Demo` and the tests. |
| `Demo` | The schedule on the broken and the correct domain, a frozen reader, and a random load. |

From `handbook.common` it uses `Hook`, `StallTest.Gate`, `Workers`, `Conservation` and `Config`; the tests add `LinChecker`. Nothing is shared with example 21, but `EpochStack` has the same methods as `HazardStack`, so you can compare the two demos.

Each thread's cells in the arrays are 16 `long`s apart, with padding at both ends. So one thread's hot cell never shares a [cache line](glossary.md#cache-line-and-false-sharing) with another's or with the array header.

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

**The recycler** works as in example 21. It poisons the node (`node.value = POISON; node.next = null`) and puts it on the free list of the thread whose `collect` found it. A free list holds at most `4 * batch` nodes; extra nodes go to the garbage collector. A thread that only pushes never gets a node back and allocates every time.

**The list cap.** A thread's retired list holds at most `limit` nodes (default 65,536). A node retired past the cap is dropped for the garbage collector and counted by `dropped()`. In Java that is safe; in C++ it would be a leak. The cap is a safety net, not a bound that the algorithm gives.

**The pitfall.** `retire` must tag the node with a *fresh read* of the global epoch, taken after the unlink (`tagFor`). `BrokenEpochDomain` uses the retiring thread's own pinned epoch instead. That one may be one behind the global epoch.

**The schedule of the demo** shows what this off-by-one does. There are three threads: a reader, a rival, and a helper that only advances the epoch.

| Step | What happens | Global epoch |
|---|---|---|
| 1 | The rival pushes 7 and starts `pop`. It pins at epoch 0 and reads the top node | 0 |
| 2 | The epoch advances. The rival is pinned at 0, the current epoch, so nothing stops it | 1 |
| 3 | The reader starts `peek`. It pins at epoch 1, reads the same node and freezes | 1 |
| 4 | The rival pops the node and retires it. The correct tag is 1; the broken one is 0, the rival's pinned epoch | 1 |
| 5 | The epoch advances again. The reader, the only pinned thread, is at 1 | 2 |
| 6 | The rival collects. Tag 1 needs epoch 3, so the correct domain keeps the node. Tag 0 needs only 2, so the broken domain recycles it | 2 |
| 7 | The reader resumes and reads the node: 7, or the poison marker | 2 |

The demo uses `peek` because it has no CAS. This guide makes no claim about what the same bug does to `pop`, because no test here shows it.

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

**Why two epochs are enough.** Take a node that a pinned reader can still reach. It was unlinked after the reader's pin became visible. Say the global epoch was `g` at that moment.

1. The retiring thread read its tag after the unlink. So the tag is at least `g`, and the node may be recycled only at epoch `g + 2` or later.
2. While the reader stays pinned, the epoch can reach `g + 1`. Either the reader's cell equals `g`, or another thread had read the cell before the pin, in an advance that was still to finish.
3. It cannot reach `g + 2`. That advance must read the cell after the pin. It finds a value of at most `g`, not `g + 1`, and stops.

The cell can even be older than `g`, if the epoch moved between the reader's read and its write. That only makes the check stricter.

This is why the tag must come from a fresh read after the unlink. A tag from the retiring thread's own pinned epoch can be too small, as the schedule shows.

**Why `pin` must be a volatile write.** The reads of shared pointers that follow must not move before the write of the cell. Otherwise a thread could read a node before it announces itself. A release store would permit that on hardware that lets a later load pass a store. No test here can show the difference, because x86 does not reorder that pair the way a weaker store would allow.

**Where each call takes effect (linearization points).**

| Call | Linearization point |
|---|---|
| `push`, `pop` | the successful CAS on `top`; for an empty pop the read of null |
| `peek` | the read of `top` |
| `tryAdvance` | the successful CAS on the epoch |
| `pin`, `unpin`, `retire`, `collect` | none: they touch only thread-private data and the thread's own cell |

**Progress.**

- `pin` is one read and one volatile write; `unpin` is one release store. Both are wait-free.
- `tryAdvance` reads one cell per thread and does at most one CAS. If that CAS fails, another thread advanced the epoch, which is what this one wanted.
- `collect` and `retire` take a bounded number of steps (at most `limit` nodes) if the `Recycler` is wait-free.
- `peek` is wait-free. `push` and `pop` are lock-free, because a CAS can lose to another thread forever.

**Reclamation is not robust.** While a thread is frozen and pinned, the epoch can advance at most once more. So no node retired afterwards is recycled. The retired lists grow until the thread unpins or the cap is reached. Example 21 keeps at most `2H` nodes waiting per thread, however long a reader is frozen. Here the only bound is the cap.

**What the tests show, and what they cannot.**

- The use after free is shown under a scripted schedule: poison on the broken domain, 7 on the correct one. A second test replays the same epochs on the domain alone, without threads.
- The stall is shown with exact counts. While the reader is frozen, `recycledTotal()` stays 0 and the retired count equals the number of pops. After the unpin, recycling resumes.
- In that test the others pop, retire and scan the frozen reader's cell, so they really use its path. As a check, a mutant that puts the pause point under a lock makes the test time out.
- Random runs check conservation, no poison and linearizability. They cannot prove the absence of a race.
- Stall tests can refute a progress claim, never prove one, and cannot tell lock-free from wait-free.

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

What to notice:

- **Scenario 1.** The reader's `peek` returns `-9223372036854775808`, the poison marker: the node was recycled while the reader was pinned.
- **Scenario 2.** The same schedule returns 7. The node is recycled only after the reader unpins.
- **Scenario 3.** While the reader is frozen, 21,000 pops recycle nothing: 21,000 nodes wait. The epoch is stuck at 1, one past the reader's 0. After the reader resumes, all 21,000 are recycled. Compare example 21: with its reader frozen, only 49 nodes were waiting (bound 128), and 112 were allocated in all.
- **Scenario 4.** Without a stall, most nodes are recycled and the longest list stays far below the cap. Nothing in the algorithm bounds it, though.

The demo runs in about one second, also pinned to one CPU with `taskset -c 0`.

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

In Java, do not recycle nodes; let the garbage collector do it. When you must pool (off-heap memory, native interop, buffers):

- **Use epochs** when every thread leaves its pinned section quickly. They do the least work per operation: one volatile write, no re-read, and a batch scan.
- **Use hazard pointers** (example 21) when a thread can stall while it holds a node, and the memory that a stall can hold back must be bounded.

Speed was not measured here. Real systems mix the two, or add a way to eject a stalled thread. The JDK has no epoch class; Linux RCU and Rust's `crossbeam-epoch` use the same idea.

## 11. Try it yourself

1. Make `tryAdvance` run on every `retire` (`batch` 1). What does a retire cost now, and what does the longest retired list become without a stalled reader?
2. Recycle at tag plus one instead of plus two. Which test fails? The scripted schedule fails too (demo scenario 2 reports the wrong result). Why: what does the frozen reader's pinned epoch have to do with the tag? Then write a smaller schedule that fails.
3. Add an `unpinIfSlow` that unpins a thread that has stayed pinned for too long and makes its next read restart. What must the reader check before it uses a node?
