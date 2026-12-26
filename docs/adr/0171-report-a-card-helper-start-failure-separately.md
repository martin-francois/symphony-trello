---
status: accepted
date: 2026-12-26
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #1314](https://github.com/martin-francois/symphony-trello/issues/1314)"
  - "[ADR 0157](0157-connect-workflows-and-isolate-card-credentials.md)"
informed: [Maintainers, Operators]
---

# Report a card helper start failure separately from the workers

## Context and Problem Statement

`start` launches the selected workers and then the card helper. When only the helper missed its
readiness window, `start` printed the helper's error and exited with status 2, the same status as for
a failed worker. The result read as if nothing had started, although every worker was running.

The installed systemd user unit made this worse. It runs `start --all` as a `oneshot` service. When
that command fails, systemd marks the unit as failed and kills every process in its control group,
which includes the workers that had just started. `Restart=on-failure` then repeats the cycle. A
probe with a transient user unit confirmed this: a detached child process was killed after exit
status 3, and it survived when the unit listed 3 in `SuccessExitStatus`.

How should `start` report that the workers run but the card helper does not?

## Decision Drivers

* Workers and the helper are independent, so a failure of one must not stop or hide the other.
* A script must be able to tell "a worker failed" from "only the card helper is missing".
* The operator needs a next step that does not restart running workers.

## Considered Options

* Start the workers first and report a helper failure separately, with its own code and exit status.
* Start the helper before the workers.
* Report a helper failure as a warning and exit with status 0.

## Decision Outcome

Chosen option: "Start the workers first and report a helper failure separately, with its own code and
exit status."

* The order stays: workers first, then the helper. A worker failure still fails with status 2 and
  its own code, and the helper is not started.
* A helper failure after the workers started prints
  `setup_failed code=setup_card_helper_start_failed`, says that the workers are running, names the
  cause, and names `symphony-trello card-helper start` as the next step. `start` exits with status 3.
* Exit status 3 has only this meaning. `card-helper start` itself keeps status 2, because it has no
  worker result to separate.
* Both installers keep this result. When a direct `start --all` exits with status 3, they exit with
  status 3, say that the workers were started, and name `card-helper start` as the next step.
* An update restarts initialized helpers before the workers. If that fails and workers wait for their
  restart, the update starts the workers first and then tries the helpers again. Only a second failure
  is reported, with status 3 and `card-helper start --all` as the next step, because it also covers
  helpers of custom manifests. The second try is needed because `start --all` may have started the
  selected manifest's helper. An update without workers to restart fails as before.
* The systemd unit that `install.sh` writes sets `SuccessExitStatus=3`, so the unit stays active and
  the workers keep running. launchd and Windows Task Scheduler do not stop the workers because of an
  exit status, so they need no change.

### Consequences

* Good, because polling and dispatch continue when only card access is broken.
* Good, because a script can treat status 3 as "retry the helper" without touching the workers.
* Bad, because systemd reports the unit as active while the helper is missing. The unit's journal
  holds the error, and every card command names the helper as unavailable.
* Bad, because systemd does not retry a failed helper. It did so before only by killing and
  restarting the workers.

### Confirmation

`LocalWorkerManagerTest` checks that a helper failure leaves the started workers running and carries
its own code. `InstallerScriptTest` checks both installers with a launcher that returns each combination
of helper and worker results. `TrelloBoardSetupMainTest` checks the exit statuses 3 and 2 and the next step.
`InstallerScriptLifecycleTest` checks `SuccessExitStatus=3` in the installed unit.

## Pros and Cons of the Options

### Start the workers first and report a helper failure separately, with its own code and exit status

`start` finishes the worker starts, then tries the helper and turns its failure into a separate
error with status 3.

* Good, because the output matches what is running.
* Bad, because a caller that only compares with zero still sees a failure and has to read the message.

### Start the helper before the workers

`start` launches the helper first and stops with an error when it does not become ready.

* Good, because an error then truly means that nothing started.
* Bad, because a broken helper would keep healthy boards from being polled, although no worker needs
  the helper. This turns two independent processes into a dependency.

### Report a helper failure as a warning and exit with status 0

`start` prints a warning and succeeds as soon as the workers run.

* Good, because service managers need no special case.
* Bad, because a script cannot see that card access is missing without parsing the output.

## More Information

[systemd.service](https://www.freedesktop.org/software/systemd/man/latest/systemd.service.html)
documents `SuccessExitStatus`, and
[systemd.kill](https://www.freedesktop.org/software/systemd/man/latest/systemd.kill.html) documents
that the default `KillMode` stops the whole control group.
