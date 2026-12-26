/**
 * Hazard pointers: a thread publishes the node it is about to use in a per-thread "hazard slot",
 * and a retired node is recycled only when no slot holds it. {@code HazardStack} pools its nodes on
 * top of {@code HazardDomain}; see {@code docs/ex21_hazard.md}.
 */
package handbook.ex21_hazard;
