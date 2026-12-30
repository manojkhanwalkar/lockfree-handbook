package handbook.ex24_mcas;

import handbook.common.Hook;

/**
 * BROKEN ON PURPOSE: installs the cells in the caller's order instead of sorting by id. Two
 * operations that list the same cells in opposite orders help each other forever: the first holds A
 * and wants B, the second holds B and wants A, and helping one means helping the other.
 */
final class UnsortedMultiCas extends MultiCas {
  /**
   * Creates the broken variant.
   *
   * @param hook the pause points
   */
  UnsortedMultiCas(Hook hook) {
    super(hook);
  }

  @Override
  Update<?>[] installOrder(Update<?>[] given, Update<?>[] byId) {
    return given; // BROKEN: the correct code returns byId
  }
}
