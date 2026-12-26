/**
 * A lock-free ordered list set: each node's {@code next} pointer carries a "deleted" mark that is
 * changed by the same CAS as the pointer, so removal cannot lose a concurrent insert. The guide is
 * {@code docs/ex15_listset.md}.
 */
package handbook.ex15_listset;
