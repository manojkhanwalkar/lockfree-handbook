/**
 * A small fork/join pool: one work-stealing deque per worker, tasks that never wait for their
 * children, and a termination counter that is incremented before and decremented after. The guide
 * is {@code docs/ex20_scheduler.md}.
 */
package handbook.ex20_scheduler;
