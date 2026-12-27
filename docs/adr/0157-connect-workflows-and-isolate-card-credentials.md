---
status: accepted
date: 2026-10-31
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #1216](https://github.com/martin-francois/symphony-trello/issues/1216)"
  - "[ADR 0134](0134-manage-board-cards-through-cli-commands-and-a-codex-skill.md)"
  - "[ADR 0151](0151-bind-trello-credentials-to-an-endpoint.md)"
informed: [Maintainers, Operators]
---

# Connect workflows and isolate card credentials

## Context and Problem Statement

Starting an arbitrary workflow currently bypasses connection registration. Card commands require
registration but read credentials in the same process as the agent's command. Codex's built-in
read-only and workspace profiles permit those credential reads. Keeping secrets out of command
output does not prevent the parent agent from reading the files itself.

The owner chose automatic connection on start, one resolver, continued card access when workers
are stopped, and an explicit unrestricted mode. A helper process must therefore own card
credentials independently of worker lifetime.

## Decision Drivers

* Preserve the six existing card commands and their policy checks while workers are stopped.
* Prevent restricted commands from reading credentials or changing connections and policies.
* Preserve status, logs, stop and disconnect when YAML or credentials are broken.
* Keep explicit `danger-full-access` available and state its limits.
* Avoid granting unrestricted lifecycle or arbitrary HTTP operations through the helper.

## Considered Options

* A shared trusted resolver and an independent card helper with a filesystem request directory.
* Forward card operations to running workers.
* An independent helper reached through Unix sockets or loopback HTTP.
* Keep in-process card execution and deny credential-file reads.
* Move all lifecycle control and worker polling into a new server.

## Decision Outcome

Use a shared trusted resolver and a separate card helper process. Trusted `start`, the installer
and the updater launch the helper; nothing restarts it after a crash. The helper handles
only the existing typed card operations on registered boards. It accepts no credential source,
endpoint, policy override, setup request or arbitrary workflow to execute. Workers retain their
existing polling and narrower current-card tools.

Use a per-installation filesystem request directory for the local transport. Its parent and the
helper's private state remain read-only or denied to restricted clients. Only the request directory
is writable. The helper takes bounded snapshots of requests without following links, validates a
closed request schema, resolves the board from its fixed trusted config directory, and publishes
bounded responses atomically. Requests have unique identifiers and are claimed once. A timeout
does not trigger an automatic retry of a write whose outcome is unknown. Temporary files, links,
oversized requests and malformed messages never become arbitrary file reads or writes by the
trusted helper. Transport access is restricted to the installation's local user. The bounded request scan retains its directory cursor between passes so ignored directories cannot
starve later requests. It closes the cursor at the end of a scan or shutdown without traversing client
subdirectories. Worker profiles
deny this directory so their narrower tools cannot acquire standalone board-wide authority.

`start --workflow` imports a validated snapshot into managed config storage and registers the
connection before launching it. Successful publication counts an import only when the board was
not already connected, using the manifest from before replacement and the selected dotenv for
reporting opt-out. Re-imports and managed-path starts preserve the counter. A workflow file that
already lies in the config directory, including a snapshot whose connection was disconnected,
registers in place; copying it to a numbered sibling left the original behind as an orphan. Original paths remain selector aliases, but only a subsequent
explicit start imports changed source contents. Connection publication, worker startup and card
execution share the connection lock, acquired before a worker's process lock. This prevents a start
from launching the old connection between its stop and replacement publication. Retargeting an
external source to an unconnected board stops and removes its previous registration. A different
file for a connected board replaces that board's workflow. The replaced file can hold edits that exist
nowhere else, for example when someone followed the 2.0.0 migration with an experimental workflow, so
the import keeps a copy beside it when the contents differ, named like the backups of
`migrate-workflows`. Refusing the import
would also protect the edits, but every deliberate change of the file would then need a `disconnect`.
Forced setup uses the same managed-path and source-alias identity for replacement and reserved-port
checks as lifecycle selection. Guided setup also excludes the selected managed snapshot from its
sibling-file port scan when the source and snapshot share a directory. Other workflow files retain
their reservations. Both setup entry points pass the selected replacement path into the workflow
generator so its final file scan applies the same exclusion. The exclusion belongs to that setup
request; standalone generation retains its ordinary sibling-file checks. It stops every replaced worker before publishing the new registry;
a shutdown failure preserves the old registration and managed snapshot.
Disconnect stops the worker before removing its connection and drains or
refuses card operations. Failure to stop preserves a recoverable connection. Recovery commands
select registered metadata without requiring valid credentials or YAML. If current port settings are
invalid, or name another port where this workflow does not answer, stop and disconnect probe the
registered stable port and retain the same process-ownership checks before signalling an untracked
worker. A foreign PID in managed tracking does not establish
that the board is stopped. Stop and disconnect also probe for an untracked worker, retaining
connection and recovery records when its identity or shutdown cannot be confirmed. An occupied
status port that times out or returns an error is unknown, so stop and disconnect refuse it.

