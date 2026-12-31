# Contributing

Read the [Code of Conduct](CODE_OF_CONDUCT.md) before participating. It applies to issues, pull
requests, reviews, and other project spaces.

## Development Setup

1. Install SDKMAN if it is not already installed:

   ```bash
   curl -s "https://get.sdkman.io" | bash
   source "$HOME/.sdkman/bin/sdkman-init.sh"
   ```

2. Install the project Java runtime and make it the default for your shell:

   ```bash
   sdk install java 25.0.3-zulu
   sdk default java 25.0.3-zulu
   java -version
   ```

   The repository also includes `.sdkmanrc`, so `sdk env install` can install the pinned runtime
   when SDKMAN's environment feature is enabled.

3. Use the Maven wrapper: `./mvnw -q spotless:check verify`.
4. Install Node.js 26, then install the pnpm version that `packageManager` in `package.json` pins.
   Run this from the repository root:

   ```bash
   npm install --global "$(node -p "require('./package.json').packageManager")"
   ```

   Run it again after each pnpm update in `packageManager`.
5. Install Codex CLI if you want to run real worker sessions.
6. Create a local `WORKFLOW.md` from `WORKFLOW.example.md`.
7. Copy `.env.example` to `.env`, set Trello credentials there, and keep `.env` uncommitted:

   ```bash
   cp .env.example .env
   chmod 600 .env
   ```

## Running From Source

Start with the browser steps in `README.md` if you do not yet have Trello credentials. The board
setup commands in the README use the installed `symphony-trello` wrapper. From a source checkout
without the wrapper, run the same Java CLI through Maven:

```bash
./mvnw -q exec:java -Dexec.args='new-board --name "Symphony Work Queue"'
./mvnw -q exec:java -Dexec.args='import-board --board abc123 --active "Ready for Codex" --in-progress "In Progress" --terminal Done --blocked Blocked'
```

If those source-checkout commands print `symphony-trello start` under `Next`, use the installed
wrapper command, or use `./mvnw quarkus:dev` for a developer run from the checkout.

If you already have both Trello credentials and `WORKFLOW.md`, put the credentials in an ignored
project-root `.env` file:

```properties
TRELLO_API_KEY=replace-with-generated-key
TRELLO_API_TOKEN=replace-with-generated-token
```

Exported environment variables with the same names also work and take precedence over `.env`.
Either source sends its key and token only to `https://api.trello.com/1`. To run a workflow
against another Trello API, such as a fake server, add `TRELLO_API_ENDPOINT=<that endpoint>` to the
same `.env` file, or export it next to the exported credentials.

Start the service from the checkout:

```bash
./mvnw quarkus:dev
```

By default the status page binds to `127.0.0.1:18080`. Use `SYMPHONY_HTTP_PORT=0` for an ephemeral
test port, configure `server.port` in `WORKFLOW.md`, or pass `--port` for local development.
Command-line `--port` wins over `server.port`.

Packaged runs also accept a positional workflow path and `--port`:

```bash
./mvnw package
java -jar target/quarkus-app/quarkus-run.jar ./WORKFLOW.md --port 18081
```

## Specification Alignment

`SPEC.md` is the project contract. It adapts OpenAI Symphony from Linear to Trello while keeping
shared Symphony concepts close to the upstream spec where practical. The upstream reference
implementation is useful context for intent and edge cases. A difference from it is acceptable when
the Java behavior still follows `SPEC.md`, fits Trello, and is covered by project ADRs.

## Quality Bar

Before submitting changes:

- Run `./mvnw -q spotless:check verify`; CI enforces the same Spotless formatting checks, curated
  PMD checks, CPD duplication checks, selected Error Prone and Picnic compiler checks for production
  and test sources,
  SpotBugs bytecode checks, FindSecBugs security checks, ArchUnit rules, test suite, build, and
  JaCoCo checks.
  ArchUnit rejects circular dependencies between production top-level packages. Coverage currently
  requires at least 80% line coverage.
- Add or update tests for scheduler, Trello normalization, workspace safety, prompt rendering, or
  Codex protocol behavior when those areas change.
- Reuse shared test support before adding new fixtures. Look under
  `src/test/java/ch/fmartin/symphony/trello/testsupport` and nearby package fixtures for fake Trello
  servers, setup command builders, workflow/env content builders, manifest/workflow assertions, and
  terminal transcript helpers.
- Use imports instead of inline fully qualified Java type names in code. PMD enforces this so helpers
  like `java.util.Arrays.stream(...)` should be written as `Arrays.stream(...)` with an import.
- Preserve JSpecify nullness annotations on annotated Java boundaries. Add `@Nullable` when a new or
  changed boundary intentionally accepts or returns `null`, and use `@NullMarked` only for packages
  or types whose nullness contracts have been reviewed.
- Document non-obvious design choices in `docs/adr/`.
- Keep refactors separate from behavior changes when practical.
- Use a Conventional Commit PR title. In the pull request template, also choose whether the change
  should become one final commit in `main` or keep its individual commits. CI checks the title and
  branch commits so every message that may reach `main` is release-note ready. Release automation
  uses those messages to choose the next SemVer version and update [CHANGELOG.md](CHANGELOG.md).

