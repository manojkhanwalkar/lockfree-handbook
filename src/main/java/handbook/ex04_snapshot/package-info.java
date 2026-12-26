/**
 * A wait-free atomic snapshot (a scan returns all slots as of one instant, even while writers keep
 * updating) next to an obstruction-free one whose scan only retries. The wait-free structure is
 * {@code handbook.common.structures.AtomicSnapshot}; see {@code docs/ex04_snapshot.md}.
 */
package handbook.ex04_snapshot;
