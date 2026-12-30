# Testing: only what a change affects

The 25 examples are independent: an example may import only the JDK, `handbook.common` and its own package, and `RulesTest` fails the build if one does not. So a change inside example 13 cannot break example 11, and running every example's stress tests for it is wasted time. The full suite (stress runs, 2,000-history linearizability checks, repeated seeds) is long by design.

## What runs when

| Change | CI runs | Locally |
|---|---|---|
| Files of one example (code, tests) | that example's tests, 95% coverage of its package | `scripts/test-example.sh 13` |
| A `common` class | the common tests, plus every example whose sources mention that class, directly or through another common class that uses it | `scripts/test-example.sh changed` |
| A shared structure | the common tests plus the examples that use it | same |
| Docs, guides, `spec/`, README, repo settings | nothing but style and structure | none |
| `pom.xml`, `.mvn/`, `ci.yml`, `select_tests.py`, `RunAll` | everything | `scripts/test-example.sh all` |
| Push to `main`, nightly, manual run | everything, with the 95% whole-project gate | |

Style (Spotless, Checkstyle, Error Prone) and `RulesTest` run on every change in the `Style and structure` job. The single required status check is `Build & test`: it passes when every job that was needed passed, so adding an example never changes branch protection.

## How selection works

`scripts/select_tests.py` maps the changed files to units (an example package, or `common`) and prints a JSON matrix that CI turns into one parallel job per unit. For `common` changes it scans simple class names in the sources to find users, which is deliberately conservative: a false positive runs one extra example, never a missed one. `scripts/coverage_check.py` then holds each unit's own package to 95% from JaCoCo's CSV (a partial run cannot meet a whole-project gate). `scripts/check_guides.py` compares every Java excerpt in the example guides with the code, ignoring comments and indentation; `...` marks left-out lines. The script tests run it on every PR, docs-only ones included.

Trade-off: a shared structure's tests live in the example that teaches it, so a PR that changes only the structure is gated on the structure's dependents, and the structure's own 95% figure is confirmed by the full run on `main` and the nightly run.

## Fast loop for agents

`~/.claude/skills/templates/fast-loop/fast-test.sh` compiles only the files that differ from `HEAD` and runs named JUnit classes in about 3 seconds; `fast-mutate.py` does the mutation checks. Maven runs only for the gates.
