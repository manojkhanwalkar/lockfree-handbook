# Example 10: Bitonic counting network

## 1. What you will learn

You will build a shared counter that has no single hot memory location. Threads pass through a fixed grid of tiny switches called balancers, and each exit wire hands out its own share of the numbers. **Progress guarantee:** wait-free where the hardware provides fetch-and-add (a fixed number of steps, no loop); the counter is quiescently consistent, not linearizable. **AMP chapter:** 12.

## 2. The problem

One counter that every thread increments is a single cache line that every core fights over. A lock makes it worse, and a fetch-and-add on one cell, though wait-free, still serialises all the traffic on that cell. You want the traffic spread over many cells while every number is still handed out exactly once and none is skipped.

## 3. The idea

Picture a railway junction where trains arrive at one track and a switch sends them alternately left and right. After the switch, each side carries half of the traffic. Chain switches together in the right pattern and the traffic leaving the whole grid is spread evenly over the exit tracks, however the trains arrived. At each exit track, a small ticket machine hands out `i, i + w, i + 2w, ...` where `i` is the track number and `w` the number of tracks. When the grid is quiet (nothing is travelling), the tickets given out are exactly `0, 1, 2, ...` with no gaps.

A *balancer* is the switch. The *step property* is the shape of the exit counts at rest: wire 0 has the most, counts never rise as the wire number grows, and the first and last differ by at most one. A bitonic network of width `w` (a power of two) has this property because two half-size networks feed a *merger* that evens out their two step-shaped outputs.

The price: the counter is only *quiescently consistent*. If thread A is slow inside the network, a thread that starts later can get a smaller number than a thread that already finished. Demo shows it.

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

The top half of the inputs sends even wires to `half[0]` and odd wires to `half[1]`; the bottom half does the opposite. Output `k` of both halves meets in `layer[k]`, which splits it into wires `2k` and `2k + 1`.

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

Every balancer's fetch-and-add is a linearization point of that balancer step. The step property follows by induction: if the two inputs of a merger have the step property, its output has it too, and a balancer turns any count into an alternating split. At rest, wire `i` has handed out `i, i + w, ...` for its count, and the step property says the counts fill the numbers `0..n-1` exactly once. Progress: depth is fixed and every step is one fetch-and-add, so a call takes the same number of steps whatever other threads do. A frozen thread already past the network holds nothing; the stall test shows others finish. The counter has no single linearization point per call: that is why it is not linearizable.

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

Notice: the tokens per wire have the step shape (here 40007 tokens, so wires 0 to 6 have one more than wire 7), and in the width-2 run B returned 1 before C started, yet C returned 0.

## 9. Common mistakes

- **A width that is not a power of two.** The wiring only works for powers of two; the constructors throw.
- **Calling it linearizable.** It is not: see the run above. Do not use it where a later call must see a larger value than an earlier finished call.
- **Reading the exit counts while threads run.** `exitCount` is exact only at rest; mid-run the step property can be briefly violated.
- **No padding.** Balancers and wire counters adjacent in memory share cache lines, which brings back the contention the network removes.

## 10. When to use it

The closest JDK class is `java.util.concurrent.atomic.LongAdder`, which stripes a sum but cannot give out unique tickets. Use a counting network only to study the idea or when you need unique tickets with no hot spot at very high contention; one `AtomicLong.getAndIncrement` is simpler and linearizable and is usually enough.

## 11. Try it yourself

1. Change the width in `Demo` from 8 to 2 and 32 and look at how the exit counts change.
2. Remove the `STRIDE` padding in `NetworkCounter` (set it to 1) and time 8 threads doing a fixed number of calls yourself (the Demo prints no timing); expect noisy numbers that depend on your machine.
3. In a scratch copy, swap `half[1 - in % 2]` for `half[in % 2]` in `Merger` and see which test fails first.
