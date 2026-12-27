---
status: accepted
date: 2026-10-04
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #566](https://github.com/martin-francois/symphony-trello/issues/566)"
  - "[GitHub issue #567](https://github.com/martin-francois/symphony-trello/issues/567)"
  - "[GitHub issue #545](https://github.com/martin-francois/symphony-trello/issues/545)"
  - "[GitHub issue #1066](https://github.com/martin-francois/symphony-trello/issues/1066)"
  - "[SPEC.md](../../SPEC.md)"
informed: [Future maintainers, Contributors, Operators]
---

# Migrate Generated Workflow Bodies With Recorded Provenance

## Context and Problem Statement

Setup writes a `WORKFLOW.md` whose body is a long generated prompt. New Symphony versions change
that prompt to add fixes and support new features, for example the repository selection rules from
[GitHub issue #545](https://github.com/martin-francois/symphony-trello/issues/545). Existing users
keep the old body unless they recreate the workflow or compare and copy text by hand. A supported
downgrade has the opposite problem: the workflow may describe features the older version does not
have.

[GitHub issue #566](https://github.com/martin-francois/symphony-trello/issues/566) asks for a
version-aware migration of the body only, with exact matching instead of a merge, explicit
confirmation, backups, and a permanent compatibility contract in `SPEC.md` and an ADR. The issue
leaves three choices to this ADR: how the source generated body and its version are represented,
how long that data is kept, and how workflows without that data are treated.

The generated body is not a fixed text per version. It depends on generation inputs: the active,
terminal, in-progress, review, blocked, and merging list names, and whether GitHub is enabled. The
metadata does not record all of them; the review and merging lists only appear indirectly. A later
version therefore cannot reproduce an older body from the version number alone.

## Decision Drivers

* Never change user content without an exact, unique match and an explicit confirmation.
* Work for updates and for downgrades within the same major version, in both directions.
* Keep the product decision in Java so `install.sh` and `install.ps1` cannot classify differently.
* Keep the mechanism general: later template changes, such as the open pull requests that edit
  the generated prompt, must not need migration code of their own.
* Do not keep copies of old generators or fingerprints of old templates in the code base.
* Keep the prompt that Codex receives free of bookkeeping text.
* Let an older version read the stored data during a supported downgrade.
* Leave a clean extension point for the optional Codex review in
  [GitHub issue #567](https://github.com/martin-francois/symphony-trello/issues/567).

## Considered Options

* Record the exact generated body, its version, and its inputs in a store beside the manifest.
* Ship historical templates or body fingerprints with every release.
* Add a version marker or body hash to the workflow front matter.
* Wrap the generated block in marker comments inside the body.
* Add provenance fields to `connected-boards.json`.
* Write a provenance file next to every workflow.
* Merge old and new bodies with a general three-way merge.

## Decision Outcome

Chosen option: "Record the exact generated body, its version, and its inputs in a store beside the
manifest", because it is the only option that gives every version the exact source text and the
inputs to render its own target text, without old generator code and without touching the
workflow file.

Representation. Setup writes `generated-workflows.json` next to the connected-board manifest. It
holds one record per workflow path with the Symphony version, the generation inputs, and the exact
body text. Readers ignore unknown fields, so an older version can read records from a newer one.
New input fields must have defaults that render the older body. Writers preserve unknown fields
in untouched records and at the top level. Rebuilding every record from typed Java objects would
discard newer inputs during a downgrade and separate a stored body from the inputs that made it.
File roles. A connected-board manifest cannot share the provenance store path. This covers
normalized paths, symbolic-link aliases whose target may not exist yet, and existing hard links.
Setup rejects that configuration before requests, worker changes, or file writes. The earlier
warning-only collision handling let setup succeed without provenance and let migration add
provenance fields to the manifest later
([GitHub issue #1066](https://github.com/martin-francois/symphony-trello/issues/1066)). Genuine late
provenance I/O failures still warn without undoing completed setup. Resolve existing directory
symlinks before interpreting parent traversal in a missing target; lexical normalization first
would compare a different path from the one the filesystem writes.

A missing file keeps its requested spelling even on a case-insensitive Unix volume
([#1187](https://github.com/martin-francois/symphony-trello/issues/1187)). Setup reserves every
capitalization of the store name and compares the resolved target filenames without regard to
case in the same directory. Probing the volume with a temporary file would violate the preflight
guarantee. Operators who used a case variant on a case-sensitive filesystem must back up the
manifest, move it to a distinct name and update `--manifest` before the next setup.

The store rejects an object with a top-level `boards` member as connected-board data, including
mixed objects already containing provenance fields. Migration propagates that configuration error
before classification or writes; it does not turn it into missing provenance. Unknown provenance
fields otherwise remain supported and preserved. An empty-store fallback would conceal the role
collision and could write into the wrong file again. Automatically moving or splitting the file
would guess which manifest the operator intended and could disturb an existing destination, so
recovery is explicit and preserves the original bytes. Read-only diagnostics and existing recovery
commands may still read a manifest at the reserved name. Card commands read provenance only to fill
in list roles, so they treat such a file as missing provenance and use the workflow settings.

Retention. A record holds only the latest body that Symphony generated, migrated, confirmed as
already current, or recorded through `--mark-migrated`. It is replaced on the next of these events.
There is no automatic pruning; a record for a removed workflow is ignored because discovery only
looks at connected or explicitly selected workflows.

Unversioned workflows. Workflows written before this change have no record. The command reads
their inputs from the metadata in the shape setup writes. If the body contains the body rendered
from those inputs exactly once, the workflow is already current and gets a record. Otherwise it
needs a manual migration, and the rendered body only serves as a preview. Symphony never assumes
that the installed version generated an unversioned workflow.

Command. `symphony-trello migrate-workflows` owns discovery, classification, prompts, writes, and
messages. It is a top-level command like `start` and `status`, with `--board` or `--workflow`,
`--dry-run`, `--non-interactive`, `--from-version`, and `--mark-migrated`. Both installers call it
after an update, with `--from-version` set to the previous version and `--non-interactive` when
there is no terminal or `--no-onboard` was passed. A nonzero exit stops the installer before it
restarts workers: a rejected major downgrade must not run, and a failed write needs the operator to
read the backup message first. A newer-major record stops the whole selected batch before any
write, even when its workflow is unreadable. `--mark-migrated` only records an acknowledgement;
it never enters the replacement flow. Since 2.0.0 the worker runs a managed copy of a workflow outside
the config directory, so the manual steps first tell the operator to apply the edited file with
`start --workflow`. Marking the external source is refused while the copy has another body, because
the record would hide from every later check that the worker still runs the old prompt. Copying the
source automatically was rejected: `--mark-migrated` promises to change no workflow, and an import
replaces a running worker. The command checks console availability itself so redirected
execution stays unattended even without the flag. Recovery commands retain the selected config
directory. The writer reports separate outcomes for an untouched original, a successful restore,
and a failed restore, so a backup path alone never implies successful rollback.

Both installers refuse an older major version before replacing the app. Source preflight clones
the requested repository without checking out files, resolves the requested ref to a commit, and
reads that commit's root project version from `pom.xml`. It checks the version before touching the
installed checkout or stopping workers, then installs the same commit so a moving branch cannot
change the checked version. PowerShell uses its XML reader with DTD processing prohibited. The
POSIX installer uses a narrow root-project version extractor because XML command-line tools are
not prerequisites. It ignores comments and nested parent, dependency, and plugin versions, and
rejects missing or unresolved root versions. Both readers discard a single leading UTF-8 BOM,
which Maven accepts, before parsing the root version. PowerShell decodes native output according
to `[Console]::OutputEncoding`, independently of `$OutputEncoding`. A non-UTF-8 Windows console
turns the BOM bytes into other characters before the XML reader sees them. The Git POM read
therefore uses UTF-8 within a try/finally scope, captures the native exit code, and restores the
caller's console encoding. Accepting mojibake prefixes would conceal invalid XML. A scoped encoding
change also avoids a new process-launch API requirement incompatible with Windows PowerShell 5.1.
Cleanup runs after success or failure.
If temporary clone removal fails, the installer reports that failure without hiding the original
error or phase.
Preflight rejects staged or unstaged tracked changes in the installed checkout because checkout
retains compatible local edits, which would otherwise let the build use a different version from
the checked commit. Both installers also refuse any tracked path with `assume-unchanged` or
`skip-worktree`, including an unchanged path or a sparse-checkout entry. These flags suppress Git's
tracked-change reporting; index membership does not prove that the worktree matches the index.
The refusal applies to all tracked paths because the tracked-edit policy does too. Checking only
build inputs would leave that policy unenforced for other tracked files. Clearing flags automatically
would change operator state; independently hashing every worktree path would duplicate Git's
comparison rules. Operators must back up edits, clear the flags, disable sparse checkout when
applicable, then review and save or restore the changes. This is a breaking refusal of previously
accepted flagged checkouts, not evidence that every flagged file contains an edit. A failed flag
inspection also stops preflight before workers stop. Both installers also reject untracked files,
including ignored files, in `src/`, `.mvn/`, `oss-fuzz/corpora/`, bundled `.codex/skills/*/SKILL.md`,
root `.env` and `.env-*`,
and `config/application*.properties`. These paths supply sources, resources, Maven configuration,
or Quarkus build-time configuration. Wrapper distribution caches under `.mvn/wrapper/dists/`,
`.mvn/wrapper/maven-wrapper.jar`, and generated `tessl__*` or `tessl:*` skills are exempt.
Untracked build output under `target/`, the installer marker, and other non-input files do not
block updates. Untracked link ancestors of nested inputs also stop preflight: `config`, `oss-fuzz`,
`.codex`, `.codex/skills`, and direct non-Tessl skill directories. Git lists the link itself rather
than paths inside it, while Maven and Quarkus follow it, so nested path filters alone miss these
inputs. Unchanged tracked links remain part of the selected repository's input contract. No local
file is removed by this check. Rejecting all untracked files would block
normal generated output; silently cleaning them would delete operator data. The source build runs
from the app checkout, so caller-directory `.env` and `config/` files do not affect it. PowerShell
restores the caller's location even when the build fails.

The guard inventories actual filesystem entries because Git's untracked-file inventory collapses
nested repositories to their directory names and omits the selected inputs inside them. It does not
follow links, and it prunes the wrapper caches before traversing directories. It checks ownership
in bounded literal-path batches, avoiding a Git process for every source file. Enumeration and Git
inspection failures stop preflight. Bash stores its NUL-delimited inventory in a temporary file
outside the checkout and removes it on exit; PowerShell retains the inventory in memory.

Filesystem lookup, rather than `core.ignorecase`, determines whether fixed input names such as
`.env` and `config/application*.properties` have case aliases. The guard probes an alternate spelling
of the actual `.git` entry without writing a file or changing Git settings. Explicit alternate
entries are not mistaken for filesystem aliases. Maven's resource patterns still use exact names:
only `SKILL.md` is selected, and only lowercase `tessl__*` and `tessl:*` prefixes are excluded.
Selected inputs must match the index spelling exactly. An unrecorded case-only rename stops the
update with instructions to restore that spelling, even when Git reports a clean checkout on a
case-insensitive filesystem. Relaxing ownership to ignore case would accept changed Maven resource
selection after a case-only rename. This check does not audit Maven-excluded files or make the build
hermetic; unchanged tracked links and the process environment remain the operator's responsibility.

Both installers read the previous app version directly from its classes, so a moved or removed
command wrapper does not bypass the major-version guard. An existing installation whose version
command fails, is unavailable, or does not report a supported complete version stops before worker
shutdown or app replacement. Treating an unknown version as a fresh install would bypass the major
check. The operator must repair Java or restore the existing runnable app classes and confirm that
`--version` works before retrying. Fresh installs have no previous-version requirement. The shell
checks accept the same version syntax and bounded core numbers as `SymphonyVersion`, including
prerelease and build metadata.

The migration capability check requires help for the migration subcommand. Picocli also exits
successfully when an unknown command is followed by `--help`, but prints root help instead.
That successful response means the installer prints its unsupported-version note and continues.
A failed help invocation stops the update and preserves its diagnostic output. Command failure is
not evidence that migration is unsupported, so it must not allow setup or worker restart. Both
installers stage a source checkout beside the app when they will move the checkout into place.
A default temporary directory on another filesystem would make POSIX `mv` copy after the old app
was removed, or make PowerShell's move fail across volumes. Sibling staging keeps that move on the
destination filesystem without adding a backup-and-rollback protocol. Existing Git checkouts still
use a temporary clone and fetch the checked commit from it.

Line endings. Classification compares bodies after turning CRLF into LF, so the line-ending style
alone never counts as a customization. A migration writes the target body in the style of the
existing body, or of the whole file when the body has no line break. A body that mixes CRLF and LF
has no single style to keep, so the target body is written with LF, the style the generator
produces. The kept text before and after the old body stays byte for byte in either case.

Version order. Versions compare by Semantic Versioning 2.0.0 precedence, including numeric
pre-release identifiers, so a move from `1.5.0-rc.10` to `1.5.0-rc.9` counts as a downgrade.

Files next to the workflow. A confirmed migration writes a timestamped backup next to the workflow,
and an interactive manual migration writes the target body as a preview there. Both are one-off
files that the operator asked for and can delete. Unattended runs write neither. This differs from
the rejected provenance file next to every workflow, which would exist permanently.

Extension point. `WorkflowBodyReplacement` describes one proposed migration as the original file,
the kept text before and after the old body, and the target body. An advisory step such as the
Codex review in
[GitHub issue #567](https://github.com/martin-francois/symphony-trello/issues/567) can propose
different kept text before the confirmation, while the metadata and the target body stay fixed.

### Consequences

* Good, because classification is exact and deterministic for every future template change.
* Good, because neither the workflow file nor the Codex prompt carries migration markers.
* Good, because a same-major downgrade works with the older version's own generator and the
  newer version's recorded body.
* Good, because the installers only decide whether to ask; Java decides what to change.
* Bad, because existing workflows from before this change need one manual migration unless their
  body already matches the running version.
* Bad, because a workflow that is moved or renamed outside Symphony loses its record and becomes
  unversioned.
* Bad, because the store keeps a copy of each generated body, about 30 KB per workflow.
* Bad, because the major-version check before an install repeats the Java major
  comparison in shell and PowerShell. It is a single version comparison, not a classifier, and it
  is the only check that can run before the older app replaces the newer one.
* Neutral, because an installer dry run cannot preview a target version's classification before
  that version is installed; `migrate-workflows --dry-run` previews it afterwards.
* Neutral, because unattended updates only report. No automatic apply policy exists yet; adding
  one is a separate change.

### Confirmation

This decision remains implemented when:

* `TrelloBoardSetup.generatedWorkflowBody` renders the body only from `GeneratedWorkflowBodyInputs`,
  and setup paths record it through `GeneratedWorkflowStore.recordGenerated`;
* `WorkflowBodyClassifierTest` covers every classification and `WorkflowBodyMigrationTest` covers
  updates, supported downgrades, prefix and suffix preservation, LF and CRLF, confirm, decline,
  batch, dry run, non-interactive runs, backup, rollback, permissions, symbolic links, path-set
  limits, unknown store fields, and major-downgrade rejection;
* `TrelloBoardSetupMainTest` and `LocalSetupGithubConfigurationTest` prove that generated workflows
  are recorded and that a freshly generated workflow is reported as unchanged;
* `TrelloBoardSetupMainTest` rejects a manifest that resolves to `generated-workflows.json` before
  any Trello request or file write, `GeneratedWorkflowStoreTest` and `WorkflowBodyMigrationTest`
  refuse a store that holds connected-board data without changing it, and `LocalSetupTest` and
  `BoardCardCommandsTest` show that setup check, port repair, and card commands still work beside
  such a file;
* the POSIX and PowerShell installer tests show the `migrate-workflows` call on update, refuse an
  older major release or source ref before the app is replaced, reject unreadable versions and
  untracked build inputs and index-flagged tracked paths before worker shutdown, accept a BOM in
  the root POM, stage replacement checkouts beside the app, preserve non-input files, run the build
  from the app directory, stop on help or migration failure, and let a same-major downgrade through; and
* `SPEC.md` Section 19.4.1 describes the same contract.

## Pros and Cons of the Options

### Record The Exact Generated Body, Its Version, And Its Inputs In A Store Beside The Manifest

Setup stores the exact body, the version, and the inputs in `generated-workflows.json` in the
config directory. Migration compares the workflow body with that text and renders the target body
from the stored inputs.

* Good, because the source text is exact and does not depend on old code.
* Good, because the stored inputs let any version render its own target body.
* Good, because the workflow file stays unchanged until a confirmed migration.
* Bad, because the store must be kept in step with every setup path that writes a workflow.

### Ship Historical Templates Or Body Fingerprints With Every Release

Each release keeps copies of older generators or hashes of older bodies to recognize them.

* Good, because existing workflows without records could be recognized.
* Bad, because bodies depend on list names and options, so a fixed set of texts cannot cover them.
* Bad, because frozen generator copies would grow with every release, and the compatibility rules
  forbid old-template fingerprints without a contract that needs them.

### Add A Version Marker Or Body Hash To The Workflow Front Matter

Setup writes a key such as the generating version and a body hash into the metadata.

* Good, because the provenance travels with the file.
* Bad, because a hash cannot locate the old block inside a body with additions.
* Bad, because migration would have to change metadata, which the issue requires to stay as the
  user left it.

### Wrap The Generated Block In Marker Comments Inside The Body

Setup writes comments such as `<!-- generated body begin -->` around the generated text.

* Good, because prefix and suffix detection becomes simple.
* Bad, because the markers become part of the prompt that Codex reads.
* Bad, because users can move, copy, or delete markers, and the old text is still unknown.

### Add Provenance Fields To connected-boards.json

Each manifest row gets fields for the version, inputs, and body.

* Good, because the data lives with the other per-board data.
* Bad, because released versions read the manifest strictly and reject unknown fields, so a
  supported downgrade would fail to load the manifest.
* Bad, because explicitly selected workflows outside the manifest could not have provenance.

### Write A Provenance File Next To Every Workflow

Setup writes a hidden file such as `.WORKFLOW.md.symphony.json` beside the workflow.

* Good, because the record moves with the folder.
* Bad, because workflows can live in user repositories, where the extra file would show up in
  version control.

### Merge Old And New Bodies With A General Three-Way Merge

Migration merges the old body, the new body, and the user's body.

* Good, because more edited workflows could be migrated automatically.
* Bad, because conflict rules are harder to explain and to trust; the issue rejected this option.

## More Information

[GitHub issue #567](https://github.com/martin-francois/symphony-trello/issues/567) adds the
optional Codex review for kept prefix and suffix text on top of this mechanism. `SPEC.md`
Section 19.4.1 is the normative contract; README section "Migrate Generated Workflows" is the user
guide.