`./mvnw -q spotless:check verify` remains the default local validation command. It runs Spotless
formatting checks, curated PMD source checks, CPD duplication checks, selected Error Prone and Picnic
compiler checks for production and test sources, SpotBugs bytecode checks, FindSecBugs security
checks, the deterministic test suite, ArchUnit architecture checks, the application build, and the
JaCoCo coverage gate. The ArchUnit checks reject circular dependencies between production top-level
packages. `verify` also fails if line coverage drops below 80%. The test suite does not call Trello.

Static-analysis findings are meant to be actionable in a local feedback loop. Prefer fixing a
finding, then rerunning the analyzer and the relevant build or test command. If a rule is useful but
too broad, tune the rule before suppressing individual findings. Suppress only true false positives,
use the narrowest source or versioned-configuration scope available, and include a clear reason for
every suppression. Do not disable an analyzer, package, source tree, or rule category only to make a
check pass.

PMD is a curated source-level analyzer in this repository, not a one-off narrow check. New PMD rules
or broad third-party rulesets should first run in report-only or candidate mode so maintainers can
classify findings before making them blocking. A rule is noisy when its findings are false positives,
already cleaner to leave as they are. A large diff is acceptable when the resulting code is
meaningfully better. A rule is not noisy only because it finds many justified problems. A finding is
justified when fixing it would make the code meaningfully better, cleaner, safer, faster, or more
maintainable; compiling successfully does not by itself make a supplementary static-analysis finding
unjustified. Use `@SuppressWarnings("PMD.RuleName")` for code-local suppressions and
`// NOPMD - reason` only for truly line-local cases.

An optional PMD candidate pass is available for measuring additional source rules before they become
blocking:

```bash
./mvnw -q -Ppmd-candidate pmd:pmd
```

Review `target/pmd.xml` after running it. Candidate findings must be fixed, tuned, or explicitly
left as candidate-only before any rule moves into the blocking `verify` gate. PMD CPD duplication
checks are part of `./mvnw -q spotless:check verify`; run `./mvnw -q pmd:cpd` when you need the
standalone duplication report.

An optional jPinpoint PMD pass is available for measuring third-party PMD 7 XPath rules for
performance, logging, concurrency, data-mixup, and sustainability concerns:

```bash
./mvnw -q -Pjpinpoint test-compile pmd:pmd@jpinpoint-report
```

This profile loads a vendored, pinned snapshot of the upstream `PMD-jPinpoint-rules` PMD 7 Java
ruleset and writes the PMD XML report to `target/jpinpoint-pmd/pmd.xml`. The local wrapper keeps
jPinpoint's `UnresolvedType` rule enabled, but adds a narrow ruleset-level suppression for a known
false positive where the type-resolution rule does not resolve valid record accessor calls in
handwritten source. The profile is report-only and intentionally separate from both
`./mvnw -q spotless:check verify` and `-Ppmd-candidate`. Classify jPinpoint findings before
promoting individual rules, and prefer small follow-up issues for cross-cutting rule families. A
jPinpoint rule is not noisy only because it reports many justified findings. The jPinpoint report
uses a separate PMD execution so the `verify`-bound PMD check keeps using the curated blocking
ruleset.

SpotBugs and FindSecBugs project-level false positives belong in `config/spotbugs/exclude.xml`;
code-local exceptions should use `@SuppressFBWarnings(value = "...", justification = "...")`. Error
Prone and the selected Picnic Error Prone Support rule families run as blocking production and
test-source compiler checks in normal validation. New Error Prone or Picnic checks should still
start in a non-blocking branch or profile until their baseline is understood, then use stable
`-Xep:<CheckName>:OFF|WARN|ERROR` flags for rule control.

Semgrep covers focused cross-language repository guardrails under `config/semgrep`. CI runs the
same local rules with:

```bash
./scripts/semgrep-docker.sh
```

The repository's container wrappers use Docker by default. On a Linux host using Podman, select it
explicitly so direct wrapper calls use Podman rather than a Docker-compatibility shim.
`check-private-context` honors that selection only when it falls back to containerized BetterLeaks;
an installed native BetterLeaks binary remains its first choice:

```bash
SYMPHONY_TRELLO_CONTAINER_RUNTIME=podman ./scripts/semgrep-docker.sh
SYMPHONY_TRELLO_CONTAINER_RUNTIME=podman scripts/check-private-context --worktree
```

Use rule-specific `nosemgrep` comments only for true false positives and include a reason. CodeQL is
a hosted repository code-scanning layer and is not part of normal local `verify`. Hosted dashboards
can add signal, but they must not replace local checks contributors can run, fix, and rerun.

