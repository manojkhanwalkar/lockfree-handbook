# Example 12: The elimination backoff stack

## 1. What you will learn

You will build a stack whose threads, after losing a race for the top, try to hand their item straight to an opposite operation instead of retrying the top. A waiting pop and an arriving push swap the value and never touch the shared top. **Progress guarantee:** lock-free. **AMP chapter:** 11.

## 2. The problem

In the Treiber stack (example 11) every push and pop competes for one reference. Under heavy load most CASes fail, and the failed threads hammer the same cache line again. Yet a push followed by a pop leaves the stack as it was: if a pusher and a popper could find each other, neither would need the top at all.

## 3. The idea

Picture a busy till with a short queue and a small side table. If you lose your place at the till, you do not rejoin the queue at once: you put your item on the side table and wait a moment. If someone arrives who wants exactly what you are offering (you push, they pop), they take it from the table and you both leave. If someone arrives who wants the same thing as you (two pushes, or two pops), neither gains anything, so both return to the till. If nobody comes, you take your item back and rejoin the queue.

The side table is an array of one-slot meeting points (`Exchanger`). The hard part is the meeting itself: a pair swaps in one CAS, and a waiter who gives up must not lose a partner who arrives at that very instant.

## 4. Code structure

| Class | What it does |
|---|---|
| `Exchanger<V>` | One meeting point. Item and state (`EMPTY`, `WAITING`, `BUSY`) live in one `AtomicStampedReference`. Our own, not the JDK class. |
| `EliminationArray<V>` | A fixed number of `Exchanger`s; `visit` picks a random slot. |
| `EliminationStack<T>` | The stack: a Treiber-style top plus the array. Offers are `Offer(push, item)` records, never `null`. |
| `ForcedCollision<T>` | A `Hook` that makes one thread lose its CAS on purpose, so a meeting can be shown or tested deterministically. |
| `Demo` | Forces one push-pop elimination, then runs a mixed load and prints the counts. |

From `handbook.common` it uses `Hook`, `Config`, `Conservation` and `Workers`; the tests add `LinChecker` and `StallTest`. The central stack is this example's own copy of the Treiber design, because an example may import only its own package.

## 5. Code walkthrough

**The exchange** (`Exchanger.exchange`, comments trimmed):

```java
do {
  V theirs = slot.get(stamp);
  switch (stamp[0]) {
    case EMPTY -> {
      if (slot.compareAndSet(null, mine, EMPTY, WAITING)) {
        return awaitPartner(mine, deadline);
      }
    }
    case WAITING -> {
      // LINEARIZATION POINT when it succeeds: the pair has exchanged.
      if (slot.compareAndSet(theirs, mine, WAITING, BUSY)) {
        return theirs;
      }
    }
    default -> {
      return null; // BUSY: a pair is finishing here. Do not wait; go use another path.
    }
  }
} while (System.nanoTime() - deadline < 0);
return null;
```

**The first thread's wait and the timeout rule** (`Exchanger.awaitPartner`, comments trimmed):

```java
hook.at("exchange.waiting");
int[] stamp = new int[1];
while (System.nanoTime() - deadline < 0) {
  V theirs = slot.get(stamp);
  if (stamp[0] == BUSY) {
    slot.set(null, EMPTY); // only we may leave BUSY, so a plain write is safe
    return theirs;
  }
  Thread.onSpinWait();
}
hook.at("exchange.beforeTimeoutCas");
if (slot.compareAndSet(mine, null, WAITING, EMPTY)) {
  return null;
}
// ... a partner arrived just now: the slot is BUSY and stable. We must finish the exchange.
V theirs = slot.getReference();
slot.set(null, EMPTY);
return theirs;
```

**Push uses the array only after losing the top** (`EliminationStack.push`, comments trimmed):

```java
if (top.compareAndSet(seen, node)) {
  viaTop.increment();
  return;
}
Offer<T> theirs = array.visit(new Offer<>(true, value), waitNanos);
if (theirs != null && !theirs.push()) {
  eliminated.increment(); // met a pop: it took our value, so we are done
  return;
}
// No partner, or we met another push: nothing was exchanged, so retry the top.
```

Pop is the mirror: it offers `new Offer<>(false, null)` and returns `theirs.item()` only when it met a push.

## 6. Picture it

```mermaid
stateDiagram-v2
  [*] --> EMPTY
  EMPTY --> WAITING: first thread CASes its item in
  WAITING --> BUSY: second thread CASes its item in (LP)
  BUSY --> EMPTY: first thread takes the item and resets
  WAITING --> EMPTY: first thread's timeout CAS (nobody came)
```

The timeout race, the one case worth tracing by hand:

