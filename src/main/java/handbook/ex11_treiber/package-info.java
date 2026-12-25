/**
 * The Treiber stack: a lock-free LIFO stack built from one atomic reference to the top node. Push
 * and pop each retry a single compare-and-set; see {@code docs/ex11_treiber.md}.
 */
package handbook.ex11_treiber;
