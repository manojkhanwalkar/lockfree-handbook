# Security policy

## Reporting a vulnerability

Please do **not** open a public issue. Use GitHub's private vulnerability reporting instead (*Security → Report a vulnerability* on this repository). You should get an acknowledgement within 3 working days.

## Scope

This repository is a teaching project: single-process Java examples with no network service, no stored personal data and no runtime dependencies. The relevant risks are in the build and the supply chain, so CI runs CodeQL, dependency review, a dependency vulnerability scan and a secret scan on every pull request, and the build fails on any finding. Never commit secrets or `.env` files.