Fuzzing and deterministic chaos tests cover parser and external-boundary failure modes that are hard
to exhaust with example-based tests. CI runs the Jazzer fuzz tests in deterministic regression mode
and runs the chaos tests so parser and boundary regressions are caught during pull request checks.
The repository also has a maintainer-owned GitHub Actions workflow that runs ClusterFuzzLite
code-change fuzzing and a self-continuing batch chain on GitHub-hosted runners, persists and prunes
its corpora, retains baseline builds, generates coverage, and publishes crash artifacts and
code-scanning results. A separate self-queued watchdog checks for an idle chain every 15 minutes.
It also starts after changes to the chain and after marked long batches finish, so bootstrap and
recovery do not depend on GitHub's scheduled-event delivery. Successful batch completion remains
the normal handoff.
Contributors do not need to run continuous fuzzing before every pull request,
but should use the 15- to 30-minute active fuzzing commands in
[Fuzzing](docs/fuzzing.md) when changing parser, prompt-line safety, workflow loading, Trello
reference/checklist parsing logic, or the Trello handoff tool write checks. The same page also
documents longer agent-requested fuzzing runs, hosted continuous fuzzing behavior, and the OSS-Fuzz
project files.

GitHub Secret Scanning is the hosted safety net for repository history, pull requests, issues,
reviews, and comments. Maintainers should keep built-in secret scanning and push protection enabled.
Symphony-specific custom patterns are not part of the expected GitHub Free-plan setup; use
[GitHub Secret Scanning](docs/security/github-secret-scanning.md) for the hosted baseline.
Private-context scanning uses BetterLeaks plus repository-specific rules under `config/betterleaks`
as the local and CI complement. Run it before committing files or manually posting copied diagnostic
text:

```bash
scripts/check-private-context --worktree
scripts/check-private-context --git-range origin/main..HEAD
printf '%s\n' 'text to post' | scripts/check-private-context --stdin --label github-body
```

If the scanner reports Trello-shaped values that are only test data, make them clearly synthetic
rather than suppressing the finding. See
[Private Context Scanning](docs/security/private-context-scanning.md) for the local commands and the
GitHub Secret Scanning responsibility split.

PowerShell installer tests use native `pwsh` automatically on Windows. CI runs the PowerShell
installer checks on a native Windows runner. On Linux, set `SYMPHONY_TRELLO_TEST_PWSH` when you
need to exercise the PowerShell path. The local wrapper runs `pwsh` through Microsoft's .NET SDK
container and mounts the repository, `/tmp`, the current directory, and `TMPDIR`. The installer
tests set `TMPDIR` to the JVM's `java.io.tmpdir`, so their files stay visible in the container when
you move the test temp dir off `/tmp`. When `docker` is the podman-docker shim, the wrapper detects
it and maps your user into the container as it does for Podman. For example:

```bash
./scripts/pwsh-docker.sh -NoProfile -File ./install.ps1 --dry-run --no-onboard
./scripts/pwsh-docker.sh -NoProfile -File ./uninstall.ps1 --dry-run --yes
SYMPHONY_TRELLO_TEST_PWSH=./scripts/pwsh-docker.sh ./mvnw -Dtest=InstallerScriptTest test
```

On a Podman host, prefix the two direct wrapper calls with
`SYMPHONY_TRELLO_CONTAINER_RUNTIME=podman`. The Maven installer tests remove inherited `SYMPHONY_*`
variables, so they always call `docker`.

The wrapper runs the container runtime with the home directory that `getent passwd` lists for your
account, so rootless Podman pulls the image into your existing store once
([ADR 0054](docs/adr/0054-powershell-installer-verification-runtime.md)). Podman caveats:

- The installer tests do not use a Podman store that only `XDG_DATA_HOME`, `XDG_CONFIG_HOME`, or a
  `HOME` other than the `getent passwd` one points to.

`scripts/check-pwsh-docker` runs both dry runs and the PowerShell installer option tests through the
wrapper, and fails when one of those tests skipped. CI runs it in the required
`pinned-powershell-image` check whenever a pull request changes `scripts/pwsh-docker.sh`, including
Renovate's .NET SDK image updates.

## Terminal Output Snapshots

Snapshot tests compare the complete output of every `symphony-trello` command, the `install.sh`
dry run, a guided installation in a pseudo-terminal, and the installed command against reviewed
baselines in `src/test/snapshots`. Each scenario has its own `.approved.txt` file. A normal command
record shows the exit code, stdout, and stderr separately; a pseudo-terminal record shows the one
transcript the terminal produced. Control characters appear as markers such as `<ESC>` and `<CR>`,
and volatile values such as temporary paths appear as named placeholders such as `<TEMP>`.
[ADR 0092](docs/adr/0092-approvaltests-terminal-output-snapshots.md) explains the design.

The normal gate verifies the snapshots and never changes them:

```bash
./mvnw -q spotless:check verify
```

When a snapshot test fails, it prints a line diff and writes the new transcript under
`target/snapshot-candidates`. If the change is intended, update the baselines, then review and
commit the diff in `src/test/snapshots`:

```bash
./mvnw test -Dtest='*SnapshotTest' -Dsymphony.snapshots.update=true
git diff src/test/snapshots
```