A source already connected to one board cannot retarget another connected board until the operator
disconnects its old connection. Refusal happens before stopping either worker or publishing files.
Setup's explicit custom manifest remains authoritative for that worker. Trusted launchers carry its
path through `SYMPHONY_TRELLO_MANIFEST`; helper identity also includes a nondefault manifest so
separate registries do not share a helper. Restricted profiles deny the selected manifest.
Automatic workspace defaults are siblings of the config directory. When config is inside the
application checkout, they are siblings of that checkout instead. Source and installed setup share
this derivation so their defaults stay outside both protected directories. A numbered suffix avoids
a directory-name collision with config or app storage. Explicit workspace
overrides still pass through permission validation.

Windows helper directories use a protected owner-only DACL at creation. The Windows PowerShell helper builds a
`DirectorySecurity` with inheritance disabled and passes it to `DirectoryInfo.Create`; it never
creates a shared directory and tightens permissions afterward. It creates all missing helper
directories in one process. Existing private state still permits only its owner. Existing transport
directories preserve owner-controlled grants within their role: readiness and responses permit
read access, and requests permit message creation and deletion. No non-owner grant may change
ownership or ACLs, and no non-owner grant may write readiness or responses. This accepts the
bounded grants installed by Codex without coupling Symphony to Codex account names or generated
capability SIDs. Resetting those grants at every start would interrupt active clients; allowing
arbitrary grants would permit forged replies or private-state access. Native ACL tests cover both
accepted transport grants and rejected privileges.

Requests live in a separate installation directory beneath a sibling of the state home named
`<state-directory-name>-card-requests`. The external profile extends `:read-only` and grants
writes to one explicit agent workspace and the selected installation's request queue. The
`card-helper profile --agent-workspace PATH` option selects that workspace; its default is the
trusted terminal's current directory. Changing Codex's current directory or adding another runtime
workspace does not grant more writes. The profile preserves read-only `.git`, `.agents`, `.codex`,
and `.aws` directories in the selected workspace.

The selected workspace and the shared request-storage parent MUST be disjoint, including canonical
aliases. Alias resolution follows the nearest existing ancestor even when several trailing directories
do not yet exist; dangling aliases fail closed. Profile generation rejects overlapping layouts before emitting TOML. Extending `:workspace`
was rejected because a workspace containing runtime storage grants writes to every manifest's queue.
Enumerating other queues was rejected because a helper started later would escape that list. A
read-only parent with a writable child is not supported by the Windows elevated sandbox. Requiring
separate storage therefore gives existing and future manifests the same boundary on each platform.

The profile denies the state home and grants writes
only to that installation's request directory. Readiness and responses are in a sibling of the
request directory, which is the only other helper storage the client may read.
[ADR 0170](0170-limit-the-external-card-profile-to-the-selected-helper.md) records why they left the
state home. Restricted workers deny this request storage as well
as state, so moving the queue does not grant workers board-wide command authority. Keeping requests
under state was rejected because the Windows elevated sandbox refuses a writable descendant below
a read-only carveout. The generated profile explicitly grants read access to each protected transport
directory; inherited permissions do not cross their protected DACLs. Both uninstallers treat the
sibling request storage as local state: it is preserved by default and removed with explicit state
cleanup, even when the state home is already absent. The cleanup plan and path validation include
it so queued or staged card text does not survive `--remove-state`. It normalizes the state path
before deriving request storage and checks lexical and resolved overlaps against preserved config
and workspace roots before removal. An overlap requires the matching cleanup scope or separate
storage paths. After individual cleanup prompts, the final state-removal check protects any config
or workspaces still present. Flag-based checks alone were rejected because selecting a scope does
not authorize removal after the operator declines its confirmation. Dry runs retain the selected-scope
plan without treating their simulated removals as declined actions. Process regressions answer the
real prompts on both platforms; the PowerShell container wrapper preserves piped stdin so those
checks exercise the same confirmations on Linux.

