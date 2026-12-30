package handbook.ex10_counting;

import handbook.common.Hook;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * A shared counter with no single hot spot: a token enters the {@link Bitonic} network, leaves on
 * some output wire {@code i}, and takes the next ticket {@code i, i + w, i + 2w, ...} from that
 * wire's own counter. Contention is spread over the balancers and the {@code w} wire counters
 * instead of one cell.
 *
 * <pre>
 *   thread --&gt; input --&gt; [ bitonic network ] --&gt; wire i --&gt; counter i --&gt; i + w*k
 * </pre>
 *
 * <p>It is <em>quiescently consistent</em>, not linearizable: once all threads are idle, the
 * tickets handed out are exactly {@code 0..n-1}, but a later call may get a smaller ticket than an
 * earlier call that had already returned. {@code Demo} shows it.
 *
 * <p>Guide: {@code docs/ex10_counting.md}. AMP chapter 12.
 */
public final class NetworkCounter {
  /** Longs between two wire counters: 16 longs = 128 bytes, two cache lines. */
  private static final int STRIDE = 16;

  /** The network width; written once in the constructor, read by every call. Final. */
  private final int width;

  /** The balancer network; built in the constructor, shared by all threads. Final. */
  private final Bitonic network;

  /** The pause points; written once in the constructor, read by {@code next}. Final. */
  private final Hook hook;

  /**
   * One counter per output wire, wire {@code i} at index {@code (i + 1) * STRIDE}. Index 0 side
   * ({@code STRIDE} longs) and the tail are unused padding, so neighbours and the array header
   * never share a cache line with a counter. Only fetch-and-add writes them.
   */
  private final AtomicLongArray wires;

  /**
   * Creates a counter that starts at 0 with no pause points.
   *
   * @param width the network width: a power of two, at least 2
   */
  public NetworkCounter(int width) {
    this(width, Hook.NONE);
  }

  /**
   * Creates a counter that calls {@code hook} at {@code network.beforeOutputCounter}: after the
   * token has crossed the whole network and before it takes its ticket.
   *
   * @param width the network width: a power of two, at least 2
   * @param hook the pause points, usually a stall-test gate
   */
  public NetworkCounter(int width, Hook hook) {
    this.network = new Bitonic(width); // validates the width
    this.width = width;
    this.hook = Objects.requireNonNull(hook, "hook");
    this.wires = new AtomicLongArray((width + 2) * STRIDE);
  }

  /**
   * Returns the network width.
   *
   * <p>Progress: wait-free. Linearization point: the read of the final field {@code width}.
   *
   * @return the number of wires, as given at construction
   */
  public int width() {
    return width;
  }

  /**
   * Takes the next ticket, entering on the input wire derived from the calling thread.
   *
   * <p>Progress and linearization point: see {@link #next(int)}.
   *
   * @return a ticket, unique among all calls
   */
  public long next() {
    return next((int) (Thread.currentThread().threadId() % width));
  }

  /**
   * Takes the next ticket, entering on input wire {@code input}.
   *
   * <p>Progress: wait-free where the hardware provides fetch-and-add: a fixed number of balancer
   * steps, then one fetch-and-add on the wire counter; no loop. Linearization point: none for a
   * linearizable counter. The wire counter's fetch-and-add fixes the ticket (the point after which
   * the result is decided), but a call that starts after another has returned can still get a
   * smaller ticket. Quiescent consistency holds: with no call running, the tickets given out are
   * exactly {@code 0..n-1}.
   *
   * @param input the input wire, {@code 0 <= input < width}
   * @return a ticket, unique among all calls
   */
  public long next(int input) {
    // Cross the network: a fixed number of balancer steps, none waits for another thread.
    int wire = network.traverse(input);
    // Test hook: a stall test may freeze us here. We hold no lock and no turn, so nobody waits.
    hook.at("network.beforeOutputCounter");
    // The ticket is the wire number plus width times the number of earlier tokens on this wire.
    // LINEARIZATION POINT (of the ticket, not of a linearizable counter): the fetch-and-add below.
    return wire + (long) width * wires.getAndIncrement((wire + 1) * STRIDE);
  }

  /**
   * Returns how many tokens have left on {@code wire}. Exact only while no call is running; with
   * all threads idle the counts have the step property.
   *
   * <p>Progress: wait-free, one read. Linearization point: that read.
   *
   * @param wire the output wire, {@code 0 <= wire < width}
   * @return the number of tickets taken from this wire
   */
  public long exitCount(int wire) {
    if (wire < 0 || wire >= width) {
      throw new IndexOutOfBoundsException("wire " + wire + " not in [0, " + width + ")");
    }
    return wires.get((wire + 1) * STRIDE);
  }
}
