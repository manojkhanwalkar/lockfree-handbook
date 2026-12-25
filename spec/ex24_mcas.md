### 24. Multi-word CAS

This goes beyond AMP. It is the clearest demonstration of helping through descriptors, and follows the approach of Harris, Fraser and Pratt.

- **Build:** `Cell<T>` and `MultiCas.compareAndSet(List<Update<?>>)`, plus `MultiCas.read(cell)`.
- **How it works:** A descriptor lists the cells with their expected and new values, and holds a status: `UNDECIDED`, `SUCCEEDED` or `FAILED`.
  1. Sort the cells by a unique id. This fixed order is what makes helping terminate.
  2. Install the descriptor in each cell in turn, only if the cell holds the expected value *and* the status is still `UNDECIDED`.
  3. CAS the status to its final value.
  4. Replace the descriptor in every cell with the new value, or with the expected value on failure.
- **Conditional install:** Step 2 needs its own small descriptor, `Install`. Without it, a slow helper could reinstall a finished operation.

```java
Object install(Install r) {                          // returns the value seen
    while (true) {
        if (r.cell().value.compareAndSet(r.expected(), r)) { complete(r); return r.expected(); }
        Object seen = r.cell().value.get();
        if (seen instanceof Install other) { complete(other); continue; }
        if (seen != r.expected()) return seen;       // a value or a Descriptor
    }
}

void complete(Install r) {
    boolean open = r.descriptor().status.get() == UNDECIDED;
    r.cell().value.compareAndSet(r, open ? r.descriptor() : r.expected());
}
```

- **Handling what ****`install`**** returns:** Your own descriptor means a helper already installed it, so continue. Another descriptor means help that operation to completion, then retry this cell. Any other unexpected value means fail.
- **Reading:** `read` must help and retry when it finds either descriptor type, so internal objects never leak out.
- **Hook:** `mcas.afterInstall`.
- **Demo:** Move units between random pairs of 6 cells. Freeze one thread after it installs its first descriptor and show another completing its operation.
- **Tests:** The total over all cells is unchanged. `LinChecker` with a two-cell model. Stall tests at the hook. Reject duplicate cells in one call.
- **Pitfall:** Comparison is by identity. Expected values must be references returned by `read`, never re-boxed numbers.
