/**
 * Epoch-based reclamation: a thread announces the global epoch while it reads shared nodes, the
 * epoch advances only when every announcing thread has seen the current one, and a retired node is
 * recycled once the epoch is two ahead of the one it was retired in. {@code EpochStack} pools its
 * nodes on top of {@code EpochDomain}; see {@code docs/ex22_epoch.md}.
 */
package handbook.ex22_epoch;
