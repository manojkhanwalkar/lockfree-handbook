# Example 21: Hazard pointers

## 1. What you will learn

You will see why a structure that recycles its own nodes needs a safe-reclamation scheme, and build one: each thread publishes the node it is using, and a node is recycled only when nobody has published it. **Progress guarantee:** lock-free (`protect`, `push`, `pop`, `peek`); `retire` and the scan are wait-free. **AMP chapter:** 19.

Java's garbage collector makes this unnecessary for ordinary heap nodes. Examples 21 and 22 pool nodes on purpose, so you can see what C++ and off-heap Java code must handle.

## 2. The problem

Example 9 showed that recycling nodes breaks a plain CAS. There is a second problem, simpler and worse: a thread that has read a pointer to a node may still be *using* the node when another thread unlinks and recycles it. In C++ that is a use after free. In this example recycling overwrites the node's value with a poison marker, so the bug is visible: the reader sees `Long.MIN_VALUE` where a real value should be.

A lock would fix it, but it would also let one frozen thread stop everyone. We want reclamation that keeps the stack lock-free.

## 3. The idea

Think of a library with a "reserved" shelf. Before you read a book you put a slip with its title on the shelf. Before the librarian throws a withdrawn book away, she checks the shelf. There is one trap: you picked the book off the main shelf, *then* wrote the slip. If the book was withdrawn and shredded in between, your slip protects nothing. So after writing the slip you look at the main shelf once more. If the book is still there, it was there after your slip was visible, and the librarian will see the slip. If it is gone, you start again.

In code: **publish** the node in your hazard slot, then **re-read** the pointer. A thread that unlinks a node **retires** it onto its own private list. When the list reaches `2H` nodes (`H` is the total number of hazard slots), the thread **scans** all slots and recycles every listed node that no slot holds.

## 4. Code structure

| Class | What it does |
|---|---|
| `HazardDomain<N>` | `protect`, `clear`, `retire`; the hazard slots, the retired lists, the scan. Takes a `Recycler` that receives each node that is safe to reuse. |
| `HazardStack` | A Treiber stack of `long` values (`push`, `pop`, `peek`) whose nodes come from per-thread free lists and are poisoned when recycled. |
| `BrokenHazardDomain<N>` | Publishes without re-reading. Package-private, broken on purpose. |
| `Schedule` | The scripted use-after-free schedule (package-private), used by `Demo` and the tests. |
| `Demo` | The schedule on the broken and the correct domain, a frozen reader, and a random load. |

From `handbook.common` it uses `Hook`, `StallTest.Gate`, `Workers`, `Conservation` and `Config`; the tests add `LinChecker`. Nothing is shared with example 22: that example has its own `EpochStack` with the same `push(me, value)`, `pop(me)`, `peek(me)`, `POISON` and `nodesAllocated()`, so the two demos can be compared without importing each other.

The retired lists, hazard slots and free lists are arrays with a stride of 16 cells and a stride of padding at both ends, so one thread's hot cell never shares a cache line with another's or with the array header.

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

**The recycler** poisons the node (`node.value = POISON; node.next = null`) and puts it on the free list of the thread whose scan found it. Free lists are per thread, so taking a node from one needs no CAS and cannot suffer ABA. A free list holds at most `4H` nodes; extra nodes go to the garbage collector. The price: a recycled node belongs to the thread that popped it, so a thread that only pushes never gets one back and allocates every time.

**Why `peek` exists.** `pop` ends in a CAS, and the CAS fails if the top is no longer the node the victim read, so in many schedules even a broken `protect` does not let a wrong value escape from `pop`. That protection is accidental, not a guarantee: if the recycled node is back on top, the CAS succeeds (this is ABA, see example 9). The tests show both: after the rival pops four values and pushes four more, the per-thread free list puts the same node back on top, and on the broken domain the victim's `pop` returns the poison marker and the stack loses the nodes above the stale `next`; the correct domain returns 13 and loses nothing. `peek` reads through the node and has no CAS, so only the hazard slot stands between it and a recycled node in every schedule. That is why the main scripted schedule uses `peek`.

**The schedule.** Thread 1 pushes 1 to 6. A victim (thread 0) calls `peek`, reads the top node (value 6) and is frozen at `hazard.beforePublish`, before it publishes. The rival (thread 1) pops 6, 5, 4 and 3. Its fourth retire fills its list (threshold 4 for 2 threads with 1 slot each), the scan sees no hazard, and all four nodes are recycled and poisoned. Then the victim resumes. Without the re-read it publishes a node that no longer holds 6 and returns the poison marker. With the re-read it sees the top moved, retries and returns 2.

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

