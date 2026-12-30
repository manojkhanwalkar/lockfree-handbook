# lockfree-handbook: working notes for coding agents

25 independent Java examples that teach lock-free and wait-free programming. The requirements live in `spec/`, split so that you read only what your task needs (the whole spec is about 13k tokens; your slice is 1 to 3k). Source: the "Lock-free and wait-free Java: tutorial handbook and build spec" doc.

## Read only this
1. This file.
2. `spec/00-core.md` once per session (rules, comment style, guide template, common code). Read `## Common code` and `## Project setup` by heading, not top to bottom, if you already know the rest.
3. `spec/exNN_name.md` for the example you are building. Nothing else in `spec/` unless it names it.
4. `docs/common.md` for the harness API. **Do not read the harness sources**; the signatures there are enough.

Never load `spec/` whole, other examples' specs or code, or `target/`.

## Layout
`src/main/java/handbook/{common,common/structures,exNN_name}`, tests mirror it. Docs: `docs/exNN_name.md` (guide), `docs/common.md`, `docs/testing.md`. An example imports only the JDK, `handbook.common` and its own package (`RulesTest` fails the build otherwise). No locks in algorithm code (blocking baselines carry a comment line starting `BLOCKING BASELINE:`).

## Testing: run only what changed
Examples are independent, so never run the whole suite while iterating.
- Iterate: `scripts/test-example.sh 13` (or `common`, `changed`). It runs that package's tests plus `RulesTest` and checks 95% line coverage for that package only. About 20 s.
- Faster still: the fast loop (`~/.claude/skills/templates/fast-loop/`): `fast-test.sh <worktree> <TestClass>...` (javac + JUnit launcher, about 3 s) and `fast-mutate.py` for the 8 mutation checks. Maven only for gates.
- Gates before a commit: `./mvnw spotless:apply`, then `scripts/test-example.sh <NN>` (Checkstyle runs in CI and in `./mvnw checkstyle:check`).
- CI selects tests from the diff (`scripts/select_tests.py`): an example change runs that example; a `common` class change runs common plus the examples that mention it; `pom.xml`, `.mvn`, `ci.yml` or the selector run everything. Docs-only changes run only the style and structure job. `main`, nightly and manual runs always run the full suite and the 95% project gate.
- Never weaken a test, shorten a stress run or add a lock to pass. An intermittent failure is a bug: print the seed (`-Dhandbook.seed`) and find the cause.

## Building one example (one agent, one worktree, one PR)
Code and tests first, then mutation checks, then the guide from the real output. Two commits per example: the code and tests, then `Docs: exNN guide`. One PR per example or per small batch; keep PRs under 250 changed lines where a review agent would otherwise be required, or expect the full review. Use Sonnet at medium effort for building; the gating review is separate.
The spec's "Each example is done when" list is the acceptance test. Record any departure in `DEVIATIONS.md`. If the spec and your knowledge disagree, stop and report; do not silently change an algorithm.

## Orchestration (keep the main session's context small)
Subagents are files in `.claude/agents/`: `example-lead` (Sonnet), `example-builder` (Sonnet), `example-reviewer` (Opus) and `example-fixer` (Sonnet). The main session dispatches one fresh `example-lead` per PR or task with a self-contained brief (goal, spec path, memory files, stop conditions, one-line return), then checks the result itself (`gh pr view`, the runs on the default branch, `git worktree list`) before the next. It builds and reviews nothing. The example lead builds and reviews nothing either: it dispatches builder, reviewer and fixer, checks their facts, merges, syncs, cleans up and writes `resume-here.md` after each step. The reviewer gets only the PR number, edits nothing in the repo and posts its own findings on the PR; no finding is dropped or lowered by anyone else, and a disputed one goes to a second reviewer or the user. Depth is two: main session, example lead, helpers; helpers start no agents. At most 3 agents run at once, the example lead included, one worktree each. An example lead that cannot start helpers stops and reports. Shared lessons are in `docs/agent-lessons.md`, read once per agent.

## Style (the build fails otherwise)
Google Java Style via Spotless, Checkstyle `google_checks` (with `PackageName` suppressed only for `exNN_` packages) and Error Prone with warnings as errors. Known traps: test method names must not contain an `A` followed by a capital (`aSlot`, `AStack`), no consecutive capitals, no wildcard imports, a javadoc first sentence ends with a period. Java 21 language level; records for immutable descriptors.

## Lessons carried over from earlier projects
- One CI job per example, one aggregate required check (`Build & test`): branch protection never has to change when examples are added.
- Keep Maven calls short and few; the harness caps parallel builds with `templates/fast-loop/mvnslot.sh` (set `MVN_SLOT` to its path) when several agents work at once. At most about 3 agents at a time, one worktree each.
- Do not poll CI; one background wait that reports once.
- Print and replay seeds; no sleeps in tests (use latches and hooks); every wait has a timeout.
