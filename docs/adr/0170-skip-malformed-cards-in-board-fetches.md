---
status: accepted
date: 2026-12-26
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #835](https://github.com/martin-francois/symphony-trello/issues/835)"
  - "[GitHub issue #772](https://github.com/martin-francois/symphony-trello/issues/772)"
  - "[ADR 0116](0116-fuzz-trello-card-payload-mapping.md)"
  - "[ADR 0158](0158-reject-null-trello-responses.md)"
informed: [Future maintainers, Contributors, Operators]
---

# Skip Malformed Cards In Candidate And Terminal Fetches

## Context and Problem Statement

`TrelloClient` maps every card payload of a board fetch to a `Card`. A malformed `idShort`, `due`,
`dateLastActivity`, comment `date`, or `pos` makes the mapping throw `trello_unknown_payload`.
Lookups of single cards already report such a card as failed and return the others. The candidate
and terminal fetches did not catch the error, so one malformed card failed the whole fetch. The
orchestrator then skipped dispatch for that tick, and every later tick failed the same way until
someone changed the card.

What should a board fetch do with a card it cannot map?

## Decision Drivers

* One card must not stop work on every other card of the board.
* An operator must be able to find the malformed card.
* A failed Trello request must not look like a board with fewer cards.
* Symphony must not guess the meaning of a value it does not understand.

## Considered Options

* Skip the card with a warning and return the others.
* Fail the whole fetch.
* Read the malformed field as missing.

## Decision Outcome

Chosen option: "Skip the card with a warning and return the others", because it limits the effect to
the malformed card and names that card in the log.

`TrelloClient.normalizeOrSkip` catches only the `trello_unknown_payload` error of the mapping. The
candidate fetch, the board request of the terminal fetch, and its archived-list requests all use it.
Requests stay outside that catch. A failed request, a `null` response, and a list with a `null`
element therefore still fail the whole fetch, as [ADR 0158](0158-reject-null-trello-responses.md)
decided. `SPEC.md` section 11.3 has the rule.

This is a compatible change. A board with a malformed card dispatched nothing before.

### Consequences

* Good, because the other cards on the board are still dispatched and cleaned up.
* Good, because the warning has the card ID, which the failed fetch did not log.
* Bad, because the malformed card itself is not dispatched, and its workspace is not removed at
  startup, until its data can be read again.
* Bad, because the warning repeats on every poll while the card stays malformed.

### Confirmation

`TrelloClientTest` runs each of the three card list requests with one malformed and one valid card,
and checks the returned card and the warning. It also checks that a failed request still fails each
fetch.

## Pros and Cons of the Options

### Skip the card with a warning and return the others

Catch the mapping error for one card, log the card ID and the error code, and continue with the next
card.

* Good, because it matches how a card without a name or board ID was already skipped.
* Good, because it matches the per-card failures of single-card lookups.
* Bad, because an operator has to read the log to learn why the card is not picked up.

### Fail the whole fetch

Let the mapping error end the fetch, so the orchestrator skips dispatch for the tick.

* Good, because nobody can overlook the problem.
* Bad, because one card blocks the board until someone edits it.

### Read the malformed field as missing

Map a malformed optional field to `null` and return the card.

* Good, because the card can still be dispatched.
* Bad, because it hides a payload the client does not understand. For example, a card with an
  unreadable `pos` would be sorted as if Trello had sent no position.
* Bad, because single-card lookups reject the same field, so the card would fail later in the run.

## More Information

[ADR 0116](0116-fuzz-trello-card-payload-mapping.md) records the fuzz finding that made malformed
fields fail with a typed error. Revisit this decision if operators need to see malformed cards
outside the log.
