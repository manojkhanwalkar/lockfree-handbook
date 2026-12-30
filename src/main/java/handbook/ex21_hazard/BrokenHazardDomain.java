package handbook.ex21_hazard;

import handbook.common.Hook;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The classic mistake, kept on purpose: {@link #protect} publishes the node but never re-reads the
 * source. Between the first read and the publish another thread may unlink and retire the node, and
 * a scan that ran before our slot was visible recycles it, so the "protected" node can be recycled
 * while we use it. Everything else is inherited from {@link HazardDomain}. Never use it.
 *
 * @param <N> the node type
 */
final class BrokenHazardDomain<N> extends HazardDomain<N> {
  private final Hook hook;

  /**
   * Creates the broken domain.
   *
   * @param threads how many thread ids will use it, at least 1
   * @param slotsPerThread hazard slots per thread, at least 1
   * @param recycler called with every node a scan finds unprotected
   * @param hook the pause points
   */
  BrokenHazardDomain(int threads, int slotsPerThread, Recycler<N> recycler, Hook hook) {
    super(threads, slotsPerThread, recycler, hook);
    this.hook = hook;
  }

  /**
   * Reads, publishes, and trusts the read. Lock-free in form but not correct.
   *
   * @param me the calling thread's id
   * @param slot the slot to use
   * @param source the shared pointer
   * @return the node read, which may already be recycled
   */
  @Override
  public N protect(int me, int slot, AtomicReference<N> source) {
    N seen = source.get();
    if (seen == null) {
      clear(me, slot);
      return null;
    }
    hook.at("hazard.beforePublish");
    publish(me, slot, seen);
    // BUG: no second read of source here. The node may have been retired and recycled before the
    // publish above became visible.
    hook.at("hazard.afterProtect");
    return seen;
  }
}