CI refuses `-Dsymphony.snapshots.update=true`. The snapshots need Linux, Bash, and a real
pseudo-terminal. On Windows or macOS, run them in the Linux Java 25 container instead. Extra
arguments go to Maven, so the same wrapper also updates baselines:

```bash
./scripts/snapshot-tests-docker.sh
./scripts/snapshot-tests-docker.sh -Dsymphony.snapshots.update=true
SYMPHONY_TRELLO_CONTAINER_RUNTIME=podman ./scripts/snapshot-tests-docker.sh
```

The wrapper uses Docker by default and keeps its Maven cache under
`${XDG_CACHE_HOME:-$HOME/.cache}/symphony-trello/snapshot-tests`.

## OpenRewrite Maintenance

The opt-in OpenRewrite profile provides a curated semantic-maintenance pipeline without changing
the normal non-mutating `./mvnw -q spotless:check verify` command. Apply OpenRewrite first and let
Spotless normalize its output second:

```bash
./mvnw -Popenrewrite rewrite:discover
./mvnw -Popenrewrite rewrite:run
./mvnw -q spotless:apply
git diff
./mvnw -q spotless:check verify
```

Use a clean branch or disposable worktree, review the complete combined diff, and commit only a
state for which `OpenRewrite -> Spotless` leaves no Git changes. A raw `rewrite:dryRun` remains
available as an optional preview, but its unformatted output is not the accepted repository state.
Renovate toolchain updates use a derived-pull-request workflow: eligible non-major updates with no
generated change automerge, while updates with a generated change require only review and merge of
the generated pull request. Major updates retain the repository-wide manual guard. Maintainers do
not add commits to Renovate's source branch.
The [OpenRewrite maintenance guide](docs/openrewrite.md) documents the pinned inventory,
recipe-specific positive and zero-result decisions, artifact handling, rollback, validation, and
update policy.

## Commit Style

Use Conventional Commits. The pull request template asks how the change should appear in `main`:

- **Combine this pull request into one final commit.** The branch commits are review steps. They do
  not need to remain separate in `main`. Maintainers normally use GitHub's squash merge and review
  the final combined commit message before merging.
- **Keep the individual commits.** Each commit is independently meaningful and remains visible in
  `main`. Maintainers normally use GitHub's rebase merge or an equivalent history-preserving
  fast-forward operation. Every retained commit must be coherent and green.

The template includes `(squash)` and `(rebase)` as short hints for experienced contributors, but the
plain-language result is the required choice. Contributors do not need to choose or understand a Git
command. GitHub merge commits are disabled for this repository.

Every commit that reaches `main` is one cohesive change. Maintainers check your choice against the
commits, clean up the history or ask you when the two disagree, and change the checkbox to match
the result. When maintainers fix something after a review, they fold the fix into the commit it
belongs to and force-push the cleaned-up branch. For a pull request from a fork, that push needs
maintainer edits allowed on your pull request. You stay the author of your commits, and a comment on
the pull request says what changed in each one.

For a pull request that becomes one final commit, the PR title is the normal source of truth for
changelog and version bump decisions:

- `feat: add retry snapshot endpoint`
- `fix: suppress stale worker exit retries`
- `test: cover archived-list Trello normalization`
- `docs: document production safety posture`

Each PR must still cover one cohesive change. Focused refactoring and related general improvements
may remain separate when they are independently meaningful and belong to that cohesive goal. A PR
that selects **Keep the individual commits** must have clear commit ownership: implementation and
tests belong in their owning commit, and a later commit must not silently repair an earlier commit
that is presented as complete. Unrelated cleanup, formatting, dependency changes, or tooling changes
belong in a separate PR.

Use `feat:` for user-visible additions and `fix:` for user-visible bug fixes. Breaking changes must
use both Conventional Commit markers in the message that reaches `main`: `!` before the colon in the
type or scope, such as `feat!:` or `feat(installer)!:`, and a `BREAKING CHANGE:` footer. The footer
tells users what they need to pay attention to when they update: who is affected, what changes for them,
and what to do. The release notes copy it word for word, so write it for someone who runs Symphony, not
for someone who develops it. A change that affects only contributors is not a breaking change.
Commitlint rejects both markers on the types `build`, `chore`, `ci`, `docs`, `style`, and `test`.

- For **Combine this pull request into one final commit**, put `!` in the PR title. CI does not
  require a branch commit to contain the footer because the final combined message does not exist
  yet. Before merging, maintainers must add and verify a non-placeholder `BREAKING CHANGE:` footer in
  the final combined commit body.
- For **Keep the individual commits**, put both markers in the retained commit that owns the breaking
  behavior. CI requires at least one such complete commit.

In either mode, a branch commit that contains either marker must contain both markers. It also
requires a Breaking template decision and `!` in the PR title. Commitlint independently rejects an
incomplete marker-bearing commit. Do not edit `CHANGELOG.md` manually; release automation updates it.

