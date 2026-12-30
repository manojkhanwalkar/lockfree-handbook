# Example 21: Hazard pointers

> **Before you start.** Level: advanced. Read first: [example 9](ex09_aba.md) and [example 11](ex11_treiber.md). Terms used: [node pool](glossary.md#node-pool), [retire](glossary.md#retire), [reclamation](glossary.md#reclamation), [use after free](glossary.md#use-after-free), [ABA](glossary.md#aba).

## 1. What you will learn

A structure that recycles its own nodes must know when a node is safe to reuse. You will build one answer, **hazard pointers**: each thread publishes the node it is using, and a node is recycled only when nobody has published it.

**Progress guarantee:** `protect`, `push`, `pop` and `peek` are lock-free. `retire` and the scan are wait-free. **AMP chapter:** 19.

Java's garbage collector makes this unnecessary for ordinary heap nodes. Examples 21 and 22 pool nodes on purpose, so you can see what C++ and off-heap Java code must handle.

## 2. The problem

Example 9 showed that recycling nodes breaks a plain CAS. There is a second problem, simpler and worse. A thread may still be *using* a node when another thread recycles it:

| Step | Reader: `peek()` | Rival |
|---|---|---|
| 1 | reads `top`: node N | |
| 2 | *stalls* | pops N |
| 3 | | recycles N and overwrites its value |
| 4 | reads N's value: garbage | |

In C++ this is a **use after free**. In this example recycling overwrites the value with a poison marker, so the bug becomes visible: the reader sees `Long.MIN_VALUE` where a real value should be.

A lock would fix it, but then one frozen thread could stop everyone. We want a way to recycle that keeps the stack lock-free.

## 3. The idea

Think of a library with a notice board. Before you read a book, you pin up a slip with its title. Before the librarian destroys a withdrawn book, they check the board.

There is one trap. You take note of a book on the shelf, *then* you pin up the slip. The book may have been withdrawn and destroyed in between, and then your slip protects nothing. So after pinning up the slip, you **look at the shelf once more**:

- The book is still there: your slip was up before any withdrawal, so the librarian will see it. You are safe.
- The book is gone: start again.

In code:

1. **Publish** the node in your *hazard slot*.
2. **Re-read** the pointer. If it changed, start again.
3. A thread that unlinks a node **retires** it: it puts the node on its own private list.
4. When that list reaches `2H` nodes (`H` is the total number of hazard slots), the thread **scans** all slots. It recycles every node on the list that no slot holds.

## 4. Code structure

| Class | What it does |
|---|---|
| `HazardDomain<N>` | `protect`, `clear`, `retire`; the hazard slots, the retired lists, the scan. Takes a `Recycler` that receives each node that is safe to reuse. |
| `HazardStack` | A Treiber stack of `long` values (`push`, `pop`, `peek`) whose nodes come from per-thread free lists and are poisoned when recycled. |
| `BrokenHazardDomain<N>` | Publishes without re-reading. Package-private, broken on purpose. |
| `Schedule` | The scripted use-after-free schedule (package-private), used by `Demo` and the tests. |
| `Demo` | The schedule on the broken and the correct domain, a frozen reader, and a random load. |

From `handbook.common` it uses `Hook`, `StallTest.Gate`, `Workers`, `Conservation` and `Config`; the tests add `LinChecker`. Nothing is shared with example 22: that example has its own `EpochStack` with the same `push(me, value)`, `pop(me)`, `peek(me)`, `POISON` and `nodesAllocated()`, so the two demos can be compared without importing each other.

Each thread's cells in these arrays are 16 elements apart, with padding at both ends. So one thread's hot cell never shares a [cache line](glossary.md#cache-line-and-false-sharing) with another's or with the array header.

## 5. Code walkthrough

**protect** (`HazardDomain.protect`, verbatim):

```java
  public N protect(int me, int slot, AtomicReference<N> source) {
    while (true) {
      // Step 1: read the pointer. The node may be retired and recycled at any moment from now on.
      N seen = source.get();
      if (seen == null) {
        clear(me, slot); // nothing to protect, and do not keep an old node alive
        return null;
      }
      hook.at("hazard.beforePublish");
      // Step 2: publish. Volatile store, so it is visible before the re-read below.
      publish(me, slot, seen);
      // Step 3: re-read. LINEARIZATION POINT when it returns the same node.
      if (source.get() == seen) {
        hook.at("hazard.afterProtect");
        return seen;
      }
      // The pointer moved on, so someone else's operation succeeded. Our node may be retired and
      // already recycled; the published slot does not help. Start again with a fresh read.
    }
  }
```

**The scan** (`HazardDomain.scan`, comments trimmed):

```java
    for (int t = 0; t < threads; t++) {
      for (int s = 0; s < slotsPerThread; s++) {
        N held = hazards.get(hazardIndex(t, s));
        if (held != null) {
          published.add(held);
        }
      }
    }
    ...
    for (int i = 0; i < size; i++) {
      N node = (N) lists[base + i];
      if (published.contains(node)) {
        lists[base + kept++] = node;
      } else {
        recycler.recycle(me, node);
        recycled++;
      }
    }
```

**pop** (`HazardStack.pop`, verbatim):

```java
  public Long pop(int me) {
    while (true) {
      // Protect the top node: while the slot holds it, no scan recycles it.
      Node node = domain.protect(me, 0, top);
      if (node == null) {
        return null;
      }
      hook.at("stack.beforeRead");
      // Safe to read: the node is protected, so nobody rewrites its fields.
      Node below = node.next;
      long value = node.value;
      hook.at("stack.beforePopCas");
      // LINEARIZATION POINT when it succeeds: the node is unlinked.
      if (top.compareAndSet(node, below)) {
        domain.clear(me, 0); // we are done with the node's fields
        domain.retire(me, node); // recycled once no one holds it
        return value;
      }
      // Lost the race: another thread changed the top. protect overwrites the slot on retry.
    }
  }
```

**The recycler** poisons the node (`node.value = POISON; node.next = null`) and puts it on the free list of the thread whose scan found it.

- Free lists are per thread, so taking a node from one needs no CAS and cannot suffer ABA.
- A free list holds at most `4H` nodes; extra nodes go to the garbage collector.
- The price: a recycled node belongs to the thread that popped it. A thread that only pushes never gets one back and allocates every time.

**Why the demo uses `peek`.** `pop` ends in a CAS, which fails if the top is no longer the node the victim read. So in many schedules even a broken `protect` does not let a wrong value escape from `pop`. That is luck, not a guarantee. If the recycled node is back on top, the CAS succeeds: this is ABA (example 9).

The tests show that case too. The rival pops four values and pushes four more, and the free list puts the same node back on top. On the broken domain the victim's `pop` then returns the poison marker, and the stack loses the nodes above the stale `next`. The correct domain returns 13 and loses nothing.

`peek` reads through the node and has no CAS. So only the hazard slot stands between it and a recycled node, in every schedule.

**The schedule of the demo.**

1. Thread 1 (the rival) pushes 1 to 6.
2. Thread 0 (the victim) calls `peek` and reads the top node, value 6. It is frozen at `hazard.beforePublish`, before it publishes.
3. The rival pops 6, 5, 4 and 3. Its fourth retire fills its list: the threshold is 4 for 2 threads with 1 slot each. The scan sees no hazard, so all four nodes are recycled and poisoned.
4. The victim resumes. Without the re-read it publishes a node that no longer holds 6 and returns the poison marker. With the re-read it sees that the top moved, retries and returns 2.

## 6. Picture it

```
 hazard slots            thread 1 retired list                  top
 [0] victim: -           (empty)                                6 -> 5 -> 4 -> 3 -> 2 -> 1
 [1] rival:  -

 rival pops 6,5,4,3:     6, 5, 4, 3  (size 4 = 2H: scan)        2 -> 1
 scan reads [0] and [1]: both empty, so recycle 6, 5, 4, 3 (values overwritten with POISON)
```

```
 victim (peek)                      rival (pop x4)
 read top = node(6)
   ... frozen ...                   pop 6, 5, 4, 3; scan; recycle all four
 publish node(6)                    
 broken: return node(6).value = POISON
 correct: re-read top = node(2) != node(6): retry, return 2
```

**The memory bound.** With `H` slots in all, a thread's list never holds more than `2H` nodes. After a scan at most `H` stay, one per published slot. So all threads together hold at most `threads * 2H` retired nodes, however long any thread is frozen.

## 7. Why it is correct

**Why the re-read makes it safe.** `protect` returns node `n` only if the pointer still named `n` *after* the slot held `n`. Follow the order of events:

1. We publish `n` in our slot.
2. We re-read the pointer, and it still names `n`. So `n` has not been unlinked yet.
3. Whoever unlinks `n` does that later, retires it after that, and scans after that.

So every scan that could recycle `n` comes after our publish and sees our slot. If the pointer changed, we retry and claim nothing.

**The publish must be a volatile store.** It must become visible before the re-read. With a weaker store (release only), hardware that lets a later load pass a store could swap the two. No test here can show that, because x86 does not reorder that pair the way a weaker store would.

**Where each call takes effect (linearization points).**

| Call | Linearization point |
|---|---|
| `protect` | the re-read that returns the node, or the single read of null |
| `push`, `pop` | the successful CAS on `top`; for an empty pop the read of null |
| `peek` | the re-read that validates |
| `clear`, `retire` | none: they touch only thread-private data and the thread's own slot |

**Progress.**

- `protect` is lock-free, not wait-free. It retries only when the pointer changed, which means that another operation succeeded. But one thread can lose that race forever.
- A scan is wait-free if the `Recycler` is: `H` slot reads, then one membership test per listed node. No step waits for another thread. `retire` is wait-free under the same condition, because the recycler runs inside the scan.
- A stalled thread does little harm. A frozen reader holds back at most the nodes in its own slots (here one), and the others keep recycling everything else.

**What the tests cannot show.**

- The use after free is shown under a scripted schedule. The broken domain's `peek` returns the poison marker every time, and the correct domain returns 2.
- Random runs on the correct stack check conservation, no poison, linearizability and the memory bound. They cannot prove the absence of a race.
- The stall tests can refute a progress claim, never prove one, and cannot tell lock-free from wait-free.
- The memory bound is checked through the longest list each retire records, so it holds at every instant of a run. That is evidence about this implementation, not a proof.

## 8. Run it

```
java -cp target/classes handbook.ex21_hazard.Demo
```

Sample output (seed and counts vary):

```
== Scenario 1: publish without re-reading (broken) ==
  stack, top first: 6 5 4 3 2 1
  victim read the top node (value 6) and is frozen before publishing it
  rival popped [6, 5, 4, 3]; its retired list hit 4, the scan saw no hazard and recycled 4 nodes
  victim resumed and its peek returned -9223372036854775808
  peek returned the poison marker: it read a recycled node
== Scenario 2: publish, then re-read (correct) ==
  stack, top first: 6 5 4 3 2 1
  victim read the top node (value 6) and is frozen before publishing it
  rival popped [6, 5, 4, 3]; its retired list hit 4, the scan saw no hazard and recycled 4 nodes
  victim resumed and its peek returned 2
  the re-read saw a new top, so peek retried and returned 2
== Scenario 3: a reader frozen while it holds a node, 8 threads ==
  while the reader was frozen, the others pushed and popped 140000 times in 158 ms
  nodes recycled meanwhile: 139952, nodes allocated in all: 112, waiting on retired lists: 49 (bound 128)
  the held node is untouched (value still 777): every other node cycled
  after the reader let go, a scan recycled the held node too
handbook.seed=12345 (replay with -Dhandbook.seed=12345)
== Scenario 4: mixed load, 8 threads, seed 12345
  160000 pushes used 80198 nodes; recycled 159931; longest retired list 16 (bound 16)
OK
```

What to notice:

- **Scenario 1.** The victim's `peek` returns `-9223372036854775808`, the poison marker.
- **Scenario 2.** The same schedule returns 2, after one extra publish.
- **Scenario 3.** The frozen reader holds one node. The others do 140,000 operations and still recycle almost every other node; only 112 were ever allocated. The held node keeps its value and is recycled only after the reader lets go.
- **Scenario 4.** No thread's list ever passes the bound of 16.

The demo runs in about one second.

## 9. Common mistakes

- **Publishing without re-reading:** the classic bug. The slot is set too late to protect a node a scan has already recycled. `BrokenHazardDomain` shows it; the same schedule on `HazardDomain` is safe.
- **Retiring before unlinking:** a node must be unreachable for new readers before `retire`. Otherwise a reader can still find it after the scan, publish it and use it.
- **Retiring a node twice:** the node would be recycled twice and handed to two pushes. The domain cannot detect this in general. The caller must unlink a node exactly once, which a successful CAS gives. If the duplicate is of a published node, the retired list can stay full after a scan. `retire` then throws `IllegalStateException` instead of writing into the next thread's part of the array.
- **Never clearing a slot:** a stale slot keeps one node (and any list that holds it) from ever being recycled. The memory bound still holds, but a node is lost to the pool.
- **Using a release-only store to publish:** it may be reordered after the re-read. This needs a volatile store (or a fence).
- **Releasing a slot early:** clearing before the last read of the node leaves it unprotected. `pop` clears only after its CAS and `peek` after reading the value; the pause point `stack.beforeRead` lets tests freeze a reader there and check that a scan keeps its node.
- **Sharing a thread id:** two threads on one id share a slot and a retired list, which are single-writer by design.

## 10. When to use it

In Java, do not recycle nodes; let the garbage collector do it. When you must pool (off-heap memory, native interop, buffers), you have two main choices:

| | Hazard pointers (this example) | Epochs ([example 22](ex22_epoch.md)) |
|---|---|---|
| Cost | a volatile store and a re-read on every protected access | one volatile write per operation |
| A stalled thread | holds back only the nodes in its slots | stops all recycling |

The JDK has no hazard-pointer class. `ThreadLocal` caches and `Cleaner` are the closest tools.

## 11. Try it yourself

1. Change the domain to scan at `H` instead of `2H` nodes. What does the bound become, and what does it cost per `retire`?
2. Give `peek` a second slot and write `peekTwo`, which returns the top two values. What must you protect, and in which order?
3. Run the demo with `-Dhandbook.threads=2` and `-Dhandbook.threads=16` and compare the longest retired list with the bound.
