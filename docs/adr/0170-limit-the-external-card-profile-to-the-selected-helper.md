---
status: accepted
date: 2026-12-26
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #1316](https://github.com/martin-francois/symphony-trello/issues/1316)"
  - "[GitHub issue #1216](https://github.com/martin-francois/symphony-trello/issues/1216)"
  - "[ADR 0157](0157-connect-workflows-and-isolate-card-credentials.md)"
informed: [Maintainers, Operators]
---

# Limit the external card profile to the selected helper

## Context and Problem Statement

`card-helper profile` generates a Codex permission profile for an external agent that uses the card
commands. The profile granted read access to the whole state home. That directory holds the worker
logs and the private directory of every card helper, also of helpers for other manifests or config
directories. Only the selected helper's private directory was denied.

The profile extends `:read-only`, which permits reads of the whole file system. Removing the state
home rule would therefore change nothing. The state home needs a `deny` rule. The client still has
to read the selected helper's readiness record and responses, and both were inside the state home.
How can the profile deny the state home and keep the client working on each platform?

## Decision Drivers

* The client must reach only the selected helper's readiness, responses and request queue.
* Private files and logs that appear after the profile was generated must be denied too.
* The same layout must work with the Linux, Windows and macOS sandboxes of Codex.
* Uninstall must still find running helpers and remove the client's files with the local state.

## Considered Options

* Move readiness and responses next to the request queue and deny the state home.
* Deny the state home and grant reads on the selected helper's directory inside it.
* Deny each other directory and file in the state home.
* Put the responses in a read-only directory inside the writable request queue.

## Decision Outcome

Chosen option: "Move readiness and responses next to the request queue and deny the state home".

The request storage is already a sibling of the state home, named
`<state-directory-name>-card-requests`. Each helper now has three directories there: its queue
`<id>`, its staged requests `<id>-submissions`, and its replies `<id>-replies` with `ready.json` and
`responses`. The helper's lock, claim markers, logs and lifecycle metadata stay in the state home.

The profile denies the state home, grants writes on the queue and reads on the replies directory. It
also denies the storage of every other helper that exists in the shared directory at that time. The
shared directory itself stays readable, because denying it would hide the selected helper's files.

The installed command no longer creates the state home before a card command, because that step can
fail when the sandbox denies the directory. Profile generation fails when the installation or a wrapper is inside the state home, because the
agent could not start the card command there. The layout was not released before this change, so it
needs no migration.

### Consequences

* Good, because worker logs and all private helper files are denied, including later ones.
* Good, because no readable or writable path is beneath a denied one, so the rules do not depend on
  how a sandbox resolves such an overlap.
* Good, because worker profiles and both uninstallers already cover the shared request storage.
* Bad, because the queue and replies of a helper created after the profile was generated stay
  readable on Linux and macOS until the operator generates the profile again. They contain card text
  but no credentials. On Windows, the access rules of those directories already refuse the agent.
* Bad, because a running helper of an earlier development build must be stopped before the update.

### Confirmation

`CardHelperProfileTest` creates two helpers that share a state home and checks every rule.
`CardHelperFilesTest` checks the Windows access rules of the new directory in the Windows CI job.
`InstallerScriptTest` checks that both installers and uninstallers find a running helper through the
new readiness path, and that an installed card command does not touch the state home.

On Linux, the built client ran `card list` against a synthetic Trello API inside `codex sandbox`
0.180.0 with the generated profile, and it succeeded. Three helpers shared the state home, and one of
them started after the profile was generated. The sandbox refused reads of the worker log, the private
files of all three helpers, the storage of the helper that existed at generation, and the credentials.
It also refused to write a response and to write to another helper's queue. The queue and replies of
the later helper were readable, as described under Consequences.

No Windows or macOS sandbox run was made for this change. The Windows result is based on the Codex
0.166.0 and 0.180.0 source and on the native checks in ADR 0157, which used the same kinds of rules:
a denied directory, a separate writable queue and explicit reads on protected directories.

## Pros and Cons of the Options

### Move readiness and responses next to the request queue and deny the state home

* Good, because one `deny` rule covers present and future private files.
* Bad, because the readiness path changes in the installers and uninstallers.

### Deny the state home and grant reads on the selected helper's directory inside it

* Good, because no file moves.
* Bad, because it does not work. With Codex 0.180.0 on Linux, the client could not read
  the readiness record or a response. The Windows setup also skips a read grant beneath a denied
  directory.

### Deny each other directory and file in the state home

* Good, because no file moves.
* Bad, because logs and helpers created after the profile was generated would be readable.

### Put the responses in a read-only directory inside the writable request queue

* Good, because one directory holds everything the client uses.
* Bad, because write access to the queue includes deleting entries, so the client could try to replace
  the responses directory with its own and forge a reply.

## More Information

Revisit this decision if Codex sandboxes start to support a readable directory beneath a denied one
on every platform, or if a check on Windows or macOS shows a different result than the Linux run.
[ADR 0157](0157-connect-workflows-and-isolate-card-credentials.md) describes the card helper, its
transport and the native Windows checks.