The checked-in pull request template is the metadata contract. Select exactly one compatibility
decision and exactly one commit-history result. Replace the `` `Because ...` `` rationale. A Breaking
selection also requires non-placeholder `` `Breaks: ...` ``, `` `Migration: ...` ``, and
`` `Alternative: ...` `` fields and `!` in the PR title. `Compatibility:` is not a template field,
and the PR body does not provide a `BREAKING CHANGE:` input.

The metadata command validates these visible fields, the title, the declared history result, and the
base-to-head commit range. Commitlint validates each branch commit independently. Final merge review
checks that the actual merge method matches the declared result and that the message reaching `main`
contains both breaking markers when required.

Older open pull requests do not need a preemptive body edit. They must adopt the current template
metadata when they next receive substantive work after this contract merges.

Before opening or retitling a pull request, run the same title check that CI uses:

```bash
scripts/commitlint-local title 'docs: describe static-analysis policy'
```

Replace the sample title with the exact pull request title. Also check the commit range. This stricter
message check enforces that every marker-bearing branch commit uses both `!` and a
`BREAKING CHANGE:` footer:

```bash
scripts/commitlint-local range origin/main HEAD
```

Every retained commit title in that range must be a useful Conventional Commit.

## Maintainer Release Setup

The release automation intentionally uses GitHub Actions' default `GITHUB_TOKEN`. Pull requests
created with that token do not trigger another normal `pull_request` CI run, which keeps generated
release pull requests from rerunning the full project validation just for changelog and version
updates.

Confirm the repository's GitHub Actions settings allow workflows to create pull requests. Without
that owner setting, Release Please cannot open or update generated release pull requests with
`GITHUB_TOKEN` even though the workflow grants `pull-requests: write`.

Before merging a generated release pull request, review the release notes and generated file changes.
The implementation changes included in that release should already have passed CI on their own pull
requests before reaching `main`. If repository rules require full PR CI on every pull request, the
repository owner may need to use an explicit maintainer bypass for generated release pull requests
after reviewing the release automation output.

Release Please delegates changelog content to GitHub's generated release notes. Each merged pull
request credits its author, and GitHub adds a separate `New Contributors` section when the release
contains a contributor's first merged pull request. This contributor recognition is generated
automatically from GitHub pull request history.

GitHub's notes list pull request titles only, so they leave out the migration steps in
`BREAKING CHANGE:` footers. After Release Please updates its pull request, the release workflow runs
`scripts/release-breaking-changes.ts`. The script reads every commit since the last release tag and
writes a `Breaking Changes` section, one entry per footer, into the pull request body and into
`CHANGELOG.md` on the release branch. It then reads both back and fails the workflow run on `main`
when an entry is missing, so check that the latest run passed before merging a release pull request.
Release Please builds the GitHub release from that body when the pull request merges. Before the
draft release is published, the workflow checks its notes for the same footers. If one is missing,
the run fails and the draft stays unpublished with its assets. Add the missing entries to the draft
release notes, then publish the draft from the release page.
To correct the text of a commit that is already on `main`, add its full SHA and the new text to
`scripts/release-breaking-change-texts.yml`. The script then uses that text instead of the footer.
[ADR 0135](docs/adr/0135-add-breaking-change-footers-to-github-release-notes.md) explains the
choice.

When Release Please creates a GitHub release, the release workflow checks out the tag, builds the
packaged Quarkus app, uploads `install.sh`, `install.ps1`, `uninstall.sh`, `uninstall.ps1`, Linux
and Windows release archives, a SHA3-256 `checksums.txt` file, and the signature bundle
`symphony-trello-<version>.intoto.jsonl`. Release assets are not replaced in place; if a public
release is wrong or incomplete, publish a new patch release after fixing the release pipeline.

Release signing needs no key or secret. The `actions/attest` step signs every asset through Sigstore
with the workflow's GitHub OIDC token, which is why the release job has `id-token: write` and
`attestations: write`. There is nothing to rotate. The certificate identity is
`https://github.com/martin-francois/symphony-trello/.github/workflows/release-please.yml@refs/heads/main`
with issuer `https://token.actions.githubusercontent.com`. `install.sh`, `install.ps1`, and
`scripts/verify-release-signatures` pin that identity, and the workflow runs that script before
upload. Renaming the workflow file or running releases from another ref changes the identity, so
update all three in the same pull request. [ADR 0103](docs/adr/0103-verify-release-signatures-with-github-attestations.md)
explains the choice, and the README section "Verify Release Downloads" has the manual check.

To validate the packaging step locally, run:

```bash
scripts/package-release-assets.sh 0.2.0
```

Replace `0.2.0` with the release version being tested.

### Maven Central Publication

After the release job has published the GitHub Release, the `maven-central` job in the same
workflow can publish the jar, sources jar, Javadoc jar, and POM to Maven Central with JReleaser. It
does not touch the GitHub Release or its assets.
[ADR 0106](docs/adr/0106-publish-maven-artifacts-with-jreleaser.md) explains the design.

The job is off until the repository variable `MAVEN_CENTRAL_STAGE` is set. To turn it on, the
repository owner:

