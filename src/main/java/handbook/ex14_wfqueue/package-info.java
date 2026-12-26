/**
 * The Kogan-Petrank wait-free queue: example 13's linked queue plus an announcement array, so
 * threads finish each other's pending calls in id order and, by the paper's argument (the tests
 * measure {@code 4n + 8} steps; not proved), every call has a bounded number of steps. The guide is
 * {@code docs/ex14_wfqueue.md}.
 */
package handbook.ex14_wfqueue;
