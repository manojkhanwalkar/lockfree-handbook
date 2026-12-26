/**
 * Progress guarantees side by side: the same counter built three ways (blocking, lock-free,
 * wait-free) plus an obstruction-free pair read. Freezing one thread inside each shows who else
 * still finishes; see {@code docs/ex01_progress.md}.
 */
package handbook.ex01_progress;
