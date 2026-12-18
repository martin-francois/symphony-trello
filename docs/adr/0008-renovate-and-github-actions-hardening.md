---
status: accepted
date: 2026-05-05
decision-makers: [François Martin, Codex]
consulted:
  - "[Renovate minimum release age documentation](https://docs.renovatebot.com/key-concepts/minimum-release-age/)"
  - GitHub Actions hardening guidance
informed: [Future maintainers]
---

# Use Minimal Renovate Configuration with SHA-Pinned GitHub Actions

The major-update publication part of this decision is amended by
[ADR 0072](0072-create-renovate-prs-without-dashboard-approval.md). Major updates still require human
pull-request approval and manual merge, but Renovate now creates their pull requests without a
Dependency Dashboard approval step. The action-pinning and minimal-configuration decisions remain
accepted.

The pnpm part of this decision is amended by
[ADR 0077](0077-refresh-lockfiles-on-a-schedule.md). CI no longer runs Corepack, and no regex
manager updates a `corepack prepare pnpm@... --activate` pin. Each CI job that runs pnpm installs it
with a SHA-pinned `pnpm/action-setup` step, which reads the exact version from `packageManager` in
`package.json`. Renovate's npm manager updates that field.

The release-age part of this decision is amended by
[ADR 0165](0165-wait-10-days-for-apache-artifacts.md). Apache artifacts (`org.apache.**` on the
maven datasource) wait 10 days, because Renovate dates them by their staging upload before the
release vote. That package rule is the only package rule that sets a release age, and it may only
lengthen the wait.

## Context and Problem Statement

The project should keep dependencies current with low maintenance overhead, but GitHub Actions tags
are mutable and Renovate configuration can become noisy if it repeats inherited defaults. The project
also uses pinned pnpm and commitlint versions in workflow commands without a `package.json`.

How should dependency automation stay secure, maintainable, and clear for a Java repository?

## Decision Drivers

* Keep Renovate configuration minimal and avoid restating inherited defaults.
* Pin GitHub Actions to immutable full commit SHAs.
* Let Renovate update pinned actions and the Corepack pnpm version.
* Apply one seven-day release-age cooldown to every ordinary dependency update.
* Prevent Renovate from creating a branch or pull request for a version whose cooldown is pending,
  so repository CI does not execute that version's code during the cooldown.
* Continue creating pull requests for eligible versions even when newer versions in the grouped
  non-major pull request remain in cooldown.
* Require human approval for major updates.
* Avoid adding `package.json` solely to run a JavaScript CLI in a Java project.
* Enforce release-note-ready pull request titles and retained pull request commit messages without
  making Maven verification depend on Node tooling.

## Considered Options

* Minimal Renovate config with action SHA pinning and regex managers for pnpm and commitlint.
* Unpinned GitHub Actions tags.
* Commit a `package.json` only to pin pnpm.
* Verbose Renovate package rules for every inherited policy.

## Decision Outcome

Chosen option: "Minimal Renovate config with action SHA pinning and regex managers for pnpm and
commitlint",
because it hardens CI and keeps automation behavior explicit only where it differs from presets.

The repository-level `minimumReleaseAge` is seven days and is the only release-age setting.
`minimumReleaseAgeBehaviour: "timestamp-required"` treats a version without a release timestamp as
ineligible. `internalChecksFilter: "strict"` excludes ineligible versions before Renovate creates a
branch or pull request. In the grouped non-major pull request, Renovate still creates or updates the
branch from versions that have passed the cooldown; newer ineligible versions join only after their
cooldown passes. [ADR 0076](0076-separate-major-updates-from-the-automergeable-bundle.md) replaced
the repository-wide `group:all` preset with that non-major bundle so a pending major update no
longer holds back routine updates. Renovate security updates retain their documented cooldown bypass so a disclosed
vulnerability does not wait seven days for remediation.

Container images and GitHub Actions are pinned to immutable digests. Renovate keeps digest updates
enabled and uses the matched version's release timestamp when the datasource provides one. With
`minimumReleaseAgeBehaviour: "timestamp-required"`, a digest update whose datasource provides no
release timestamp remains pending instead of bypassing the cooldown. Initial `pin` and `pinDigest`
updates remain enabled because they freeze the version or commit already selected by a mutable
reference without selecting a newer release. `statusCheckWhen.minimumReleaseAge: "never"`
suppresses the redundant branch status; strict filtering decides eligibility before branch creation.

### Consequences

* Good, because GitHub Actions references are immutable full SHAs.
* Good, because version comments next to action SHAs preserve Renovate tracking.
* Good, because the Corepack pnpm and commitlint versions remain updateable without a package
  manifest.
* Good, because CI checks the pull request title that usually becomes the squash commit title for
  release automation and checks pull request commit messages for rebase-merge or intentionally
  multi-commit paths. The commit-message check uses a stricter config so breaking commits need both
  the visible `!` marker and the `BREAKING CHANGE:` footer that feeds generated changelog guidance.
