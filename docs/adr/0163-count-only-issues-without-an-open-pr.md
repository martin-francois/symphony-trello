---
status: superseded by [ADR 0178](0178-remove-issue-claim-limit.md)
date: 2026-12-13
decision-makers: [François Martin]
consulted:
  - "[ADR 0162](0162-derive-issue-status-from-readiness.md)"
  - "[Shared claim workflow](https://github.com/martinfrancois/.github/blob/v1.5.0/.github/workflows/claim-issue.yml)"
informed: [Maintainers and contributors]
---

# Count only issues without an open pull request

[ADR 0178](0178-remove-issue-claim-limit.md) supersedes this decision by removing the per-contributor claim limit.

## Context and Problem Statement

The claim bot limits each contributor to three open issues. A contributor who has
submitted all three changes has to wait for a review before picking up more work.
How do we keep issues available to others while work awaits review?

## Decision Drivers

* Limit how many issues one person can reserve without submitting work.
* Let contributors keep working while maintainers review their pull requests.

## Considered Options

* Count only issues without an open pull request
* Count every assigned issue
* Remove the limit

## Decision Outcome

Chosen option: "Count only issues without an open pull request", because it limits
reservations without making review time part of the limit.

The [claim workflow](../../.github/workflows/claim-issue.yml) sets
`max-open-claims: 3` and `exclude-open-prs: true`. A contributor's own open pull
request here, including a draft, covers an issue through a closing link or a
reference in the title, description or a commit message. The same rule applies
to the issue being claimed. A closed pull request no longer covers an open issue.

### Consequences

* Good, because the bot explains which issues still count when it refuses a claim.
* Bad, because a reference shows intent but does not prove that the code addresses the issue.

### Confirmation

Check the pinned [shared workflow tests](https://github.com/martinfrancois/.github/blob/v1.5.0/tests/claims.test.mjs).
Six covered issues leave three slots. A fourth uncovered claim fails, while a
matching pull request still lets its author claim the issue. Existing checks
for assignees, blockers and competing pull requests still apply.

## Pros and Cons of the Options

### Count only issues without an open pull request

The bot checks the contributor's open pull requests when the count reaches three.

* Good, because each submitted change frees a slot.
* Bad, because checking references requires extra GitHub API calls.

### Count every assigned issue

The bot counts open assignments until an issue closes or its assignee changes.

* Good, because the count takes one list of assignments.
* Bad, because a review backlog stops contributors who have already submitted their work.

### Remove the limit

The bot checks each issue's availability without counting other claims.

* Good, because nobody waits for a review to claim another issue.
* Bad, because one person can reserve every available issue without opening a pull request.

## More Information

[ADR 0162](0162-derive-issue-status-from-readiness.md) covers issue readiness.
[GitHub issue triage](../agents/github-issue-triage.md) applies the same limit when
a maintainer assigns a volunteer during triage.
