/**
 * A priority queue built on the shared lock-free skip list: entries are ordered by priority then by
 * arrival number, and {@code removeMin} claims the first unclaimed entry it walks past. It is
 * quiescently consistent, not linearizable. The guide is {@code docs/ex18_pqueue.md}.
 */
package handbook.ex18_pqueue;
