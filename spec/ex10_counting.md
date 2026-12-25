### 10. Bitonic counting network

- **Build:** `Balancer`, `Merger`, `Bitonic` and `NetworkCounter`, with width a power of two.
- **How it works:** A balancer sends arriving threads alternately to its top and bottom outputs, using `getAndIncrement() & 1`. Balancers are wired so that finished traffic is spread evenly over the outputs. Output wire `i` then hands out `i, i + w, i + 2w, …`, where `w` is the width.

```java
// Merger of width w: w/2 output balancers, two half-size mergers when w > 2
int traverse(int in) {
    if (w == 2) return layer[0].traverse();
    int out = in < w / 2 ? half[in % 2].traverse(in / 2)
                         : half[1 - in % 2].traverse(in / 2);
    return 2 * out + layer[out].traverse();
}

// Bitonic of width w: two half-size bitonics feeding a merger
int traverse(int in) {
    if (w == 2) return merger.traverse(in);
    int side = in / (w / 2);
    return merger.traverse(side * (w / 2) + half[side].traverse(in % (w / 2)));
}
```

- **Progress:** Wait-free, because depth is fixed and every step is one fetch-and-add.
- **Hook:** `network.beforeOutputCounter`.
- **Demo:** Show the output distribution. Then show it is not linearizable, using width 2: A exits on wire 0 and is frozen; B exits on wire 1 and returns 1; C starts after B returned, exits on wire 0 and returns 0.
- **Tests:** The step property holds at rest: for `i < j`, `out[i] - out[j]` is 0 or 1. Tickets are unique with no gaps once all threads finish.
