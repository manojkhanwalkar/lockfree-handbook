package handbook.ex10_counting;

/**
 * A bitonic network of width {@code w}: two bitonic networks of width {@code w/2} side by side,
 * whose outputs feed one merger of width {@code w}. At rest, the number of tokens that left each
 * output wire has the <em>step property</em>: wire counts never increase from wire 0 to wire {@code
 * w-1}, and wire 0 and wire {@code w-1} differ by at most one.
 *
 * <pre>
 *   in 0..w/2-1  --&gt; half[0] --+
 *                              +--&gt; merger --&gt; out 0..w-1
 *   in w/2..w-1  --&gt; half[1] --+
 * </pre>
 *
 * <p>Guide: {@code docs/ex10_counting.md}. AMP chapter 12.
 */
public final class Bitonic {
  /** The width, a power of two, at least 2. Final. */
  private final int width;

  /** The two half-size networks, or {@code null} when {@code width == 2}. Final. */
  private final Bitonic[] half;

  /** The merger that joins the halves (for width 2 it is the single balancer). Final. */
  private final Merger merger;

  /**
   * Builds a network.
   *
   * @param width the number of input and output wires; a power of two, at least 2
   */
  public Bitonic(int width) {
    if (width < 2 || Integer.bitCount(width) != 1) {
      throw new IllegalArgumentException("width must be a power of two, at least 2: " + width);
    }
    this.width = width;
    this.merger = new Merger(width);
    this.half = width == 2 ? null : new Bitonic[] {new Bitonic(width / 2), new Bitonic(width / 2)};
  }

  /**
   * Sends one token from input wire {@code in} to an output wire.
   *
   * <p>Progress: wait-free where the hardware provides fetch-and-add: the depth is fixed ({@code
   * log2(w) * (log2(w) + 1) / 2} balancers) and every step is one fetch-and-add, so the step count
   * does not depend on other threads. Linearization point: none for the whole call (see {@link
   * Merger#traverse}); each balancer step has its own.
   *
   * @param in the input wire, {@code 0 <= in < width}
   * @return the output wire, {@code 0 <= result < width}
   */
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
}
