---
status: accepted
date: 2026-12-11
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #1474](https://github.com/martin-francois/symphony-trello/issues/1474)"
  - "[ADR 0138](0138-audit-issue-labels-with-a-local-script.md)"
informed: [Maintainers, Contributors]
---

# Derive issue status from readiness and assignment

## Context and Problem Statement

The label audit treated every free issue as an invitation to contributors. Some ready
work needs maintainer credentials or privately held evidence. How should a contributor
find work they can start and verify?

## Decision Drivers

* Account for issue dependencies and unfinished triage.
* Keep contributor eligibility through assignment and inactivity releases.

## Considered Options

* Derive status from readiness and let maintainers decide eligibility.
* Offer every unassigned ready issue.

## Decision Outcome

Chosen option: "Derive status from readiness and let maintainers decide eligibility."
GitHub Actions updates the native issue status from triage, blockers, assignments and
closing pull requests. A triager decides whether to accept an outside report and whether
outside contributors have the access to finish it. Only `help wanted` allows a claim.
The claim workflow checks current labels, blockers and assignments before accepting it.

### Consequences

* Good, because contributors can bookmark unassigned Todo issues with `help wanted`.
* Bad, because a triager must check access to the inputs needed for verification.

GitHub checks the issue state and writes the status in separate API requests. The workflow
reads the state immediately before writing and skips a closed issue. The project accepts
one remaining race to keep status updates automatic. If someone closes an issue between
those requests, assigning an open status reopens it. The issue timeline shows the closure
followed by the automated reopen. Close it again with its original reason and, for a
duplicate, its original issue link. [GitHub issue mutations](https://docs.github.com/en/graphql/reference/issues#setissuestatus)

### Confirmation

The issue label audit tests cover readiness, assignment and open closing pull requests.
The Actions job runs the same reconciliation command as a fresh checkout.

## Pros and Cons of the Options

### Derive status from readiness and let maintainers decide eligibility

The status tracks work a maintainer can start. A contributor finds eligible work by label.

### Offer every unassigned ready issue

Adding the label mechanically saves a triage decision but invites claims on work that
requires the maintainer's accounts.

## More Information

[ADR 0138](0138-audit-issue-labels-with-a-local-script.md) describes the read-only label audit.
Status reconciliation uses the same issue query and readiness rules.
