---
status: accepted
date: 2027-01-01
decision-makers: [François Martin]
consulted:
  - "[ADR 0162](0162-derive-issue-status-from-readiness.md)"
  - "[Shared claim workflow](https://github.com/martinfrancois/.github/blob/v2.0.0/.github/workflows/claim-issue.yml)"
informed: [Maintainers and contributors]
---

# Remove issue claim limit

## Context and Problem Statement

[ADR 0163](0163-count-only-issues-without-an-open-pr.md) kept a cap of three open issues per
contributor while excluding issues covered by an open pull request. Even with that exclusion,
active contributors who want to take more than three ready issues at once are refused by the
claim bot, and enforcing the cap requires open-PR reference scanning, a per-contributor
concurrency queue and hourly refusal follow-up runs.

How many open issues should one contributor be allowed to hold at a time?

## Decision Drivers

* Let willing contributors take as many ready issues as they want without hitting an artificial cap.
* Keep inactive claims from blocking issues indefinitely.
* Keep the shared claim workflows simple and consistent across repositories.

## Considered Options

* Remove the per-contributor claim limit
* Keep the three-issue limit excluding issues with open pull requests
* Raise the numeric limit

## Decision Outcome

Chosen option: "Remove the per-contributor claim limit", because François Martin decided that
contributors should face no limit on how many open issues they can take, while the existing
inactivity reminders and automatic unassignment (14 days without a pull request or reply, then
unassigned after 7 more days) still release quiet claims back to the pool.

The [claim workflow](../../.github/workflows/claim-issue.yml) and
[claim reminders workflow](../../.github/workflows/claim-reminders.yml) move to
[martinfrancois/.github v2.0.0](https://github.com/martinfrancois/.github/releases/tag/v2.0.0),
dropping `max-open-claims`, `exclude-open-prs` and the claim-limit inputs on
`claim-reminders.yml`, and returning reminders to a daily schedule. This supersedes
[ADR 0163](0163-count-only-issues-without-an-open-pr.md).

### Consequences

* Good, because contributors can claim any available ready issue without waiting on a slot count.
* Good, because the shared workflows no longer need open-PR slot accounting, a per-contributor
  concurrency queue or hourly refusal follow-up scans.
* Bad, because one contributor can hold many open issues until the inactivity reminder releases
  unused ones or a maintainer unassigns them.

### Confirmation

Check the pinned [shared workflow tests](https://github.com/martinfrancois/.github/blob/v2.0.0/tests/claims.test.mjs):
`/take` and plain-word requests assign or hint without listing held issues per contributor, and
`claim-reminders.yml` runs without claim-limit inputs or refusal scans. Existing checks for
assignees, labels, blockers and competing pull requests still apply.

## Pros and Cons of the Options

### Remove the per-contributor claim limit

The claim bot checks each issue's own availability (open, unassigned, eligible label, unblocked,
no competing open pull request) without counting other issues held by the contributor.

* Good, because contributors are never turned away by a quota when ready issues are open.
* Good, because the claim workflow and reminder workflow stay small and run reminders once a day.
* Bad, because nothing stops one person from claiming many issues at once beyond the inactivity
  unassignment timer and maintainer oversight.

### Keep the three-issue limit excluding issues with open pull requests

Retain `max-open-claims: 3` and `exclude-open-prs: true` from ADR 0163.

* Good, because one contributor cannot reserve more than three issues without opening pull requests.
* Bad, because it blocks active contributors who want to queue more than three tasks at once and
  requires extra API calls and hourly reminder scans.

### Raise the numeric limit

Keep the limit machinery with a larger cap such as five or ten issues.

* Good, because it reduces refusals while keeping an upper bound.
* Bad, because any fixed number stays arbitrary while retaining the full complexity of slot
  accounting and refusal follow-ups.

## More Information

Supersedes [ADR 0163](0163-count-only-issues-without-an-open-pr.md).
[ADR 0162](0162-derive-issue-status-from-readiness.md) covers issue readiness.
[GitHub issue triage](../agents/github-issue-triage.md) and
[CONTRIBUTING.md](../../CONTRIBUTING.md) apply the same rule.
