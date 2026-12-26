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
3. Write the record, then stop the workers.
4. Check for live workers, rename the old app out of the way, and check once more. A worker cannot
   start from an app that has been renamed, so nothing can slip in after the second check.
5. Rename the new app into place and delete the old one.
6. Start the recorded boards and delete the record.

The old app waits in `.<app directory name>.symphony-previous` beside the app directory. An existing
source checkout keeps its local files, so there only `target/quarkus-app` is swapped, with
`target/quarkus-app.symphony-previous` as its waiting place. Files of an old build elsewhere in
`target/` stay, because no command runs them.

When a step between the stop and the swap fails, the installer renames the old app back and starts
its workers again. When a later step fails, it names each board that is still stopped and the
command that starts it. An installer that was killed can do neither, so the next run puts a renamed
app back and starts the recorded boards.

### The record

`update-restart-workflows.txt` in the config directory holds one workflow path per line, in the
spelling of the connected-board manifest. It lives with the configuration because several
configurations can share an app and a state home. A board belongs in it when it has a PID file, also
when that process has died: a worker that crashed or ended with the machine was not stopped on
purpose, while `stop` deletes the PID file. The PID file name contains the workflow's file name. If
several boards share that name, the start record from ADR 0154 or the live command line decides, and
if neither does, the installer says that it cannot restart that worker.

A record that outlives its update would become wrong as soon as someone starts or stops the board
by hand. The command therefore removes a board from the record after every successful `start` or
`stop`. The installer's own stop sets `SYMPHONY_TRELLO_INSTALLER_UPDATE=stop`, which keeps the
record.

### Starting only some boards

When every connected board was running, the installer starts them through the service manager as
before. Otherwise it runs `start --workflow` for each recorded board, because the services run
`start --all`. It still installs the service for the next login. Those workers belong to the
installer's session until then, like workers that a user starts by hand.

A guided run that finds no recorded board still starts every connected board, because guided setup
announces that and exists to get boards running.

### Consequences

* Good, because a failed download, verification, or build no longer interrupts a board.
* Good, because a retry restores exactly the boards that were running.
* Good, because the time without a running worker no longer includes the download or the build.
* Bad, because the disk holds two copies of the app for a moment, and a killed installer can leave
  its temporary directory beside the app.
* Bad, because the start of a single board bypasses the service manager until the next login.
* Neutral, because workers of a configuration with another state home remain invisible to the
  installer, as before.

### Confirmation

`InstallerInterruptedUpdateTest` runs both installers against a fake command. It covers a failed
download, a failed build, a deliberately stopped board, an installer killed after the stop or during
the swap, a worker that starts after the stop or during the swap, a failure after the swap, and a
failed restart. `UpdateRestartRecordTest` and `LocalWorkerManagerTest` cover the command's part.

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
