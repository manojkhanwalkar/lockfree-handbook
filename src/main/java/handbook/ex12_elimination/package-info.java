/**
 * The elimination backoff stack: a lock-free stack whose threads, after losing a race for the top,
 * try to hand their item straight to an opposite operation in a small exchange array. The guide is
 * {@code docs/ex12_elimination.md}.
 */
package handbook.ex12_elimination;