Readiness and replies are staged in their destination directories before atomic publication.
Staging them in private state was rejected because NTFS retains that file's private ACL when it
moves into the response directory. Before executing a request, the helper creates an empty private
claim marker with exclusive creation. It publishes the reply, removes the request, then removes the
marker last. Failure retains the marker so recovery reports an uncertain outcome without replay.
Moving the caller's request into private state was rejected because NTFS retains the caller's ACL
and ownership, and an atomic move cannot cross filesystems. A new marker inherits private access
and permits request storage and state on different filesystems. Before reading, the helper moves
the caller's file into a denied submissions directory beside the request queue. That move stays
on the request filesystem and prevents replacement of the pathname with a FIFO between its type
check and open. The staged payload remains untrusted input, separate from the private claim marker;
its retained NTFS ACL never authorizes execution. Cleanup removes the staged payload before the
marker, including on recovery. Profile generation rejects request
storage below any denied or read-only launch path, including canonical aliases.
The helper is part of the application, and paths and owner names cross the shell as base64 JSON.
The native test supplies inheritable grants for other principals and checks that helper directories
contain only the owner's grant. It does not assume how Java's initial `acl:acl` attribute handles
inheritance. The Windows CI helper test step reports test classes, limits the fork to three minutes,
and prints thread dumps on failure so a blocked process does not leave the job waiting indefinitely.
Native process tests also require stopped helper logs to be deletable. A failed deletion queries
Windows Restart Manager for the owning process IDs and executable names, without reading log
contents or stopping those processes. This distinguishes a retained handle from a cleanup delay.
See [DirectoryInfo.Create](https://learn.microsoft.com/en-us/dotnet/api/system.io.directoryinfo.create?view=netframework-4.8.1)
and [SetAccessRuleProtection](https://learn.microsoft.com/en-us/dotnet/api/system.security.accesscontrol.objectsecurity.setaccessruleprotection).

Helper shutdown reads retained lifecycle metadata and verifies the process marker and main class.
It does not initialize storage or require the configuration directory to remain present. Startup
still validates config ownership and private storage before launching the helper.
The helper refreshes the modification time of its readiness record every five seconds from a
thread beside request handling, so a card operation that waits out Trello retries does not age the
record. A client treats a record older than thirty seconds as an unavailable helper before it
submits and while it waits. It withdraws its own request while that request is still in the queue,
because the helper claims a request by moving it out of the queue; a claimed request without a
reply keeps the uncertain outcome. Without this check, a helper killed without cleanup left its
record behind and every card command waited the full response timeout before reporting an unknown
outcome. Checking the helper PID from the client was rejected because a sandboxed client may not
see the host PID namespace. A separate heartbeat file was rejected because the record's
modification time needs no second file and leaves the record content unchanged for the stop
comparison below.

After confirmed termination, the manager removes that helper's readiness record while holding the
helper's process lock. It preserves a replacement generation and leaves a live helper's record
alone. Windows terminates the process without running Java shutdown hooks, so relying on the
server's shutdown cleanup left stopped helpers advertised as ready. The client then submitted a
request and waited for a response that never arrived. The trusted manager owns this cleanup;
checking the PID in the restricted client would break callers whose PID namespace hides the host
helper. A unit test models termination without shutdown hooks, and the native process test checks
the subsequent CLI failure. The earlier Linux-only run did not exercise Windows termination.
Native Windows still retained log handles and the helper process lock after Java's stop returned.
Restart Manager found no owner by the time its diagnostic ran. The Windows platform now waits on
the kernel process objects for the helper and its previously observed descendants after the Java
stop succeeds. Java retains responsibility for signalling processes and its PID-reuse checks.
The native wait has synchronization access only and never signals a process. It shares one bounded
timeout across the observed process IDs, reports failure when inspection fails, and permits an
already removed process object. A reused PID causes only a bounded wait, never a signal.
This follows the documented synchronization requirement for asynchronous
[TerminateProcess](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-terminateprocess).
Waiting for the process object replaces a fixed cleanup delay and lets readiness cleanup acquire
the released helper lock before reporting success. The native process tests remain the regression
for immediate readiness removal and log deletion.

Windows process identification queries the native command line through CIM and parses it with
`CommandLineToArgvW`. Both worker and helper ownership checks use those argument boundaries;
missing or failed inspection never authorizes signalling a process. JDK process information alone
does not supply arguments on Windows. When the arguments of a live recorded PID cannot be inspected,
the helper's process lock decides. The helper takes this lock before it publishes readiness, and the
operating system releases it when the helper ends. A free lock therefore proves that the record is
stale, for example because another user's process reused the PID. Start then replaces the record, and
stop and status report a stopped helper. Start and stop delete such a record while they hold the lock,
so start cannot mistake it for the readiness of the helper it launches. A held lock proves that a
helper is still running. Start then reports it as already running, status reports it as running, and
stop fails without signalling, because shutdown must not report success and authorize an installer
update while the old helper runs. Failing all three commands regardless of the lock was rejected
because a reused PID then blocked them until someone deleted the record by hand. Treating every
uninspectable PID as stale was rejected because one failed Windows process query would make stop
report a live helper as stopped. Worker ownership checks also distinguish
unavailable inspection from a known foreign process. A live worker with unavailable arguments
fails lifecycle operations and retains its PID record and connection for recovery.

Uninstall identifies the helper through its recorded PID, installation marker, main class and
config argument before signalling it with native process tools. The recorded state and config paths
must name the same directories as the selected ones; both uninstallers normalize the paths and then
resolve links before comparing them, because the helper records normalized paths while an operator may
select another spelling. Comparing the exact text skipped such a live helper silently. The order
matters: Java resolves `..` in the text of a path, so `link/../config` is the directory beside the
link. Resolving the link first selects a directory beside its target, which can belong to another
configuration. A live PID with unavailable command inspection stops
uninstall before file removal, preserving the installation for recovery. It does not require the app or Java
to remain usable. Each initialized helper retains private lifecycle metadata identifying its config
and manifest. Updates enumerate those identities, stop every helper for the selected config before
replacing code, and restart them afterwards. Helpers for another config directory remain running.

One config directory has one helper per manifest and state home, however an operator spells the
directory. The identity comes from the real path of the config directory, and from the real path of a
nondefault manifest's directory plus the manifest's name. Every spelling therefore reaches the same
process lock and request storage, also when two first starts run at once. A link that points elsewhere
selects the other configuration's helper without any stored state. The helper is started with the
real paths, so it keeps serving its own configuration after such a change. The config directory is
resolved once and a manifest inside it is derived from the result, so a link that changes meanwhile
cannot combine two configurations. If the end of a path is missing or unreadable, its nearest
resolvable ancestor is resolved and the rest is kept, so a removed config directory keeps its helper
stoppable. Lifecycle commands for all manifests compare what the recorded and the selected directory
lead to now.

Two other designs were rejected. An identity from the path's text gave one configuration two helpers.
Text identities with markers that led each spelling to the first registered helper sent clients to the
wrong configuration after a link changed, and two first starts through different spellings took
different locks.

A restricted client may be unable to resolve a config directory that its sandbox denies. When the
selected config directory differs from its real path, the generated external profile therefore sets
`SYMPHONY_TRELLO_CONFIG_DIR` and `SYMPHONY_TRELLO_STATE_HOME` for the client's commands, and
`SYMPHONY_TRELLO_MANIFEST` for a nondefault manifest under a link. The default manifest is not named,
because the variable would also apply to other config directories. Restricted worker sessions need no
such values, because their profile denies the helper's request storage. These limits remain:

* A client that cannot resolve a link must use the real path if it passes `--config-dir` itself.
* After changing a config link, generate the profile again. Until then the client keeps using the
  previous configuration's helper, which is the only one its profile permits.
* Changing a config link does not stop the previous configuration's helper. Stop it first, or select
  the previous directory by its real path. Updates and uninstall handle only the selected one.
* A link whose target was removed no longer selects that configuration's helper. Its text is not
  followed, because it can name an unrelated directory. Stop the helper with `card-helper stop --all`,
  the removed directory's real path as `--config-dir`, and the installation's `--state-home`.
* A config directory that is moved and replaced by a link gets the identity of its new real path. While
  the helper of the previous path runs, a start is refused and names `card-helper stop --all`, which
  stops both. Reusing that helper was rejected, because clients look for it under the new identity. A
  link created only after a second helper was started at the new path is reported at the next start.
Retained helper metadata does not establish that the old launcher exists. Reinstallation with a
missing launcher proceeds when no recorded helper PID is running. If a recorded PID remains live,
the installer refuses replacement and asks the operator to restore the launcher or verify and stop
that process. It does not signal a process whose ownership it cannot establish.
The Windows launcher passes environment values through the process environment, keeping expanded
Java classpaths out of its encoded PowerShell command and below the native command-line limit.
It uses `ProcessCommandRunner` to capture launcher output in a file and wait up to ten seconds
for PowerShell to exit. Reading the launcher pipe to EOF blocked the native Windows helper test
inside `readAllBytes` while the detached helper stayed alive. File capture removes that pipe
dependency and reuses the existing timeout and interruption cleanup. A separate asynchronous pipe
reader would add another thread and cleanup path without improving the launcher contract.
`CardHelperProcessTest` exercises the real detached helper on native Windows and caught this failure.
Both the launcher and process-argument query disable PowerShell progress before loading modules.
Native Windows emitted module-preparation progress as CLIXML alongside the PID, and the strict PID
parser rejected it. The query also requires clean JSON. Suppressing progress at its source preserves
strict parsing and keeps command errors visible; it avoids stripping arbitrary output in Java.
For source launchers such as Maven `exec:java`, the helper uses its defining URL classloader's
application entries. Ordinary JVM launches use their process classpath, resolved against the caller's working directory
before the helper changes to the selected application directory. Maven's bootstrap classpath
does not contain the helper or its dependencies and cannot launch it independently.

Trusted setup holds the connection transaction while changing workflow policy and registration.
Its nested lifecycle calls reuse the same thread's lock; other threads and processes still wait.
Interactive setup therefore delays card operations until it finishes or exits. This avoids exposing
a partially edited policy or publishing a stale manifest after a concurrent disconnect.

Restricted worker turns select a protected named Codex permission profile on both thread and turn
requests. They do not send legacy sandbox fields that override that profile. Protected paths
include config and the actual credential sources of every board in the manifest, including custom
files and environment references. One shared helper resolves those sources for worker and external
profiles. The worker resolves them at start and again from the current manifest before it starts
agent sessions, so a board connected while the worker runs is denied to later sessions without a
restart or a manifest watcher. All sessions of one poll tick share one resolution, made when the
first card is ready to dispatch. A board connected during that tick is denied from the next one.
Resolving again for every card was rejected: it repeated the same file reads, and one unresolvable
board logged the same failure for every waiting card on every tick. A retry or usage-limit probe
that fires between ticks resolves the boards itself, because reusing the last tick's result could
miss a board connected a whole poll interval earlier. When a board cannot be resolved, start fails,
and a running worker refuses new sessions until a later resolution succeeds; sessions already
running keep the profile they started with, and the failure names the unresolvable board and its
workflow path so the operator can repair or disconnect it from a trusted terminal. The worker logs
that failure once until the next tick. A blocked retry goes back to the queue with the same attempt
number, because no session used the attempt, and waits that attempt's backoff again. Its status
entry carries a fixed reason instead of the failure, which names another board's files. Only the
setup exception that reports an unresolvable board blocks dispatch this way; any other exception is
a defect and is logged with its stack trace. A workflow reload resolves the worker's own board only,
so an unresolvable board neither blocks the reload nor is resolved twice in one tick. Resolving only
on workflow reload was rejected because the reload watcher sees only the worker's own workflow file and
a reload failure keeps the last valid configuration. Watching the manifest was rejected because a per-tick read of
a few small files gives the same guarantee with no second watcher or reload path. Protecting only
the selected board was rejected
because the worker's Codex child could still read another board's dotenv file or `file:` secret
outside the config directory and inherit that board's custom credential variables.
Child environments, including hooks, remove credential values and their source variables.
[ADR 0172](0172-match-connected-board-credentials-by-value.md) describes how variables that copy a
credential under another name are found. A hook can run long after its configuration was resolved:
`after_run` at the end of a session and `before_remove` during a later cleanup. The hook runner
therefore resolves the connected boards again for each hook run and adds their sources to those the
configuration already holds. Unlike a session start, it does not fail closed. Hooks are
operator-trusted code outside the sandbox, so removing the variables is defence in depth, and a
refused `before_remove` would leave workspaces behind because of an unrelated board. The worker logs
the board it could not resolve and runs the hook without that board's current sources. Refreshing
only the orchestrator's stored configuration was rejected because sessions and pending removals keep
the configuration they started with. The
Codex launch uses `bash -c` rather than a login shell: a login shell sources profile files that can
export the removed variables again before `codex` starts, and `BASH_ENV` and `ENV` are removed for
the same reason. Installed launchers do not need profile files to find `codex`; the wrapper, the
user systemd unit and the LaunchAgent carry the command directory and the managed Codex install on
`PATH`. The
installation and installed wrapper directories are read-only to restricted workers and external
agents. Both profiles resolve launch paths from trusted launcher environment and matching installer
context, including canonical directory aliases and wrapper symlink targets. Protecting the whole
wrapper directory prevents replacement and creation of sibling launchers, but also prevents these
sessions from installing unrelated executables into that directory. Hooks and custom launchers remain trusted operator
code; dependencies outside the installation require operator protection. An external agent needs
an equivalent operator-configured profile; a child CLI cannot confine its parent.

These rules make a session slower to start. With a denied path, Codex 0.180.0 checks files in about
46 short sandboxed processes before it answers `thread/start`. On a busy machine that took 4 to 5
seconds instead of 0.1, so sessions ran into the default `codex.read_timeout_ms` of 5 seconds, and
several attempts in a row failed the same way. That request therefore waits at least 60 seconds in a
sandboxed session. Raising the default was rejected: setup writes the value into every workflow, so
existing workflows would keep 5 seconds, and the other requests would report a hanging app-server
later. Reconsider the minimum when Codex checks protected paths without starting processes.

A protected path can be a link, be below one, or lead through several. On Linux both profiles write
deny and read-only rules only for the real path. Codex 0.180.0 cannot start its sandbox with a deny
rule whose path contains a link, and it does not need that rule: the kernel resolves every spelling to
the protected file, so the rule for the real path also refuses reads through the links. macOS and
Windows keep the rules for both spellings, because this was verified only on Linux. Writable workspace
roots keep both spellings everywhere, which Codex accepts. Overlap checks compare both spellings on
every platform.

A link that the agent can replace is refused before the session or profile exists, because the next
session would protect whatever the agent made it point to. For workers this covers every link on the
way to a protected path that is in a writable root, or in `/tmp` or the user's temporary directory
unless the sandbox policy excludes them. A link inside a protected directory is accepted, because the
sandbox keeps that directory unchanged. The external profile applies the same rule to its workspace.
On Linux it also refuses a workspace whose `.git`, `.agents`, `.codex` or `.aws` is a link, which Codex
cannot protect there. Protecting only the target was rejected, because the agent could then choose what
the next session protects.

A missing credential file is protected under the name it will get below its nearest existing ancestor.
On Linux Codex applies rules when it starts a command, so a file created outside the agent's writable
directories while a command runs is protected from the next command on. A link without a usable target
stops the session or profile generation, because its real path is unknown. Rules hold the real paths
from the time they were generated: changing a link takes effect with the next worker session, and an
external profile has to be generated again.

Rules name paths, so two ways around them remain. A hard link to a credential file that existed before
the session keeps the file readable, and in a writable directory also changeable, under the other name.
The agent cannot create such a link itself. Refusing files with several hard links was rejected, because
backup tools create them. A protected directory that someone outside the sandbox renames while a session
runs stays readable under its new name until the next session. Keep hard links to credential files out of
agent workspaces.

Explicit `danger-full-access` remains supported. It permits credential reads and config writes,
so the restricted-mode protections do not apply. A protected copy cannot remove a secret already
disclosed through the user's original file or environment. Unsupported restricted policies fail
before agent execution instead of silently falling back to unrestricted access.

### Consequences

* Good, because card access survives worker shutdown without exposing Trello credentials.
* Good, because the request directory needs no additional network access or platform socket bridge.
* Good, because registration, endpoint binding and card policy have one trusted implementation.
* Bad, because installations must start and maintain one additional process.
* Bad, because filesystem transport needs bounded frames, stale-request cleanup and explicit
  uncertain-write outcomes.
* Bad, because moving workflow execution into managed copies changes source-file reload behavior.

### Confirmation

Linux preflight with Codex 0.166.0 completed real model turns. Built-in read-only and workspace
profiles allowed synthetic config reads and refused writes. A named exact-path deny refused both,
including reads through a symlink and `/proc/self/root`. Unrestricted mode allowed both. App-server
thread and turn `permissions` preserved the deny without legacy policy fields.

The built helper completed `card list` against a synthetic Trello API during a real Codex turn
using the CLI-generated profile, with no worker running. Credential reads, config and runtime
writes, response forgery and reads of the helper environment were denied. A built worker turn
refused custom file and dotenv credentials, source workflow and helper state; inherited custom
credential variables and aliases were absent, while workspace writes succeeded. Installation writes
were denied. An explicit full-access worker turn allowed the same file reads and config and launcher
writes; credential variables still stayed out of its inherited environment. These Linux
checks do not establish native Windows or macOS behavior.

Native Windows 11 Pro checks with Codex 0.166.0 completed restricted and explicit full-access
worker turns against the actual runtime resolver. Restricted turns denied credential and request
storage reads, protected writes, wrapper aliases, replacement and deletion; workspace writes
succeeded. Full access allowed the same filesystem operations while credential variables remained
absent. An external helper model turn completed card listing through the generated profile with
no worker running, denied credential reads and response forgery, and denied helper-process memory
access. The helper stopped and restarted with the sandbox-installed transport ACLs. Direct elevated
sandbox probes verified that a second manifest created after profile generation stayed unwritable,
even when Codex changed its runtime working directory to that queue. A completed external model
turn with `--add-dir` pointing at the second queue preserved the same restriction and completed
`card list`. Overlapping workspace/request-storage layouts are now rejected, including aliases
through ancestors of directories not yet created. These synthetic
Windows checks do not establish native macOS behavior or live Trello acceptance.

Implementation verification must cover stopped-worker card operations; all six operation policies;
unregistered board, path and policy injection; malformed, linked and oversized requests; uncertain
writes; helper restart; disconnect races; original-file snapshots; credential-source protection;
and explicit unrestricted mode. Real restricted turns must exercise the built CLI and helper.
Native Windows and macOS claims require native evidence. Until those checks pass, this ADR records
the accepted design rather than a completed implementation.

## Pros and Cons of the Options

### Shared resolver and filesystem card helper

A trusted process reads typed requests from a dedicated local directory and returns card results.
It loads credentials and policy itself from protected registered configuration.

* Good, because it works independently of workers and does not require network permission.
* Bad, because safe file publication, request claiming and cleanup need dedicated tests.

### Existing workers

The CLI sends card operations to an already-running board worker.

* Good, because it reuses a credential-owning process.
* Bad, because stopping that worker removes restricted external-agent card access. The owner chose
  to preserve that access.

### Socket or loopback helper

A separate process serves typed card operations over local IPC or authenticated HTTP.

* Good, because established request-response transports handle framing and connection lifetime.
* Bad, because Linux Codex preflight refused direct socket connections under the restricted
  profile. Its documented Unix-socket proxy is macOS-only. Granting a socket path filesystem write
  access caused sandbox startup to fail. Loopback networking would require a separate permission
  and server-authentication design.

### In-process CLI with credential deny rules

Keep card execution in the CLI and block its credential files in the agent sandbox.

* Good, because it adds no helper process.
* Bad, because the built CLI preflight then fails with missing credentials before making any
  Trello request. The same process cannot both read and be denied those files.

### Broad control server

A new server owns setup, lifecycle administration, polling and card operations.

* Good, because all state transitions live in one process.
* Bad, because it gives the transport more authority and moves working lifecycle code unnecessarily.

## More Information

The compatibility decision is breaking for 2.0.0. Operators re-run trusted start to connect existing
source workflows, use managed paths or source aliases for selection, and restart explicitly to
import source edits. Existing connections remain registered. Restricted external sessions use the
generated permission profile and require the helper to be running; the helper remains independent
of board-worker status. The migration does not weaken endpoint binding from ADR 0151.

References: [Codex permission profiles](https://learn.chatgpt.com/docs/permissions) and
[Codex network proxy platform notes](https://github.com/openai/codex/blob/main/codex-rs/network-proxy/README.md#platform-notes).
