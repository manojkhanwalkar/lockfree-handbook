## What and why

<!-- One or two sentences. Name the example(s) touched, e.g. ex13. Link the issue if there is one. -->

## Checklist

- [ ] Tests for what changed: `scripts/test-example.sh <NN|common|changed>` (CI runs only the affected examples; the full suite runs on main)
- [ ] Every behaviour change has a test that fails without it; coverage of the changed package is 95% or more
- [ ] `./mvnw spotless:apply checkstyle:check` clean (Google Java Style)
- [ ] No locks in algorithm code (a blocking baseline has a comment line starting `BLOCKING BASELINE:`); the example imports only the JDK, `handbook.common` and its own package
- [ ] Every public method's Javadoc states its progress guarantee and linearization point
- [ ] Guide in `docs/` matches the final code; any departure from `spec/` is listed in `DEVIATIONS.md`
