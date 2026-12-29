---
status: accepted
date: 2026-12-29
decision-makers: [François Martin]
consulted:
  - "[GitHub PR #1755](https://github.com/martin-francois/symphony-trello/pull/1755)"
  - "[ADR 0092](0092-approvaltests-terminal-output-snapshots.md)"
informed: [Future maintainers, Contributors]
---

# Link host commands in installer snapshot tests

## Context and Problem Statement

The installer snapshot tests run the installer with a `PATH` that contains only chosen commands of the
host, so that the output does not depend on other tools the host has. The test fixture puts these
commands into a directory of its own. Until now, it wrote a proxy script for each command, which
started the first match on the host's `PATH` by its full path.

The first match can be a stand-in instead of the real command. Claude Code, for example, puts a check
named `rm` first on `PATH`. The check skips its own entry on `PATH` and starts the next `rm` it finds
there. Started by the proxy, the check did not recognize the proxy as itself, so it started the proxy
again. After 200 rounds it stopped with an error, and three snapshot tests failed although the
installer was correct.

How does the fixture expose a host command so that a stand-in for it can recognize its own entry?

## Decision Drivers

* The tests MUST pass when Claude Code's check stands in for `rm`.
* The tests MUST NOT bypass such a stand-in, because it can be a safety check.
* The installer MUST see only the chosen commands.
* The fixture MUST NOT need to know a specific stand-in.

## Considered Options

* Link each host command into the directory.
* Write a proxy script for each host command.
* Take the commands from the system directories instead of `PATH`.

## Decision Outcome

Chosen option: "Link each host command into the directory", because a stand-in can recognize a link to
itself, and the fixture needs no rule for a specific stand-in.

The directory has one entry for each command, so a stand-in finds no second one on `PATH`. Claude Code's
check handles this case: it recognizes the link as itself and then starts `/bin/rm`.

### Consequences

* Good, because the snapshot tests also pass when Claude Code runs them.
* Good, because the fixture no longer generates scripts for these commands.
* Bad, because a stand-in still fails if it does not recognize a link to itself, or if it needs a second
  entry on `PATH` and has no other way to the real command. No such stand-in is known here. Adding the
  host's other directories to `PATH` would help it, but would show the installer more than the chosen
  commands.

### Confirmation

`hostCommandThatLooksForTheRealOneOnPathRecognizesItsOwnEntry` in `InstallerScriptFixtureTest` requires
that a stand-in is started through its entry in the directory, so that it can recognize that entry. The
test does not cover how a stand-in then finds the real command.
`InstallerScriptSnapshotTest` uses the directory for the installer itself.

On 2026-12-29, with Claude Code's check first on `PATH`, three of the four tests in
`InstallerScriptSnapshotTest` failed with proxy scripts, and all four passed with links.

## Pros and Cons of the Options

### Link each host command into the directory

The fixture creates a symbolic link with the command's name. The link points to the first match on the
host's `PATH`.

* Good, because the command is started through its own `PATH` entry, which is a link to its own file.
* Good, because no shell runs between the installer and the command.
* Bad, because a command that looks for other files next to its own path would not find them.

### Write a proxy script for each host command

The fixture writes a small shell script with the command's name. The script starts the first match on
the host's `PATH` by its full path.

* Good, because the command sees its original path.
* Bad, because the proxy is a different file, so a stand-in takes it for the real command and starts it
  again.

### Take the commands from the system directories instead of `PATH`

The fixture would use the commands in fixed directories such as `/usr/bin` and ignore the host's
`PATH`.

* Good, because the tests would always run the real commands.
* Bad, because this bypasses a safety check that the host put on `PATH` on purpose.
* Bad, because the location of the commands differs between hosts.

## More Information

`writeCommandProxy` stays for tests that name a command by a fixed path such as `/bin/sed`. Such a path
does not lead to a stand-in on `PATH`.