```
First thread                          Second thread               slot
CAS EMPTY -> WAITING(A)                                            WAITING(A)
spin ... deadline passes
                                      read WAITING(A)
hook: exchange.beforeTimeoutCas
                                      CAS WAITING(A) -> BUSY(B)    BUSY(B)   <-- LP
CAS WAITING(A) -> EMPTY fails
read BUSY(B), reset to EMPTY, return B                             EMPTY
```

## 7. Why it is correct

**Linearization points.** A pair that exchanged takes effect at the second thread's CAS to `BUSY`, with the push ordered immediately before the pop. Both calls are running at that instant (the first is waiting, the second is inside its call), so the point lies inside both intervals, and a push followed at once by a pop leaves the stack unchanged. Everything else linearizes as in example 11: the successful CAS on the top, or the read of `null` for an empty pop. The tests check this with `LinChecker` against a stack model, using a hook that delays each top CAS so that many operations really visit the array; the test asserts that some of them were eliminated, so the pair's linearization point is exercised and not just the Treiber path.

**Why a meeting is safe.** Only the first thread moves the slot out of `BUSY`. Two threads may try to move it out of `WAITING`: a partner (to `BUSY`) and the first thread when its time is up (to `EMPTY`). Both use a CAS on the same reference and stamp, so exactly one of them wins. At the timeout, the first thread's CAS from `WAITING` can fail only because a second thread got to `BUSY` first; it then completes the exchange. If it left instead, the second thread would have handed its item to nobody. A thread that finds `BUSY` leaves at once and uses the top.

**Why push-push and pop-pop are harmless.** The exchanger swaps any two offers; the stack decides. A push that receives a push offer, or a pop that receives a pop offer, did not hand its item to anyone, so it goes back to the top. Offers are records, so a pop's "no item" is never confused with an empty slot.

**Progress.** A failed CAS on the top means another operation succeeded. A visit to the array lasts at most the wait time plus a constant number of steps, whatever other threads do. A thread frozen inside a slot holds only that slot: the next visitor swaps with it (`WAITING` to `BUSY`), later visitors see `BUSY` and leave, and the frozen thread's own call resumes when it runs again. The stall test freezes a thread at `exchange.waiting` while three others run 300 push/pop pairs each, every one forced into the array. One thread can still lose every race in theory, so the guarantee is lock-free, not wait-free.

**Limits.** The array width and wait time are fixed; real implementations adapt them to the load. At the demo's load few operations are eliminated, and nothing here shows that elimination is faster. Padding around each slot is best effort, since the JVM chooses the object layout and no test can see it.

## 8. Run it

```
java -cp target/classes handbook.ex12_elimination.Demo
```

Sample output (counts vary from run to run):

```
handbook.seed=1194384753270148923 (replay with -Dhandbook.seed=1194384753270148923)
handbook.threads=8, seed 1194384753270148923
== Scenario 1: one push and one pop meet in the array ==
  pop lost the race for the top and waits in the array
  push(2) met the pop: pop returned 2, eliminated ops 2, top ops 3
== Scenario 2: mixed load, 8 threads ==
  eliminated operations: 58, operations through the top: 319942 (varies from run to run)
  popped during run: 79798, left on stack: 80202
OK
```

What to notice: in scenario 1 the value `2` is never on the stack; "top ops 3" counts the first push and the two rival pushes the hook used to move the top. In scenario 2 most operations still win the top, and the counts show how few reach the array at this load.

## 9. Common mistakes

- **Using `null` for "pop offers nothing":** an empty slot and a pop offer look alike, and a push-push or pop-pop meeting is mistaken for a swap. Wrap offers in a record.
- **Leaving after a failed timeout CAS:** a partner that arrived at that instant has handed its item to nobody. The first thread must complete the exchange.
- **Letting a third thread wait on a `BUSY` slot:** it would depend on the first thread being scheduled. Leave at once.
- **Waiting without a deadline:** an unmatched waiter would spin forever. Every wait here ends at its deadline.
- **Eliminating push-push:** two pushes both think they were taken. Only opposite operations eliminate.
- **Reusing one offer object:** the CASes compare by identity, so allocate a fresh offer per visit.

## 10. When to use it

For real code use `java.util.concurrent.ConcurrentLinkedDeque`, or a queue if order does not matter. Elimination pays off only when many threads push and pop at the same moment so that the top is a bottleneck; at low load it is extra work after every failed CAS. Measure before adopting it.

## 11. Try it yourself

1. Make the array width 1, then 8, and print the eliminated count in the demo under `-Dhandbook.threads=16` (indicative only).
2. Make the width adapt: shrink after a timeout, grow after a failed swap. What goes wrong if it only shrinks?
3. Replace `AtomicStampedReference` with a single `AtomicReference` holding an immutable `(state, item)` record. Does the timeout race change?
