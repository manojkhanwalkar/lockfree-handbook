/**
 * Four ways to count with many threads: a plain CAS loop, a CAS loop with backoff, fetch-and-add,
 * and a striped counter with one cell per thread. The first two are lock-free, the last two
 * wait-free; see {@code docs/ex08_counters.md}.
 */
package handbook.ex08_counters;
