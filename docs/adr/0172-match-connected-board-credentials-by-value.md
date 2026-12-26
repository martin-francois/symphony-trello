---
status: accepted
date: 2026-12-26
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #1319](https://github.com/martin-francois/symphony-trello/issues/1319)"
  - "[ADR 0157](0157-connect-workflows-and-isolate-card-credentials.md)"
informed: [Maintainers, Operators]
---

# Match connected board credentials by value

## Context and Problem Statement

A worker removes the credential source variables of every connected board from the environment of
its Codex and hook processes. It also removes any other variable whose value contains the worker's
own Trello key or token. It did not do that for the other boards. If the operator's shell exports
another board's token under an unrelated name, such as `OTHER_BOARD_TOKEN_COPY`, a session on this
board could read it.

`CredentialSources` holds file paths and variable names only, so the worker had no value to compare.
How should a worker find these copies without keeping other boards' secrets in memory?

## Decision Drivers

* A session on one board must not receive another connected board's key or token.
* A worker must not keep, log or persist another board's key or token.
* A short or blank value must not remove variables a session needs, such as `PATH`.
* The worker's own board and the other boards must follow the same rule.

## Considered Options

* Compare the values while the boards are resolved and keep only the variable names.
* Keep every board's key and token in the worker's configuration.
* Document that only source variables and copies of the worker's own credentials are removed.

## Decision Outcome

Chosen option: "Compare the values while the boards are resolved and keep only the variable names".

Before it starts sessions, the worker already resolves each connected board's configuration, which
includes the key and token, to learn its credential sources. At that point it also compares the key
and token with the values of its own environment and adds the names of matching variables to that
board's `CredentialSources`. The resolved configuration of the other board is a local value of this
step and is not stored. Child environments then drop the variables by name. A child environment
starts as a copy of the worker's own environment, which does not change while the worker runs, so
the names stay correct for as long as the resolution is used.

A value matches when it contains the whole key or token. A key or token counts only when it is not
blank and has at least 8 characters. Trello keys and tokens have 32 characters or more, so the limit
does not affect a working Trello credential. Without it, a mistyped key such as `/usr` would remove
`PATH`. The worker's own board uses the same comparison. It is repeated with the board's current key
and token before sessions start, because a rotated token file can match a variable that the loaded
configuration did not match. If the worker's own workflow or credential file is unusable at that
point, the worker logs it and keeps the names from its last valid configuration, as it keeps running
on that configuration anyway.

### Consequences

* Good, because a copied token of any connected board stays out of Codex and hook processes.
* Good, because no secret value of another board leaves the resolution step.
* Good, because the comparison reuses the resolution of ADR 0157 and reads no additional files.
* Bad, because a copy that is encoded, for example as base64, is not found.
* Bad, because a key or token under 8 characters is removed only through its source variable. This
  can happen only with a Trello-compatible test endpoint.

### Confirmation

`ConnectedWorkflowResolverTest` starts from an environment with a copied token and a URL that
contains another board's key. It checks that both variables are removed, that an unrelated variable
stays, and that the session configuration does not contain the values. `ProcessEnvironmentTest`
checks that short, empty and blank credentials remove no unrelated variable.

## Pros and Cons of the Options

### Compare the values while the boards are resolved and keep only the variable names

The resolution step reads each board's key and token, looks for them in the worker's environment,
and returns the names of the matching variables.

* Good, because the secret values are not stored in any configuration object.
* Good, because every later consumer needs only the existing removal by name.
* Bad, because an unrelated variable is removed if its value happens to contain a full credential.

### Keep every board's key and token in the worker's configuration

The session configuration carries the values, and the code that starts a process compares them with
the child environment.

* Good, because the comparison uses the exact environment of the child process.
* Bad, because every worker holds every board's secrets for the length of its sessions, where a log
  statement or a serialized configuration could expose them.

### Document that only source variables and copies of the worker's own credentials are removed

The behavior stays as it was, and the documentation states the limit.

* Good, because it needs no code.
* Bad, because the operator must notice and remove each copy in their shell environment.

## More Information

Revisit this decision if workers stop resolving the configuration of the other boards, or if a
credential source appears whose values can be shorter than 8 characters.
[ADR 0157](0157-connect-workflows-and-isolate-card-credentials.md) describes when the boards are
resolved and how the names are used.
