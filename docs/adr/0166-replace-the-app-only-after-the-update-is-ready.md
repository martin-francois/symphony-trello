---
status: accepted
date: 2026-12-26
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #1505](https://github.com/martin-francois/symphony-trello/issues/1505)"
  - "[GitHub issue #1085](https://github.com/martin-francois/symphony-trello/issues/1085)"
  - "[ADR 0152](0152-detect-source-checkout-collisions-with-a-git-dry-run.md)"
  - "[ADR 0154](0154-record-start-attempts-in-the-state-home.md)"
  - "[ADR 0164](0164-bound-the-managed-state-home-migration.md)"
  - "[ADR 0171](0171-report-a-card-helper-start-failure-separately.md)"
informed: [Future maintainers, Contributors]
---

# Replace the app only after the update is ready

## Context and Problem Statement

`install.sh` and `install.ps1` stopped the managed workers first and then downloaded the release or
built the source checkout. A failed download or build left every board stopped. The stop also
removed the PID files, which were the only evidence that a worker had been running, so a successful
unattended retry reported success and left the board stopped. Ownership of live workers was checked
before the download, so a worker that started during a long download escaped the check and kept
running while its app was replaced. After the update, `start --all` also started boards that someone
had stopped on purpose.

How can an update survive an interruption at any point without losing which workers it has to start
again?

## Decision Drivers

* Workers stop only when nothing slow or likely to fail is left to do.
* A rerun after any interruption, including a killed installer, restarts what was running.
* Boards that were stopped on purpose and workers of other configurations stay as they are.
* Bash and PowerShell follow the same order and share one record format.
* Older installed commands, which know nothing about this, still work during the update.
* Installers delete and restore only what an installer created.

## Considered Options

* Prepare the new app next to the old one, record the running boards, then swap by renaming.
* Keep the order, and restart the workers when a later step fails.
* Keep the PID files after the stop and read them on the next run.

## Decision Outcome

Chosen option: prepare the new app next to the old one, record the running boards, then swap by
renaming. Both installers work in this order:

1. Download, verify, and unpack the release, or clone and build the checked commit, in a temporary
   directory beside the app. A failure here touches neither the app nor a worker.
2. Check the state roots and worker ownership again.
3. Write the record, stop the card helper, then stop the workers.
4. Check for live workers, rename the old app out of the way, and check once more. The second check
   finds a worker that started before the rename. Both checks read PID files, so they miss a worker
   whose `start` command has created the process but not yet written its PID file. That takes
   milliseconds, and closing it would need a lock that older commands do not know.
5. Rename the new app into place and delete the old one.
6. Start the card helper and the recorded boards, then delete the record.

The old app waits in `.<app directory name>.symphony-previous` beside the app directory. An existing
source checkout keeps its local files, so there only `target/quarkus-app` is swapped, with
`target/quarkus-app.symphony-previous` as its waiting place. Files of an old build elsewhere in
`target/` stay, because no command runs them.

As before this decision, an update replaces the whole directory of an app that the installer created,
including files that someone added to it. That also applies when a release archive replaces a source
checkout that the installer made. On Linux, `install.sh` refuses an update when something is mounted
at or below the app, because deleting the old app would reach into the mount.

When a step between the stop and the swap fails, the installer renames the old app back and starts
the workers and the card helper that this run stopped, through the old command. When a later step
fails, it names each board that is still stopped, the card helper if it is stopped, and the commands
that start them. An installer that was killed can do neither, so the next run puts a renamed app back
and starts the recorded boards.

A run never starts boards on the way out that only an earlier run stopped. After a failed workflow
migration, the installed app is already the new version, and a rerun that fails early cannot tell it
from the version whose workers were running. Those boards stay in the record, and the installer
prints their commands until an update succeeds.

### The card helper

The helper stops right before the workers and comes back after them in a rollback, so a helper that
fails keeps no board stopped. It needs no record of its own: every initialized helper is registered
in `card-helper` in the state home, and `card-helper start --all` starts all of them, also in a
rerun after a kill. That directory can outlast a return to version 1.2.0, which does not have the
command. The installer therefore asks the installed command for `card-helper --help` first and looks
for that command in the answer, because version 1.2.0 answers with its general help and status 0. A
`start` that exits with 3 has started its worker (ADR 0171), so the installer counts that board as
started.

### One installer at a time

Two installers for the same app would delete each other's staging and set-aside directories. An
installer therefore takes a lock beside the app before it recovers, stages, or replaces anything, and
a second one stops with a message. In PowerShell the lock is a file opened without sharing, which the
system closes with the process. macOS has no `flock`, so in Bash it is a symbolic link whose target
is the PID and the start time of its owner. Creating a link is atomic, and the next installer takes
over a link whose owner is gone. If the directory beside the app accepts no new entries, the lock
goes into the checkout's `target` directory.

The lock and the set-aside directory get their names from the resolved prefix, so another spelling,
for example with a trailing separator, finds the same ones.

The set-aside directory carries the installer's marker file, and the installer refuses a directory
without it instead of restoring or deleting it. The new app gets its marker before the rename that
publishes it. A later run therefore deletes a set-aside app only when the app path holds a marked
app. When another program's directory is there, the run keeps both and names the one to move away.

Staging can take minutes, so the installer checks the app path again before it stops a worker and
right before the swap. A directory that appeared there during a new installation, or that lost its
marker during an update, gets no marker and is not touched. The build output of an existing source
checkout is the exception, because it has no marker before its first update. Whether the app is such
a checkout is decided once, before the build, when the checks for a checkout run. Each rename
requires that the new name is free, also when a directory appeared there during the download.
Staging directories have unique names. Before the installer deletes a set-aside app, it moves it to
a unique name as well. A deletion that stops halfway can remove the marker first, but the rest then
blocks no later run.