The bound: with `H` slots in all, a thread's list never holds more than `2H` nodes, and after a scan at most `H` stay (one per published slot). All threads together hold at most `threads * 2H` retired nodes, however long any thread is frozen.

## 7. Why it is correct

**The re-read.** `protect` returns node `n` only if the pointer still named `n` *after* the slot held `n`. A thread unlinks `n` (the CAS on `top`) before it retires `n`, and scans after that. So if the pointer still named `n` after our publish, the unlink came later than our publish, and every scan of `n` comes later still, so it sees our slot. If the pointer changed, we retry and make no claim. The publish is a volatile store and the re-read a volatile read, so the store is ordered before the re-read; with a weaker store (release only) the order could break on hardware that reorders a store after a later load. No test here can show that, because x86 does not reorder that pair the way a weaker store would.

**Linearization points.** `protect`: the re-read that returns the node (or the single read of null). `push` and `pop`: the successful CAS on `top`, and for an empty pop the null read. `peek`: the validating re-read. `clear` and `retire` have none: they touch only thread-private data and the thread's own slot (so `clear`'s release store is not a linearization point either).

**Progress.** `protect` is lock-free, not wait-free: it retries only when the pointer changed, which means another operation succeeded, but one thread can lose that race forever. A scan is wait-free if the `Recycler` is: `H` slot reads, then one membership test per listed node, and no step waits for another thread. `retire` is therefore wait-free too, under the same condition (the recycler runs inside the scan). Hazard pointers are robust to a stalled thread: a frozen reader pins at most the nodes in its own slots (here one), and the others keep recycling everything else.

**What the tests cannot show.** The use-after-free is shown under a scripted schedule: on the broken domain `peek` returns the poison marker every time, and the same schedule on the correct domain returns 2; random runs on the correct stack check conservation, no poison, linearizability and the bound, and cannot prove the absence of a race. The stall tests refute a progress claim, never prove one, and cannot tell lock-free from wait-free. The memory bound is checked through the high-water mark each retire records, so it holds at every instant of a run; it is a bound on one implementation, not a proof for all.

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

What to notice: in scenario 1 the victim's `peek` returns `-9223372036854775808`, the poison marker; in scenario 2 the same schedule returns 2 after one extra publish. In scenario 3 the frozen reader holds one node and 140,000 operations still recycle almost every other node (112 allocated in all); the held node keeps its value and is recycled only after the reader lets go. In scenario 4 no thread's list ever passes the bound of 16. The demo runs in about one second.

## 9. Common mistakes

- **Publishing without re-reading:** the classic bug. The slot is set too late to protect a node a scan has already recycled. `BrokenHazardDomain` shows it; the same schedule on `HazardDomain` is safe.
- **Retiring before unlinking:** a node must be unreachable for new readers before `retire`. Otherwise a reader can still find it after the scan, publish it and use it.
- **Retiring a node twice:** the node would sit on a list twice and be recycled twice, handing it to two pushes. The domain cannot detect it in general; the caller must unlink exactly once (a successful CAS gives that). If the duplicate is of a published node, the retired list can stay full after a scan; `retire` then throws `IllegalStateException` instead of writing past its region into the next thread's list.
- **Never clearing a slot:** a stale slot keeps one node (and any list that holds it) from ever being recycled. The memory bound still holds, but a node is lost to the pool.
- **Using a release-only store to publish:** it may be reordered after the re-read. This needs a volatile store (or a fence).
- **Releasing a slot early:** clearing before the last read of the node leaves it unprotected. `pop` clears only after its CAS and `peek` after reading the value; the pause point `stack.beforeRead` lets tests freeze a reader there and check that a scan keeps its node.
- **Sharing a thread id:** two threads on one id share a slot and a retired list, which are single-writer by design.

## 10. When to use it

In Java, do not recycle nodes; let the garbage collector do it. When you must pool (off-heap memory, native interop, buffers), hazard pointers bound the memory a stalled thread can pin and keep every operation lock-free, at the cost of a volatile store and a re-read on every protected access. Example 22 (epoch-based reclamation) is cheaper per access but a stalled thread stops all recycling. In the JDK, `ThreadLocal` caches and `Cleaner` are the closest tools; there is no hazard-pointer class.

## 11. Try it yourself

1. Change the domain to scan at `H` instead of `2H` nodes. What does the bound become, and what does it cost per `retire`?
2. Give `peek` a second slot and write `peekTwo`, which returns the top two values. What must you protect, and in which order?
3. Run the demo with `-Dhandbook.threads=2` and `-Dhandbook.threads=16` and compare the longest retired list with the bound.
