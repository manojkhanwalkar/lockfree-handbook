package handbook.ex10_counting;

/**
 * A merger of width {@code w}: takes two input halves, each already "step shaped" (see the guide),
 * and produces one step-shaped output. It is {@code w/2} output balancers (the layer) fed by two
 * mergers of width {@code w/2}.
 *
 * <pre>
 *   x0 x1 x2 x3 | y0 y1 y2 y3        w = 8
 *   evens of x + odds of y  --&gt; half[0] --+
 *   odds of x + evens of y  --&gt; half[1] --+--&gt; layer[k] takes output k of both halves
 *                                         layer[k] --&gt; wires 2k and 2k+1
 * </pre>
 *
 * <p>Guide: {@code docs/ex10_counting.md}. AMP chapter 12.
 */
public final class Merger {
  /** The width, a power of two, at least 2. Final. */
  private final int width;

  /** The output layer, {@code width / 2} balancers. Final. */
  private final Balancer[] layer;

  /** The two half-size mergers, or {@code null} when {@code width == 2}. Final. */
  private final Merger[] half;

  /**
   * Builds a merger.
   *
   * @param width the number of input and output wires; a power of two, at least 2
   */
  public Merger(int width) {
    if (width < 2 || Integer.bitCount(width) != 1) {
      throw new IllegalArgumentException("width must be a power of two, at least 2: " + width);
    }
    this.width = width;
    this.layer = new Balancer[width / 2];
    for (int i = 0; i < layer.length; i++) {
      layer[i] = new Balancer();
    }
    this.half = width == 2 ? null : new Merger[] {new Merger(width / 2), new Merger(width / 2)};
  }

  /**
   * Sends one token from input wire {@code in} to an output wire.
   *
   * <p>Progress: wait-free where the hardware provides fetch-and-add: exactly {@code log2(width)}
   * balancer steps, no loop. Linearization point: none for the whole call; it is a path of
   * independent fetch-and-adds ({@link Balancer#traverse}), so the network is quiescently
   * consistent, not linearizable.
   *
   * @param in the input wire, {@code 0 <= in < width}
   * @return the output wire, {@code 0 <= result < width}
   */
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
}