### Which workers stop

The installer stops only the workers whose PID files it has read for the record. A worker that
someone starts later, for example while the card helper stops, keeps running, and the check before the
swap ends the update. Older commands cannot stop a selection of boards. Without connected boards,
though, every version stops exactly the workers whose PID files it finds. The installer therefore
gives the command an empty config directory and a temporary state home with copies of those files,
and deletes the originals after the stop.

A manifest that `SYMPHONY_TRELLO_MANIFEST` selects for the installed command also decides in the
installer which workers belong to this configuration and which boards to start again.

### The record

`update-restart-workflows.txt` in the config directory holds one workflow path per line, in the
spelling of the connected-board manifest. It lives with the configuration because several
configurations can share an app and a state home. A board belongs in it when it has a PID file, also
when that process has died: a worker that crashed or ended with the machine was not stopped on
purpose, while `stop` deletes the PID file. The start record from ADR 0154 names the workflow of a
PID file. The installers read only its first field, so they accept a record with an env file path
and an older one without it. Workers of older versions have no record. For them the workflow's file
name in the PID file name decides, then the live command line, and if several boards still match,
the installer says that it cannot restart that worker.

A record that outlives its update would become wrong as soon as someone starts or stops the board by
hand. The command therefore removes a board from the record after every successful `start` or
`stop`. The installer's own stop uses an empty config directory, so it does not touch the record.
The first start after an update from version 1.x can import a connected workflow from outside the
config directory, after which the manifest names only the managed copy. The command adds that copy to
the record before it changes the manifest and removes both paths once the worker runs, so a failed
or killed start keeps the board in the record.
The systemd service sets `SYMPHONY_TRELLO_INSTALLER_UPDATE=stop` in `ExecStop`, which keeps the
record, because `systemctl restart` runs that command during an update. A stop of the whole service,
for example at shutdown, is no decision about a single board either.

The PID in a PID file can belong to another program by the time of the update. The installer then
treats the worker as ended: it restarts the board and never stops that program. On Windows it
recognizes such a program by its command line, or by its name when Windows hides the command line.
When neither helps, or when the process is a worker of another app, the update stops with an error.

Several manifests can share a config directory and thereby the record. An entry that the selected
manifest does not contain stays in the record, because an interrupted update of another manifest
still owes that board a restart. The installer cannot tell it from a board that was disconnected
after the interruption, so such an entry stays too. It starts nothing, and `start` or `stop` removes
it once the board is connected again.

The installer refuses a directory or a link at the record's path before it stops anything.

### Starting only some boards

When every connected board was running, the installer starts them all: through the systemd service
on Linux, which waits for the result, and with a direct `start --all` on Windows and macOS. On macOS
`launchctl bootstrap` returned before the workers had started, so the installer deleted the record
although a start could still fail. It therefore only sets the LaunchAgent up for the next login.
When a board was stopped, the installer runs `start --workflow` for each recorded board, because the
services run `start --all`. It still installs the service for the next login. Those workers belong to the
installer's session until then, like workers that a user starts by hand.

A guided run that finds no recorded board still starts every connected board, because guided setup
announces that and exists to get boards running.

### Consequences

* Good, because a failed download, verification, or build no longer interrupts a board.
* Good, because a retry restores exactly the boards that were running.
* Good, because the time without a running worker no longer includes the download or the build.
* Bad, because the disk holds two copies of the app for a moment, and a killed installer can leave
  its temporary directory beside the app.
* Bad, because a killed installer that had stopped only the card helper leaves no trace of that stop.
  A rerun that succeeds starts the helper, but one that fails early does not mention it.
* Bad, because the start of a single board bypasses the service manager until the next login.
* Bad, because the installer no longer stops a running worker whose PID file is missing. Only newer
  commands find such a worker, by asking the port of its board.
* Neutral, because workers of a configuration with another state home remain invisible to the
  installer, as before.

### Confirmation

`InstallerInterruptedUpdateTest` runs both installers against a fake command. It covers a failed
download, a failed build, a deliberately stopped board, an installer killed after the stop or during
the swap, a worker that starts during the stop, after it or during the swap, failures after the
swap, a failed restart, a card helper that does not come back, an old command without a card helper,
a selected manifest, boards of another manifest, both formats of the start record, a second
installer, other spellings of the prefix, a deletion that stops halfway, a mount below the app, and
paths that the installer did not create, also when they appear late or take the place of an
interrupted update. `InstallerScriptLifecycleTest` covers live workers and reused PIDs on Windows.
`UpdateRestartRecordTest` and `LocalWorkerManagerTest` cover the command's part.

## Pros and Cons of the Options

### Prepare, record, then swap

* Good, because the steps that fail most often happen while the workers still run.
* Good, because every state an interruption can leave is recognizable by the next run.
* Bad, because the swap and the record add state that both installers must clean up.

### Keep the order and restart after a failure

An exit handler would start the workers again when the download or build fails.

* Good, because the change is small.
* Bad, because a killed installer runs no exit handler and leaves the boards stopped.
* Bad, because boards stand still during every download and build.

### Keep the PID files after the stop

The installer would copy the PID files back after the stop, so a retry finds them.

* Good, because it needs no new file format.
* Bad, because `status`, `start`, and `stop` treat a PID file as a worker, and the number can belong
  to another process by the time of the retry.

## More Information

SPEC sections 17.7 and 19.4 hold the resulting contract. This decision refines the worker restart in
ADR 0164, which described `start --all` after each update. The collision preflight in ADR 0152 stays,
because it still refuses such an update before the build.
