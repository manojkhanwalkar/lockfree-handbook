/**
 * An obstruction-free software transactional memory in the style of DSTM: each object points to an
 * immutable locator, and one CAS on a transaction's status commits all of its writes at once. The
 * guide is {@code docs/ex23_stm.md}.
 */
package handbook.ex23_stm;
