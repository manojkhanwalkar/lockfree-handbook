### 12. Elimination backoff stack

- **Build:** `Exchanger<T>` (your own, not the JDK class), `EliminationArray<T>` and `EliminationStack<T>`.
- **How it works:** When the CAS on top fails, a thread waits briefly at a random slot in an array. A push and a pop that meet there swap the item directly and never touch the top. Two pushes or two pops that meet gain nothing and retry.
- **Exchanger states:** Hold the item and state together in one `AtomicStampedReference`.
  1. `EMPTY`: first thread CASes its item in and moves to `WAITING`.
  2. `WAITING`: second thread CASes its own item in and moves to `BUSY`, then returns the first item.
  3. `BUSY`: the first thread takes the item and resets to `EMPTY`. Others treat the slot as occupied and leave.
- **Timeout rule:** When its wait expires, the first thread CASes `WAITING` to `EMPTY`. If that CAS fails, a partner has arrived, so it must complete the exchange.
- **Linearizes at:** the CAS to `BUSY` for eliminated pairs, with the push ordered immediately before the pop.
- **Demo:** Print how many operations were eliminated and how many went through the top.
- **Tests:** `LinChecker`, `Conservation`, and a direct test of the timeout race. At least one elimination must occur in a forced-collision test.
- **Pitfall:** Pop offers a “no item” marker. Wrap offers in a record rather than using `null`, so that push–push and pop–pop meetings are unmistakable.
