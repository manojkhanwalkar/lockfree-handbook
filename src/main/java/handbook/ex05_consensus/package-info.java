/**
 * One-shot consensus objects built from three different atomic primitives (a two-token queue and
 * {@code getAndSet} for two threads, compare-and-set for any number), plus an explorer that tries
 * every interleaving of a two-thread protocol. The guide is {@code docs/ex05_consensus.md}.
 */
package handbook.ex05_consensus;
