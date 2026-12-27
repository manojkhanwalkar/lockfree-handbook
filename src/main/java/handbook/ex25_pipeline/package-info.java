/**
 * A small analytics pipeline that ingests, deduplicates and counts events by combining four shared
 * structures: {@code SpscRing}, {@code SplitOrderedSet}, {@code StripedCounter} and {@code
 * AtomicSnapshot}. Each stage is wait-free or lock-free, but the whole pipeline is not lock-free.
 * The guide is {@code docs/ex25_pipeline.md}.
 */
package handbook.ex25_pipeline;
