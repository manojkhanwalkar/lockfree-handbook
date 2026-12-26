/**
 * A lock-free universal construction: any deterministic sequential object becomes a concurrent one
 * by logging its operations in a linked list and replaying the log on a private copy. The guide is
 * {@code docs/ex06_universal_lf.md}.
 */
package handbook.ex06_universal_lf;
