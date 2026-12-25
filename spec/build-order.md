## Build order and acceptance

Build in six phases and keep `mvn -q verify` green at the end of each. Commit after every phase.

1. **Harness:** `pom.xml`, `common`, and its tests, including the illegal histories that `LinChecker` must reject.
2. **First structures:** examples 1, 2, 8, 11 and 13. These exercise the whole harness.
3. **Foundations:** examples 3, 4, 5, 6 and 7.
4. **Sets and hazards:** examples 9, 10, 12, 15, 16, 17 and 18.
5. **Advanced:** examples 14, 19, 20, 21, 22, 23 and 24.
6. **Finish:** example 25, `RunAll` and `README.md`.

### Each example is done when

- Its `Demo` runs alone from the command line, finishes in under 10 seconds and exits 0
- Its tests pass 20 times in a row with different seeds
- Every public method documents its progress guarantee and linearization point
- Its Markdown guide has all eleven sections, and its excerpts and sample output match the final code
- Its code meets the comment rules, with every CAS, retry and helping step explained
- It imports only the JDK, `handbook.common` and its own package
- Its algorithm code uses no locks, except in classes labelled as blocking baselines

### The project is done when

- `mvn -q verify` passes from a clean checkout in under 10 minutes
- `RunAll` reports 25 passes
- The README lists every example with its guarantee, command, AMP chapter and a link to its guide
- Every departure from this spec is listed in `DEVIATIONS.md` with a reason

### Optional extension

Add OpenJDK `jcstress` tests for examples 2, 11, 13 and 19 in a separate Maven profile. It probes compiler and CPU reorderings that ordinary stress tests rarely hit. Run it on an ARM machine too if one is available, because x86 hides many ordering mistakes.

## Sources

The chapter mapping uses the publisher’s table of contents, not the book’s text. The specs draw on general knowledge of these published algorithms, so check details against your own copy of the book where they matter.

- [The Art of Multiprocessor Programming, 2nd edition](https://shop.elsevier.com/books/the-art-of-multiprocessor-programming/herlihy/978-0-12-415950-1), publisher’s page and chapter list
- [Wait-free queues with multiple enqueuers and dequeuers](https://cris.iucc.ac.il/en/publications/wait-free-queues-with-multiple-enqueuers-and-dequeuers/), Kogan and Petrank, PPoPP 2011 (example 14)
- [A Practical Multi-Word Compare-and-Swap Operation](https://www.cl.cam.ac.uk/netos/papers/2002-casn.pdf), Harris, Fraser and Pratt, DISC 2002 (example 24; further reading)
