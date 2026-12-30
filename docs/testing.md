# Testing: only what a change affects

This page is for people who change the code. It explains which tests run when, and why.

**The main idea.** The 25 examples are independent. An example may import only the JDK, `handbook.common` and its own package, and `RulesTest` fails the build if one does not. So a change inside example 13 cannot break example 11. The full suite is long by design: it has stress runs, 2,000-history linearizability checks and repeated seeds. There is no point in running all of it for every change.

## What to run on your machine

```
scripts/test-example.sh 13        # one example: its tests, RulesTest, 95% line coverage of its package
scripts/test-example.sh changed   # whatever your commits since origin/main affect
scripts/test-example.sh all       # everything
```

If a test fails, it is a bug, even if the next run passes. The output shows the random seed. Run again with `-Dhandbook.seed=N` to get the same random choices; the timing of the threads can still differ.

## What CI runs

| Change | CI runs | Locally |
|---|---|---|
| Files of one example (code, tests) | that example's tests, 95% coverage of its package | `scripts/test-example.sh 13` |
| A `common` class | the common tests, plus every example whose sources mention that class, directly or through another common class that uses it | `scripts/test-example.sh changed` |
| A shared structure | the common tests plus the examples that use it | same |
| Docs, guides, `spec/`, README, repo settings | nothing but style and structure | none |
| `pom.xml`, `.mvn/`, `ci.yml`, `select_tests.py`, `RunAll` | everything | `scripts/test-example.sh all` |
| Push to `main`, nightly, manual run | everything, with the 95% whole-project gate | |

The `Style and structure` job runs on every change. It covers Spotless, Checkstyle, Error Prone and `RulesTest`.

## What must pass before a merge

`main` is protected. A pull request needs these eight checks:

- `Build & test`
- `Style and structure (Java 21)` and `Style and structure (Java 26)`
- `Analyze (java-kotlin)` and `Analyze (actions)`
- `Dependency review`, `Dependency scan` and `Secret scan`

`Build & test` is one check that sums up all test jobs: it passes when every job that was needed passed. So adding an example never changes the branch protection.

The branch must also be up to date with `main`, and the history is linear. The rules apply to admins too. Force-pushes and deleting `main` are blocked.

## How the selection works

1. `scripts/select_tests.py` maps the changed files to units: an example package, or `common`. CI turns each unit into one parallel job.
2. For a change in `common`, it looks for the class name in the sources to find the users. This errs on the safe side: it may run one example too many, but never misses one.
3. `scripts/coverage_check.py` holds each unit's own package to 95% line coverage, from JaCoCo's CSV report. A partial run could not meet a gate for the whole project.
4. `scripts/check_guides.py` compares every Java excerpt in the example guides with the code. It ignores comments and indentation, and `...` marks left-out lines. It runs on every pull request, also when only docs changed.

**A known trade-off.** The tests of a shared structure live in the example that teaches it. So a pull request that changes only the structure is held to the tests of the examples that use it. The structure's own 95% figure is confirmed by the full run on `main` and by the nightly run.

## Fast loop for agents

`~/.claude/skills/templates/fast-loop/fast-test.sh` compiles only the files that differ from `HEAD` and runs named JUnit classes in about 3 seconds. `fast-mutate.py` does the mutation checks. Maven runs only for the gates.