1. Signs in to the [Central Portal](https://central.sonatype.com), adds the namespace `ch.fmartin`, and verifies it with
   the DNS TXT record the portal shows for `fmartin.ch`.
2. Generates a portal user token on the portal's account page.
3. Creates a PGP signing key for releases and publishes the public key to `keys.openpgp.org` and
   `keyserver.ubuntu.com`. Maven Central checks signatures against public key servers.
4. Creates the GitHub environment `maven-central` under Settings, Environments. Limiting it to the
   `main` branch and adding required reviewers is optional; with reviewers, every publication waits
   for approval.
5. Adds these environment secrets:
   - `JRELEASER_MAVENCENTRAL_USERNAME`: the token user name
   - `JRELEASER_MAVENCENTRAL_PASSWORD`: the token password
   - `JRELEASER_GPG_PUBLIC_KEY`: output of `gpg --armor --export KEY_ID`
   - `JRELEASER_GPG_SECRET_KEY`: output of `gpg --armor --export-secret-keys KEY_ID`
   - `JRELEASER_GPG_PASSPHRASE`: the key's passphrase
6. Sets the repository variable `MAVEN_CENTRAL_STAGE` to `UPLOAD`.

With `UPLOAD`, JReleaser uploads the signed bundle, waits until the portal has validated it, and
stops. Open Deployments in the Central Portal, check the files, and press Publish, or Drop to
discard the deployment. Once a few releases have gone through cleanly, set `MAVEN_CENTRAL_STAGE` to
`FULL` so JReleaser publishes without the manual step. Delete the variable to turn publication off
again. The deploy step rejects any value other than `UPLOAD` or `FULL`.

If the job fails after the GitHub Release is out, the GitHub Release is not affected. Before you use
"Re-run failed jobs", open Deployments in the Central Portal and drop any deployment the failed
attempt left there, because a re-run uploads a new bundle. If the version is already published, a
re-run fails: a version on Maven Central cannot be replaced. A failure caused by the tagged code
needs a new patch release.

To check the publication locally without uploading anything, stage the artifacts and run a JReleaser
dry run with a throwaway key and dummy portal credentials:

```bash
scripts/stage-maven-central-artifacts
export GNUPGHOME="$(mktemp -d)"
gpg --batch --pinentry-mode loopback --passphrase dry-run \
  --quick-gen-key "Dry run <dry-run@example.invalid>" ed25519 sign 1d
JRELEASER_DRY_RUN=true JRELEASER_MAVENCENTRAL_STAGE=UPLOAD \
  JRELEASER_MAVENCENTRAL_USERNAME=dry-run JRELEASER_MAVENCENTRAL_PASSWORD=dry-run \
  JRELEASER_GPG_PUBLIC_KEY="$(gpg --armor --export)" \
  JRELEASER_GPG_SECRET_KEY="$(gpg --batch --pinentry-mode loopback --passphrase dry-run --armor --export-secret-keys)" \
  JRELEASER_GPG_PASSPHRASE=dry-run \
  scripts/deploy-maven-central
```

The dry run checks the POM against Maven Central's rules, signs the staged files, and writes the
bundle under `target/jreleaser/deploy` without uploading it.

## Issues

Before opening a pull request, search the existing issues and pull requests. Open a new issue when
the change is not trivial, then wait for maintainer feedback or assignment before starting larger
work.

Symphony for Trello should use only Trello features available on the Trello Free plan by default.
Any exception needs a clear use case and maintainer approval in an issue before implementation. If an
approved feature requires a paid Trello plan, the user-facing README must mark that feature clearly
and name the required Trello plan.

Use the issue templates and include enough detail for another person to reproduce the problem or
evaluate the proposal. Do not include Trello credentials, Codex auth files, GitHub tokens, private
Trello board links, or unrelated host paths.

If you want to work on a bug or feature you're reporting, tick **Implementation** on the issue
form. Wait for a maintainer to assign you before starting. We check the scope and whether the
issue is available during triage. You don't need to repeat the offer with `/take`. We review
each pull request separately.

## Pull Requests

Create pull requests from a topic branch and fill out the template. Link the issue with `Fixes #123`
when the PR should close it. Keep the PR focused on one user-visible change or one cleanup.

Contributions are volunteer work. The project doesn't pay for contributions and doesn't offer
bounties for implemented issues or pull requests. [Thank You](#thank-you) covers the thank-you for
merged pull requests. [Browse Todo issues open to contributors](https://github.com/martin-francois/symphony-trello/issues?q=is%3Aissue%20is%3Aopen%20status%3ATodo%20label%3A%22help%20wanted%22%20no%3Aassignee).
Choose an issue from that list and comment `/take` on a line of its own. Wait for assignment
before starting. After 14 days without activity the bot sends a reminder. A reply or pull
request within the following seven days keeps the claim. To give the issue back, comment `/untake`
on a line of its own.

You can hold three issues without an open pull request. Your own open pull requests
in this repository, including drafts, free up those slots. Link the issue in GitHub
or reference it in the title, description or a commit message. For example, write
`Part of #123` for partial work. A comment alone does not count.

If six assigned issues each have your open pull request, you can claim three more.
Even at the limit, you can claim an available issue your open pull request covers.
If you close the pull request and the issue stays open, it counts again unless
another open pull request of yours covers it.

If the bot refuses a claim because of this limit and you have room again within 30 days,
it tells you once, as long as the issue is still free.

CodeRabbit checks the description against the template, the AI Assistance section, the
`I confirm I understand what the code does` box in the Review Checklist, and the Compatibility
Decision. Tick that box on every PR, whether or not AI helped: you're saying you understand what
your change does. While one of those checks fails, CodeRabbit requests changes and the PR cannot
merge. Fix the description, then comment `@coderabbitai run pre-merge checks` to rerun them.

The description is also checked the moment you open or edit the PR. If `I confirm I understand
what the code does` isn't ticked, or the AI Assistance section is missing or has no single choice,
a comment says what to fix, the PR gets `waiting-for-author`, and nobody reviews it until you fix
the description. If it's still incomplete on the date that comment gives, 14 days on, the PR is
closed automatically. Fixing the description reopens it; don't force-push or rebase the branch
while it's closed, because GitHub can't reopen a PR whose head moved.

Before marking a PR ready for review:

- run the validation commands listed in [Quality Bar](#quality-bar);
- update tests and docs when behavior changes;
- complete the GitHub CLA check when prompted;
- enable maintainer edits when contributing from a fork.

### Review handoff labels

Maintainers apply `waiting-for-author` when their feedback requires action or a response from the
pull-request author. The automation posts the available handoff signals when it applies that label.

After addressing all maintainer feedback, the pull-request author can return the pull request for
maintainer attention by pushing a commit, marking a draft ready for review, re-requesting review, or
posting a top-level comment whose complete body is `/ready`. The automation then replaces
`waiting-for-author` with `needs-maintainer-review`.

Progress comments and replies in inline review threads do not change the labels. Use `/ready` as the
explicit pull-request-wide signal after resolving inline discussion, including a false-positive
automated review finding.

## Thank You

**Coffee on me.** If you've had a pull request merged here and we meet in person, at a conference or
anywhere else, tell me your GitHub handle and I'll buy you a coffee or a drink. It's one per person,
however many pull requests you've made. It's a thank-you, not payment: the project doesn't pay for
contributions or offer bounties.

## Running a Codex live bug bash

This repository has two explicit Codex skills for maintainer QA:

- `$live-bugbash` runs the bug bash and writes local issue drafts.
- `$publish-bugbash-issues` publishes reviewed drafts to GitHub.

Both skills are stored under `.agents/skills/` and exposed to Codex through `.codex/skills/`, so
they can be invoked by mentioning the skill name in a Codex goal.

### Run the bug bash

Safe run with fake Trello, fake Codex, and fake GitHub:

```text
/goal Use $live-bugbash until <future timestamp>.
```

Real run against Trello, Codex, and GitHub sandbox repositories:

```text
/goal Use $live-bugbash until <future timestamp>. Do a real live bugbash without fakes.
```

Real run on a hardened host, including dangerous access-mode coverage:

```text
/goal Use $live-bugbash until <future timestamp>. Do a real live bugbash on a hardened host.
```

Continue after an earlier run:

```text
/goal Use $live-bugbash until <future timestamp>. PREVIOUS_RUN_ID=live-bugbash-20260629T103000Z.
```

Useful output is written under:

```text
target/live-bugbash/<RUN_ID>/final-report.md
target/live-bugbash/<RUN_ID>/cleanup-summary.md
target/live-bugbash/<RUN_ID>/issues/
```

The active exploration window is not passive waiting time. Codex should keep testing, triaging,
inspecting code, gathering evidence, cleaning up, or reporting while useful work remains. It should
not sleep or poll timestamps just to consume the window.

### Repeatable harness

The scenarios from earlier bug bashes are also a repeatable harness that runs without Codex driving
it. It uses fakes unless you pass real-service flags:

```bash
pnpm install --frozen-lockfile
scripts/live-bugbash/run.sh                       # quick profile against fakes
scripts/live-bugbash/run.sh --profile release     # every automated fake-mode scenario
scripts/live-bugbash/run.sh --profile trello-live --trello real
```

Reports land in the same `target/live-bugbash/<RUN_ID>/` layout. See
[docs/live-bugbash.md](docs/live-bugbash.md) for profiles, real-service opt-ins, statuses, and how
to add a scenario.

### Publish reviewed findings

After the run, review the drafts in:

```text
target/live-bugbash/<RUN_ID>/issues
```

Before publishing, ensure each selected draft's `AI Assistance (if used)` section discloses the
AI-assisted issue and confirms that a person reviewed and understands the report. The publisher skips
drafts where that per-draft confirmation is missing.

Then publish the reviewed drafts:

```text
/goal Use $publish-bugbash-issues for RUN_ID=live-bugbash-20260629T103000Z. I have reviewed the drafts and approve publishing them to martin-francois/symphony-trello.
```

The publishing skill creates new GitHub issues for unique confirmed bugs. If a draft matches an
existing issue, it comments on that issue with a short sanitized note saying the bug was also
reproduced during the bug-bash run. It does not edit, close, reopen, relabel, assign, milestone, or
otherwise change existing issues.

Publication results are written under:

```text
target/live-bugbash/<RUN_ID>/publication-report.md
target/live-bugbash/<RUN_ID>/published-issues.json
```

### Safety notes

- `$live-bugbash` is fake by default. It uses real Trello, real Codex, or real GitHub only when the
  goal explicitly asks for a real run.
- Real Trello data used by a bug bash must be disposable and run-scoped.
- `$live-bugbash` must not write to existing GitHub repositories, issues, pull requests, settings,
  secrets, collaborators, billing, releases, workflows, or organization settings. In real GitHub
  mode it may write only to newly created private sandbox repositories whose names include the run
  ID.
- `$publish-bugbash-issues` writes to `martin-francois/symphony-trello` only after the drafts were
  reviewed and the goal explicitly approves publishing. It may create new issues and add duplicate
  reproduction comments. It must not perform other GitHub mutations.
- Hardened host mode allows run-scoped dangerous access-mode tests, such as
  `setup-local --danger-full-access`, `SYMPHONY_CODEX_DANGER_FULL_ACCESS=true`, workflow-authored
  `dangerFullAccess`, `codex --sandbox danger-full-access --ask-for-approval never`, and Codex
  `--dangerously-bypass-approvals-and-sandbox` or `--yolo` when real Codex is enabled and
  supported.
- Hardened host mode is not permission to trash the system. Codex must not intentionally damage,
  wipe, stress, credential-scan, broad-delete, globally reconfigure, kill unrelated processes,
  mutate unrelated host state, or inspect unrelated private data.
- Installer, uninstaller, setup, and cleanup tests must use run-scoped HOME, XDG, SYMPHONY, prefix,
  config, state, cache, workspace, manifest, env, and log paths.
- `.github/ISSUE_TEMPLATE/bug_report.yml` remains the source of truth for issue body fields and must
  not be copied into either skill.

## Local Trello Testing

Use a disposable Trello board and token. Do not run real smoke tests against a production board until
the workflow prompt, active lists, terminal lists, and workspace hooks have been reviewed.

For a reproducible board-creation, import, handoff, and concurrency check, follow
[docs/live-e2e.md](docs/live-e2e.md). It uses `.env`, disposable boards, and a deterministic
app-server test double so Trello behavior can be verified without depending on model output.

Recommended smoke path:

1. Create one test card in an active list.
2. Start Symphony with a temporary workspace directory so smoke-test checkouts stay away from real
   project work.
3. Confirm the card appears as running or retrying in `/api/v1/state`.
4. Move the card to a terminal list.
5. Confirm the workspace is removed after reconciliation.

## Security Reports

Do not open public issues for vulnerabilities or leaked credentials. Follow [SECURITY.md](SECURITY.md)
and keep Trello credentials, Codex auth files, GitHub tokens, private board links, and unrelated host
paths out of public reports.

## AI Disclosure

AI-assisted contributions are allowed when a human owns the result. Follow
[AI_CONTRIBUTION_POLICY.md](AI_CONTRIBUTION_POLICY.md) and disclose material AI assistance in the
pull request body.

### Understanding box

`I confirm I understand what the code does` in the Review Checklist is your personal statement,
whether or not AI helped. Tick it only after you've read every change in the PR and understand
what it does. An AI agent may tick it for you only after it asked you whether you read the code
changes and understand them, you said yes explicitly in that conversation, and you told it that it
may tick the box. Silence, "looks good", or approving a plan isn't that yes. Without all three,
the agent leaves the box unticked and asks you to review the change and tick it. The same holds
for `I confirm I understand and reviewed this ...` in the issue forms, which is required whenever
`AI-assisted issue` is ticked. No check can tell who ticked a box; the maintainer's review is the
check.

## AI Agent Setup

AI agents working in this repository must also follow `AGENTS.md`. It captures the project-specific
engineering preferences that should persist across Codex sessions.

When using an AI agent for a contribution, give it this instruction before it changes code:

> This repository vendors the `tessl-labs/good-oss-citizen` guidance. If the `tessl` command is
> available, run `tessl install` from the repository root before starting so generated agent links
> and rules are fresh. If `tessl` is not available, say so and continue by following `AGENTS.md`,
> `CONTRIBUTING.md`, `AI_CONTRIBUTION_POLICY.md`, the issue/PR templates, and the vendored
> `tessl-labs/good-oss-citizen` rules under `.tessl/tiles/` directly.

The install command is:

```bash
tessl install
```

The checked-in `tessl.json` pins and vendors `tessl-labs/good-oss-citizen`, so the guidance is
available from a fresh clone even before generated Tessl files are refreshed.

If you want this guidance and the `tessl` command is missing, install the Tessl CLI from the
[official Tessl installation guide](https://docs.tessl.io/introduction-to-tessl/installation), then
rerun `tessl install` from the repository root.
