/**
 * Building stronger registers from weaker ones: a single-reader single-writer cell, a multi-reader
 * single-writer register (an {@code n x n} table of stamped values) and a multi-reader multi-writer
 * register (one such register per writer). A construction exercise, not something to use: a Java
 * {@code volatile} field is already an atomic multi-writer register; see {@code
 * docs/ex03_registers.md}.
 */
package handbook.ex03_registers;
