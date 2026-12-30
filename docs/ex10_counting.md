# Example 10: Bitonic counting network

> **Before you start.** Level: core. Read first: [example 8](ex08_counters.md). Terms used: [fetch-and-add](glossary.md#fetch-and-add), [contention](glossary.md#contention), [quiescently consistent](glossary.md#quiescently-consistent), [linearizable](glossary.md#linearizable), [wait-free](glossary.md#wait-free).

## 1. What you will learn

You will build a shared counter that has no single hot memory location. Threads pass through a fixed grid of tiny switches called **balancers**, and each exit hands out its own share of the numbers.

**Progress guarantee:** wait-free where the hardware provides fetch-and-add: a fixed number of steps, no loop. The counter is quiescently consistent, not linearizable. **AMP chapter:** 12.

## 2. The problem

Many threads each need a unique number: 0, 1, 2 and so on.

- **A lock** around a counter makes everyone wait for its holder.
- **One fetch-and-add** (`getAndIncrement`) is wait-free. But every core still updates the same cache line, so all the traffic goes through one place.
- **A striped counter** (example 8) spreads the traffic, but it can only add up a total. It cannot hand out unique numbers.

We want the traffic spread over many cells while every number is still handed out exactly once and none is skipped.

## 3. The idea

Picture a railway junction. Trains arrive on one track, and a switch sends them alternately left and right. After the switch, each side carries half of the traffic. Chain such switches in the right pattern, and the trains leave evenly spread over the exit tracks, however they arrived.

At each exit stands a small ticket machine. With `w` exits, the machine at exit `i` hands out `i, i + w, i + 2w, ...`. With 4 exits:

| Exit | Tickets |
|---|---|
| 0 | 0, 4, 8, ... |
| 1 | 1, 5, 9, ... |
| 2 | 2, 6, 10, ... |
| 3 | 3, 7, 11, ... |

If the exits are used evenly, starting at exit 0, the tickets are exactly 0, 1, 2, ... with no gaps.

Three terms:

- A **balancer** is one switch.
- The **step property** says what "evenly" means when nothing is travelling. Exit 0 has the highest count, counts never rise as the exit number grows, and the first and the last differ by at most one.
- A **bitonic network** of width `w` (a power of two) has the step property. It consists of two networks of half the width, whose outputs go through a **merger** that evens them out.

**The price.** The counter is only quiescently consistent. If thread A is slow inside the network, a thread that starts later can get a smaller number than a thread that has already finished. The demo shows it.

## 4. Code structure

| Class | What it does |
|---|---|
| `Balancer` | One toggle: `getAndIncrement() & 1` picks the top (0) or bottom (1) output. The toggle has 16 ints of padding on each side. |
| `Merger` | Width `w`: a layer of `w/2` balancers fed by two mergers of width `w/2`. |
| `Bitonic` | Width `w`: two bitonic networks of width `w/2` feeding one merger. |
| `NetworkCounter` | Crosses the network, then takes `wire + w * k` from that wire's counter. Counters are 16 longs apart, with a stride of padding at both ends. Hook point `network.beforeOutputCounter`. |
| `Demo` | The output distribution, then the non-linearizable run at width 2. |

From `handbook.common` it uses `Hook`; the tests and Demo also use `StallTest`, `Workers` and `Config`.

## 5. Code walkthrough

**Balancer.traverse** (verbatim):

```java
  public int traverse() {
    // LINEARIZATION POINT: the fetch-and-add orders this arrival among all others. Even previous
    // values go to the top, odd ones to the bottom, so the outputs alternate exactly.
    return toggle.getAndIncrement(PAD) & 1;
  }
```

The first arrival gets an even previous value and goes to the top, the second goes to the bottom, and so on. If the int overflows it wraps through a multiple of two, so the alternation goes on.

**Merger.traverse** (verbatim):

```java
  public int traverse(int in) {
    if (in < 0 || in >= width) {
      throw new IndexOutOfBoundsException("input wire " + in + " not in [0, " + width + ")");
    }
    if (width == 2) {
      // One balancer: both inputs share it, so the input wire does not matter.
      return layer[0].traverse();
    }
    // The top half of the inputs (x) sends its even wires to half[0] and odd wires to half[1]; the
    // bottom half (y) does the opposite. Both land on wire in / 2 of the half-size merger.
    int out = in < width / 2 ? half[in % 2].traverse(in / 2) : half[1 - in % 2].traverse(in / 2);
    // Output k of both halves meets in layer[k], which splits it into wires 2k and 2k + 1.
    return 2 * out + layer[out].traverse();
  }
```

Follow the comments in the code: the two halves of the inputs send their even and odd wires in opposite ways. That is what evens out the counts.

**Bitonic.traverse** (verbatim):

```java
  public int traverse(int in) {
    if (in < 0 || in >= width) {
      throw new IndexOutOfBoundsException("input wire " + in + " not in [0, " + width + ")");
    }
    if (width == 2) {
      return merger.traverse(in);
    }
    // Pick the half that owns this input wire and cross it, then enter the merger on the matching
    // wire: the top half's outputs are merger inputs 0..w/2-1, the bottom half's the rest.
    int side = in / (width / 2);
    return merger.traverse(side * (width / 2) + half[side].traverse(in % (width / 2)));
  }
```

**NetworkCounter.next** (verbatim):

```java
  public long next(int input) {
    // Cross the network: a fixed number of balancer steps, none waits for another thread.
    int wire = network.traverse(input);
    // Test hook: a stall test may freeze us here. We hold no lock and no turn, so nobody waits.
    hook.at("network.beforeOutputCounter");
    // The ticket is the wire number plus width times the number of earlier tokens on this wire.
    // LINEARIZATION POINT (of the ticket, not of a linearizable counter): the fetch-and-add below.
    return wire + (long) width * wires.getAndIncrement((wire + 1) * STRIDE);
  }
```

The hook sits after the whole network and before the ticket, the point where a thread can be slow without anyone waiting for it.

## 6. Picture it

Width 4 has six balancers in three layers (two in the first layer, then the merger's two half-size mergers, then its output layer of two):

```
 B1 out0 -> merger input 0 -> M0 \
 B1 out1 -> merger input 1 -> M1  >-- M0 top, M1 top --> L0 --> wires 0 and 1
 B2 out0 -> merger input 2 -> M1  >-- M0 bottom, M1 bottom --> L1 --> wires 2 and 3
 B2 out1 -> merger input 3 -> M0 /
```

B1 and B2 are the first-layer balancers (the two width-2 networks). Each feeds both M0 and M1
(inputs 0 and 3 go to M0, inputs 1 and 2 go to M1), and both M0 and M1 feed both L0 and L1: the top
output of each goes to L0 and the bottom output of each goes to L1.

Two threads at width 2 (the single balancer, then two wire counters):

```
 A: toggle -> 0 ........ (frozen before counter 0)
 B: toggle -> 1 -> counter 1 -> returns 1
 C: toggle -> 0 -> counter 0 -> returns 0     (B had already returned)
 A resumes -> counter 0 -> returns 2
```

## 7. Why it is correct

**Balancers.** Each balancer step takes effect at its fetch-and-add. Arrivals alternate between the two outputs exactly.

**No number is lost or doubled.** The step property follows by induction: if both inputs of a merger have it, its output has it too. At rest, exit `i` has handed out `i, i + w, ...` as many times as its count says. With the step property, the tickets of all exits together are exactly the numbers `0..n-1`, each once.

**Progress.** The depth of the network is fixed, and every step is one fetch-and-add. So a call takes the same number of steps whatever other threads do. A thread frozen after the network holds nothing, and the stall test shows that the others finish.

**Not linearizable.** No single instant can be named at which each call takes effect in ticket order. Section 6 shows a run in which B returns 1 before C starts, and C still returns 0.

## 8. Run it

```
java -cp target/classes handbook.ex10_counting.Demo
```

Sample output (real run):

```
handbook.seed=3560216147727341055 (replay with -Dhandbook.seed=3560216147727341055)
handbook.threads=4, seed 3560216147727341055
== Output distribution, width 8 ==
40007 tokens, tokens per wire: 0:5001 1:5001 2:5001 3:5001 4:5001 5:5001 6:5001 7:5000
== Not linearizable, width 2 ==
A is frozen on wire 0; B finishes on wire 1 and returns 1
C starts after B returned, uses wire 0 and returns 0
A is released and returns 2: tickets are still unique
OK
```

What to notice:

- **The step property.** There were 40007 tokens, so wires 0 to 6 have one more than wire 7.
- **Not linearizable.** B returned 1 before C started, yet C returned 0.

## 9. Common mistakes

- **A width that is not a power of two.** The wiring only works for powers of two; the constructors throw.
- **Calling it linearizable.** It is not: see the run above. Do not use it where a later call must see a larger value than an earlier finished call.
- **Reading the exit counts while threads run.** `exitCount` is exact only at rest; mid-run the step property can be briefly violated.
- **No padding.** Balancers and wire counters adjacent in memory share cache lines, which brings back the contention the network removes.

## 10. When to use it

In nearly all programs one `AtomicLong.getAndIncrement` is enough: it is simpler, and it is linearizable. Use a counting network to study the idea, or when you need unique tickets with no hot spot at very high contention. The closest JDK class is `LongAdder`, which stripes a sum but cannot hand out unique tickets.

## 11. Try it yourself

1. Change the width in `Demo` from 8 to 2 and 32 and look at how the exit counts change.
2. Remove the `STRIDE` padding in `NetworkCounter` (set it to 1) and time 8 threads doing a fixed number of calls yourself (the Demo prints no timing); expect noisy numbers that depend on your machine.
3. In a scratch copy, swap `half[1 - in % 2]` for `half[in % 2]` in `Merger` and see which test fails first.
