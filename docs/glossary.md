# Glossary

The terms the guides use, in plain words. Each guide links here the first time it needs a term. Read the first two groups before example 1; look up the rest when you meet them.

## The basics

### Shared state

A field or array element that more than one thread can reach, where at least one of them writes.

### Interleaving

The order in which the steps of several threads happen to mix in one run. A **schedule** is the same thing, chosen on purpose, for example by a test. Lock-free code must be right for every interleaving, not only the likely ones.

### Race

A situation where the result depends on the interleaving. In `count++` two threads can both read 5 and both write 6, so one increment is lost.

### Stall

A thread stops running at an awkward moment: the operating system takes its CPU away, or it waits for a page of memory. The guides also say *frozen*, usually when a test stops the thread on purpose.

### Atomic step

A step that no other thread can see half done. One volatile read, one volatile write and one [CAS](#cas) are each atomic. Two of them in a row are not.

### CAS

*Compare-and-set*, in Java `compareAndSet(expected, updated)`. In one atomic step it checks that the variable still holds `expected` and, only then, stores `updated`. It returns `true` if it stored, `false` if not. For references it compares identity (`==`), not `equals`. In this handbook a failed CAS is information ("somebody else changed it first"), not an error.

### CAS loop

Read a value, work out a new one privately, try to publish it with a [CAS](#cas), and start again from a fresh read if the CAS fails. Also called a *retry loop*.

### Fetch-and-add

One atomic step that adds to a number and returns the old value; in Java `getAndAdd` and `getAndIncrement`. It cannot fail, so it needs no loop in your code. Some processors have it as one instruction. On others the JVM builds it from a retry loop, which is why the guides say "wait-free where the hardware provides fetch-and-add".

### Contention

Many threads trying to change the same variable at the same time. It makes CASes fail and moves the variable's [cache line](#cache-line-and-false-sharing) between cores.

### Backoff

Waiting a short, random, growing time after a failed attempt, so that the competing threads spread out.

## Progress: who is certain to finish?

### Progress guarantee

A promise about which calls finish when other threads stall at the worst moment. From weakest to strongest: blocking (no promise), obstruction-free, lock-free, wait-free. It says nothing about speed.

### Blocking

One stalled thread can stop the others. Every lock is blocking: if its holder stalls, everyone who needs the lock waits.

### Obstruction-free

A call finishes if it eventually runs alone for long enough. Two calls that keep disturbing each other may both run forever.

### Lock-free

Some call always finishes, whatever the schedule. One unlucky thread may still retry forever. Note that "uses no locks" is not enough: a loop that waits for another thread's flag has no lock and is still blocking.

### Wait-free

Every call finishes within a bounded number of its own steps, whatever the other threads do.

### Starvation

One thread keeps losing while others make progress. Lock-free code allows it; wait-free code rules it out.

### Livelock

Threads keep running and keep undoing or disturbing each other, so no call finishes. Obstruction-free code allows it; lock-free code rules it out.

## Correctness: is the answer right?

### History

The list of calls in one run: who called what, when each call started and returned, and what it returned.

### Linearizable

Each call appears to take effect at one instant between its start and its return. So the history can be explained by running the same calls one at a time, in an order that respects "this call returned before that one started".

### Linearization point

The instant at which a call takes effect. Often it is one line, such as the successful CAS, and the code marks it `// LINEARIZATION POINT`. The diagrams shorten it to **LP**. For some calls, it is an instant that depends on what other threads did.

### Quiescently consistent

A weaker promise than [linearizable](#linearizable). Order is only guaranteed across moments when no call is running. Calls that overlap a long-running call can look out of order (examples 10 and 18).

### Snapshot

The values of several variables as they all were at one instant.

### Torn read

Reading several variables one by one while they change, and so getting a combination that never existed at any instant.

### Weakly consistent

Said of an iterator or a walk: it is safe to use while others change the structure, but what it returns need not match the contents at any one instant.

## Memory: what does a thread see?

### Volatile

A volatile write is visible to every later volatile read of the same variable, together with everything the writer did before it. All volatile accesses also fit into one total order that every thread agrees on. The `Atomic...` classes behave this way by default.

### Happens-before

Java's rule for visibility. If action A happens-before action B, then B sees the effects of A. A volatile write happens-before every read that sees that write.

### Acquire and release

A weaker, cheaper pair than volatile. An *acquire* read that sees a *release* write also sees everything the writer did before it. There is no single total order over all such accesses (example 2 shows what that costs).

### Cache line and false sharing

Processors move memory between cores in blocks, usually 64 bytes: a cache line. If two threads write two different variables in the same line, the line still travels back and forth. That is *false sharing*.

### Padding and stride

Unused space between variables, so that each gets its own cache line. A *stride* of 16 means that only every 16th array element is used.

## Building blocks

### Node

One element of a linked structure: a value and one or more pointers to other nodes.

### Sentinel

A node that holds no user data and is always there, so that an empty structure needs no special case. In a queue it is called the *dummy*.

### Helping

A thread that finds another thread's half-finished operation completes it instead of waiting. The code marks it `// HELPING`.

### Announce

Write down in a shared place what you are about to do, so that others can [help](#helping).

### Descriptor

An object that describes a whole operation. Threads that find it have all they need to finish the operation.

### Logical deletion

Marking an element as deleted before unlinking it. From the mark on, it counts as gone, although its node may still be linked. The **mark** is a bit stored together with the pointer, so one CAS checks both.

### Stamp

A number stored with a value and increased at every change, so that "the same value again" can be told from "never changed". Also called a *version*.

### Slot and thread id

Some algorithms keep one array element, a *slot*, per thread. The caller passes its id, a number from 0 to n - 1. Two running threads must not use the same id.

### Register

A shared variable with only `read` and `write` (example 3).

### Consensus

All threads propose a value and all get back the same one of the proposals (example 5).

## Reusing memory

### ABA

A variable goes from A to B and back to A. A CAS that expects A succeeds, although things changed in between. In Java this needs reused objects or repeated values: the garbage collector never reuses an object that a thread still refers to.

### Node pool

Removed nodes kept for reuse instead of being left to the garbage collector. A *free list* is a simple pool.

### Retire

Hand over an unlinked node to be recycled later, when no thread can still be using it.

### Reclamation

Deciding when a retired node may be recycled. Java's garbage collector does this for ordinary objects. Examples 21 and 22 do it by hand.

### Use after free

Using a node after it was recycled. The examples overwrite recycled nodes with a **poison marker**, a special value, so that this bug becomes visible.

## Words used in the tests and demos

### Pause point

A named place in an algorithm, such as `enq.afterLink`, where a test can stop a thread or run other code. In the code it is a call to a `Hook`. Normal use passes `Hook.NONE`, which does nothing.

### Stall test

A test that freezes some threads at a pause point and requires the others to finish. It can refute a progress claim but never prove one.

### Linearizability check

`LinChecker` records many short [histories](#history) and searches each for a legal one-at-a-time order. A history without one is a bug.

### Conservation check

What went in equals what came out plus what is left, with nothing lost and nothing twice.

### Mutant

A copy of the code with one deliberate mistake, used to check that a test really fails when the code is wrong.

### Seed

The number that starts the random generator. Every demo and test prints it; `-Dhandbook.seed=N` uses it again.
