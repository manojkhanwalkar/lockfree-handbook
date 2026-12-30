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

## Mutation testing (nightly, report only)

Coverage says a line ran. Mutation testing asks whether a test would notice if the line were wrong. [PIT](https://pitest.org) changes the compiled code a little (flips a comparison, removes a call, changes a return value) and runs the tests that cover it. If a test fails, the mutant is **killed**. If all pass, it **survived**.

The `Nightly mutation` workflow (`.github/workflows/mutation.yml`) does this for `common`, `common.structures` and each example, one job each. It is scheduled every night and can be started by hand (`gh workflow run mutation.yml`); see [when a nightly run is skipped](#when-a-nightly-run-is-skipped). It never runs on a pull request and is not a required check. The `Demo` classes are not mutated: they print a walkthrough, and their output lines would drown the real findings. Examples that are only a `Demo` (their algorithm is a shared structure) have no job of their own; `common.structures` covers them. PIT is in the `mutation` Maven profile, so the normal build does not load it.

On your machine:

```
scripts/mutation.sh 13            # one example
scripts/mutation.sh common        # the harness
scripts/mutation.sh structures    # the shared structures, tested by every example
xdg-open target/pit-reports/index.html   # `open` on macOS
```

**Where to read the results.** The `Summary` job shows one table per run: mutants, killed and survived per package. For details, download the `pit-<unit>` artifact and open `index.html`; it marks each changed line.

| Column | Meaning |
|---|---|
| Killed | A test failed. Good. |
| Timed out | The mutant spun or hung and PIT stopped it (1.5 x the normal test time plus 8 s). Counted as detected. |
| Survived | The tests ran the line and still passed. A missing assertion, or a change that makes no difference. |
| No coverage | No test runs the line. |
| Other | Run errors, memory errors (which also count as detected), and mutants the JVM rejects (not viable). |
| Detected | Killed, timed out and memory errors, out of all viable mutants. |

There is no threshold: survivors never fail the run. The run does fail, loudly, when a report cannot be trusted: no mutants, no mutant killed by a test (the tests did not run), mostly run errors, or a unit without a report. PIT itself fails if a test fails before any mutation.

**Limits. A high score does not show that the concurrency is right.**

- PIT does not mutate memory ordering. It does not turn a `volatile` field into a plain one, or swap `VarHandle` `getAcquire`, `setRelease` or `compareAndSet` for weaker or stronger modes. Those bugs are the point of this handbook, and only the stress tests, the linearizability checks, the replayed schedules and review look for them.
- A survivor in a retry loop or a backoff is often harmless: the change makes the code slower, not wrong.
- The tests race real threads, so a few mutants can be killed one night and survive the next. The seed is fixed (`-Dhandbook.seed=1`), but thread timing is not.
- In the `common` job only the common tests run. In an example's job only that example's tests run, so it shows what that example's tests catch.

## Nightly acceptance (x86-64 and ARM)

The `Acceptance` workflow (`.github/workflows/acceptance.yml`) checks the whole handbook on `ubuntu-latest` and `ubuntu-24.04-arm`. It is scheduled every night and can be started by hand (`gh workflow run acceptance.yml`). It never runs on a pull request and is not a required check.

| Check | Passes when |
|---|---|
| Clean `./mvnw verify` | it passes within 10 minutes |
| `RunAll` | every demo passes |
| Each demo alone | it exits 0 in under 10 s |
| Full test suite, 20 seeds | every run passes (seed number N is `1000003 * N`) |

The `Acceptance summary` job shows one table and names every failing check with its machine and seed. Logs of failed checks are in the `acceptance-*` artifacts; a check that hangs is stopped and recorded too. To replay a seed: `./mvnw test -Dhandbook.seed=SEED`. An intermittent failure is a bug; the same seed does not fix the thread timing, so it may take several runs. ARM has a weaker memory model than x86-64, so a failure only there is a strong hint of a missing memory-ordering guarantee.

## When a nightly run is skipped

A scheduled run does nothing if no code changed. Its `Gate` job (`scripts/nightly_gate.py`) finds the last run on `main` that really did the work and ended in success or failure; a skipped or cancelled run does not count, and neither does a run that broke before every result was in. It runs again only if `src/`, `pom.xml`, `.mvn/`, `mvnw`, the workflow or a script it uses (for `Acceptance` also `checkstyle-suppressions.xml`) differs from that commit. A change to docs alone is skipped. If there is no such run, or the lookup fails, it runs. The job summary says why it ran or skipped. A run you start by hand is never skipped.

So a failing night is not repeated until something changes. Note also that GitHub turns scheduled workflows off after 60 days without any repository activity.

## Fast loop for agents

`~/.claude/skills/templates/fast-loop/fast-test.sh` compiles only the files that differ from `HEAD` and runs named JUnit classes in about 3 seconds. `fast-mutate.py` does the mutation checks. Maven runs only for the gates.
