package handbook.ex22_epoch;

import handbook.common.Hook;

/**
 * The classic mistake, kept on purpose: a retired node is tagged with the epoch the retiring thread
 * <em>pinned</em> at, not with a fresh read of the global epoch. The pinned epoch can be one behind
 * the global one, so the node looks older than it is and is recycled one epoch too early, while a
 * reader pinned in the newer epoch may still be using it. Everything else is inherited from {@link
 * EpochDomain}. Never use it.
 *
 * @param <N> the node type
 */
final class BrokenEpochDomain<N> extends EpochDomain<N> {
  BrokenEpochDomain(int threads, int batch, int limit, Recycler<N> recycler, Hook hook) {
    super(threads, batch, limit, recycler, hook);
  }

  /**
   * Tags with the pinned epoch. BUG: it may lag the global epoch.
   *
   * @param me the retiring thread's id
   * @return the epoch this thread pinned at (or the global one if it is not pinned)
   */
  @Override
  long tagFor(int me) {
    long pinned = pinnedEpoch(me);
    return pinned == INACTIVE ? epoch() : pinned;
  }
}