* Good, because major updates require human pull-request approval and do not automerge.
* Good, because ordinary dependency code does not enter repository CI through a Renovate branch
  before its seven-day cooldown passes.
* Good, because eligible updates continue without waiting for unrelated versions that remain in
  cooldown.
* Good, because a digest update with a trustworthy matched-version timestamp can proceed after the
  cooldown, while an update without one remains pending.
* Good, because Renovate can convert a newly introduced mutable version or action tag to an exact
  version or immutable digest without waiting for another release.
* Bad, because SHA-pinned actions are less readable than tag-only action references.
* Bad, because ordinary fixes remain unavailable to Renovate for seven days after publication.
* Bad, because registries that do not expose release timestamps leave digest-only refreshes pending
  until a maintainer reviews another update path.
* Bad, because the regex manager must stay aligned with the workflow command text.

### Confirmation

Run `pnpm dlx --package renovate renovate-config-validator renovate.json` and
`./mvnw -q spotless:check verify`. Repository tests confirm that the repository-wide seven-day
cooldown applies to every ordinary update except the longer Apache wait from ADR 0165, timestamp-less releases remain ineligible, and strict internal
checks prevent early branch creation. Tests also confirm that digest updates and security-improving
pins remain enabled, executable tool images use Renovate-owned digests, and Renovate does not publish
a redundant minimum-release-age status. A separate test confirms that the OpenTofu version pins turn
`pinDigests` off. Review should also confirm `.github/workflows/*.yml` uses
full action SHAs with version comments and commitlint package pins are Renovate-managed.

## Pros and Cons of the Options

### Minimal Renovate config with action SHA pinning and regex managers for pnpm and commitlint

Use Renovate recommended presets, `helpers:pinGitHubActionDigests`, a regex manager for
`corepack prepare pnpm@... --activate`, a regex manager for commitlint package pins,
and one package rule for major updates.

* Good, because security-sensitive action refs are immutable.
* Good, because Renovate still keeps the pins current.
* Good, because commitlint enforces the Conventional Commit title that release automation reads
  after squash merges and the retained commit messages release automation reads after rebase merges.
  The retained-commit path additionally enforces complete breaking-change notation.
* Good, because the config remains short enough to understand.
* Neutral, because Renovate needs custom regexes for workflow command pins.
* Bad, because readers must know that some behavior comes from presets and Renovate's documented
  strict-filter semantics.

### Unpinned GitHub Actions tags

Keep actions referenced as `actions/checkout@v5` or similar.

* Good, because workflow files are easier to read.
* Bad, because tags can be moved.
* Bad, because a compromised action repository or maintainer account could change what CI executes.

### Commit a `package.json` only to pin pnpm

Add a minimal Node package manifest with `packageManager`.

* Good, because Corepack can read pnpm's version from a common manifest field.
* Bad, because it makes a Java repository look like it has Node project metadata.
* Bad, because it adds a file whose only purpose is running a JavaScript CLI in CI.

### Verbose Renovate package rules for every inherited policy

Spell out automerge, release age, grouping, and dashboard behavior in multiple package rules.

* Good, because every behavior is visible in one file.
* Bad, because it repeats preset defaults and global config.
* Bad, because repeated policy becomes easier to accidentally contradict.

## More Information

The workflows use pnpm only for Renovate config validation and commitlint validation of PR titles
and PR commit ranges. PR title linting uses the base config because titles cannot contain footers;
commit-range linting uses the stricter message config so breaking commits include both `!` and a
`BREAKING CHANGE:` footer. Java dependencies and build verification remain Maven-based. The
seven-day cooldown is a supply-chain observation window, not an assertion that releases become safe
after seven days. The upstream Semgrep supply-chain rule requires a repeated release age inside every
package rule and does not account for Renovate's inherited repository-level setting. The Semgrep
wrapper excludes that rule; the repository test instead enforces the stronger single global policy
and rejects package-level overrides other than the longer Apache wait from ADR 0165. Renovate resolves a digest update's matched version and uses
that version's timestamp when the datasource provides one. The `timestamp-required` behavior keeps
updates pending for registries without that evidence. Publisher-controlled OCI creation annotations
are not accepted as release-age evidence. Pins remain enabled because they make the currently
resolved dependency immutable without selecting newer code. The OpenTofu group rule turns
`pinDigests` off for its two version pins, which carry no digest: the digest lookup for the CI
`tofu_version` input asks for tag `X.Y.Z` while OpenTofu tags `vX.Y.Z`, so the lookup fails and
Renovate drops that update. Renovate does not retry with the prefix on purpose
([Renovate PR #47155](https://github.com/renovatebot/renovate/pull/47155)). Turning `pinDigests`
off for the whole repository would also fix it, but would stop Renovate pinning digests everywhere
else.
