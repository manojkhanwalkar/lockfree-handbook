package handbook.ex10_counting;

import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * A two-output switch. Threads that arrive are sent alternately to output 0 (the top) and output 1
 * (the bottom): first arrival top, second bottom, third top, and so on.
 *
 * <pre>
 *   in --&gt; [ toggle ] --&gt; 0  (even arrivals)
 *                     --&gt; 1  (odd arrivals)
 * </pre>
 *
 * <p>Guide: {@code docs/ex10_counting.md}. AMP chapter 12.
 */
public final class Balancer {
  /** Ints of padding on each side of the toggle: 16 ints = 64 bytes, one cache line. */
  private static final int PAD = 16;

  /**
   * The toggle lives at index {@code PAD}; the rest is padding so that no other balancer's toggle
   * (or an object header) shares its cache line. Written only by fetch-and-add, read by nobody
   * else, so it needs no further ordering.
   */
  private final AtomicIntegerArray toggle = new AtomicIntegerArray(2 * PAD + 1);

  /**
   * Sends the caller to an output.
   *
   * <p>Progress: wait-free where the hardware provides fetch-and-add: one add, no loop, whatever
   * other threads do. Linearization point: that add; the previous value's lowest bit is the answer.
   * The counter may overflow; it then wraps through a multiple of two, so the alternation
   * continues.
   *
   * @return 0 for the top output, 1 for the bottom output
   */
  public int traverse() {
    // LINEARIZATION POINT: the fetch-and-add orders this arrival among all others. Even previous
    // values go to the top, odd ones to the bottom, so the outputs alternate exactly.
    return toggle.getAndIncrement(PAD) & 1;
  }
}
