# Dependency Updates

## Scope

This page defines dependency declaration, Renovate ownership, release-age, and automatic-merge
requirements.

## Rules

- Pin downloaded dependencies and tools to an exact version, immutable commit, verified checksum,
  or container digest wherever the ecosystem supports it. Keep a readable version tag beside an
  image digest. Compatibility declarations MAY remain ranges when they are not downloaded artifacts.
- Every active third-party version declaration MUST be owned by a built-in Renovate manager or an
  explicit custom manager. The Renovate config validator and script tests enforce native and
  nonstandard declarations. A new nonstandard declaration MUST add manager and regression coverage
  in the same change.
- Keep `pinDigests` enabled. The one exception is the OpenTofu group rule: its two version pins have
  no digest, and the digest lookup would drop the CI pin's update (see the custom managers
  paragraph below). Renovate MUST keep digest updates enabled and use the matched version's
  release timestamp when its datasource provides one. With
  `minimumReleaseAgeBehaviour: "timestamp-required"`, a digest update without that evidence remains
  pending. Do not use the publisher-controlled OCI `org.opencontainers.image.created` annotation as
  release-age evidence. The script test `Renovate enforces the repository-wide seven-day dependency
  cooldown` asserts `pinDigests` and that `digest`, `pin`, and `pinDigest` remain enabled.
- Look up a GHCR image through a custom datasource that reads GitHub's container package API, which
  gives each version its push time and manifest digest. Renovate's docker datasource has release
  timestamps only for Docker Hub, so a GHCR image looked up through it never passes the cooldown.
  The script test `Renovate looks up GHCR images through a feed with release timestamps` asserts
  this; see [ADR 0124](../adr/0124-look-up-betterleaks-through-the-github-package-feed.md).
- Look up an MCR image through a custom datasource that reads the Microsoft Artifact Registry tag
  catalog. Its `lastModifiedDate` is the time MCR last pushed the tag, and its `digest` is the tag's
  current digest. The script test `Renovate looks up MCR images through the catalog's push times`
  asserts this; see [ADR 0125](../adr/0125-read-mcr-push-times-for-the-dotnet-sdk-image.md).
- Look up a `gcr.io/oss-fuzz-base` image through a custom datasource that reads Artifact Registry's
  version list. OSS-Fuzz rebuilds these images daily, so the digest a tag points to is never seven
  days old. The registry keeps every build with its push time, and the datasource offers the newest
  build of the pinned tag's lineage pushed at least seven days ago as a release named after that
  tag. Renovate then replaces only the digest. A new build passes the cooldown every day, so a
  package rule scoped to these datasources limits their pull requests to the `lockFileMaintenance`
  window, Friday `* * * * 5`. The script test `Renovate offers each OSS-Fuzz base
  image's newest v1 build past the cooldown` asserts this; see
  [ADR 0126](../adr/0126-offer-the-newest-oss-fuzz-build-past-the-cooldown.md).
- BetterLeaks image updates automerge like other non-major updates, gated by the required check
  `pinned-betterleaks-image`. It runs the base branch's scanner with the image the pull request
  pins, because the `private-context` job scans with the base branch's image and would never run a
  new BetterLeaks rule before merge. Keep that check in the `Required merge checks` ruleset. The
  script test `BetterLeaks image updates automerge only after a scan with the image they pin`
  asserts the workflow side; see [ADR 0124](../adr/0124-look-up-betterleaks-through-the-github-package-feed.md).
- .NET SDK image updates automerge like other non-major updates, gated by the required check
  `pinned-powershell-image`. When a pull request changes `scripts/pwsh-docker.sh`, the check runs
  `scripts/check-pwsh-docker`, which starts the PowerShell installer dry runs and option tests in the
  image the pull request pins. The `test` job skips those tests and `windows-powershell` runs the
  runner's own `pwsh`, so no other check starts the image. Keep the image pinned only in that
  wrapper, because the check watches no other file, and keep the check in the `Required merge
  checks` ruleset. The script test `.NET SDK image updates automerge only after PowerShell tests
  through the image they pin` asserts the workflow side; see
  [ADR 0127](../adr/0127-run-powershell-tests-on-the-pinned-dotnet-sdk-image.md).
- Apply a seven-day minimum release age to ordinary dependency updates. Renovate security updates
  retain their documented cooldown bypass so disclosed vulnerabilities can be fixed immediately.
- Apache artifacts (`org.apache.**` on the maven datasource) wait 10 days. Renovate dates a Maven
  release by its POM's `Last-Modified` time on Maven Central, which for Apache projects is the
  staging upload before a release vote that normally runs at least 72 hours. This is the only package rule that may
  set `minimumReleaseAge`, and only to lengthen the wait. If the repository adds an Apache artifact
  with a group outside `org.apache`, add the group to the rule. The script test `Apache artifacts
  wait longer than the global cooldown, because Renovate dates them before the release vote`
  asserts the rule; see [ADR 0165](../adr/0165-wait-10-days-for-apache-artifacts.md).
- The seven-day release age MUST hold on every path that can move a version, including the paths
  Renovate does not resolve itself. Renovate's `minimumReleaseAge` governs the updates Renovate
  computes; it does not govern `lockFileMaintenance`, which runs the package manager and commits
  whatever that resolves. `pnpm-workspace.yaml` therefore sets `minimumReleaseAge: 10080`, the same
  seven days expressed in minutes, and pnpm refuses at resolution time to select a version younger
  than that cutoff. The script test `The lockfile refresh path enforces the same seven-day cooldown`
  derives the pnpm value from `renovate.json` and fails if the two ever disagree.
- Keep `lockFileMaintenance` enabled on a weekly Friday schedule with automatic merge. Renovate
  and `vulnerabilityAlerts` reach only the declarations a manifest names, so an advisory against a
  package that exists only inside a lockfile stays open until that lockfile is regenerated. The
  refresh is its own pull request and merges only after required checks pass, and the package
  manager holds the release-age line the refresh would otherwise cross; see
  [ADR 0077](../adr/0077-refresh-lockfiles-on-a-schedule.md). The script test `Renovate refreshes
  lockfiles on a schedule so transitive advisories are fixed` asserts the rule.
- Keep pnpm's `pmOnFail: ignore` while GitHub's static dependency-graph parser cannot read pnpm 12's
  leading package-manager environment document. This preserves a single-document project lockfile
  so vulnerability alerts continue to see transitive dependencies. Because that setting disables
  pnpm's internal version switch, keep `packageManager` exact and give every CI job that runs pnpm a
  SHA-pinned `pnpm/action-setup` step, after `actions/setup-node` and with no `version` input, so it
  installs that same version. Do not use Corepack in CI: Node.js 26 no longer ships it. The script
  test `pnpm keeps GitHub's dependency graph readable while every CI job installs its exact pin`
  asserts the complete contract; see [ADR 0077](../adr/0077-refresh-lockfiles-on-a-schedule.md).
- Automatic merge MUST occur only through a pull request after required checks pass. Major updates,
  Quarkus migrations, generated source changes, and vendored guidance remain review-required under
  their owning rules. The `Required merge checks` ruleset on the default branch enforces the
  required checks, linear history, and thread resolution, and the script test `major update pull
  requests require manual merge` asserts the major-update policy.
- HyperFrames, which renders the README demo, merges through Renovate's own automerge after the
  `readme-demo-render` check of the `HyperFrames Renovate automation` workflow passes. Its exact
  version lives only in `scripts/readme-demo-hyperframes.ts`, which a Renovate regex manager owns;
  the render manifest records the version that rendered the committed media and hashes the pin
  with that version normalized, so a version-only update passes the freshness check, and the check renders the demo with
  the proposed version in CI and compares it with the README video attachment without committing. Never
  refresh `docs/demo/render-manifest.json` without a render. The HyperFrames package rule keeps
  `platformAutomerge: false` until the owner makes `readme-demo-render` a required check, because
  GitHub's native auto-merge waits only for required checks; `scripts/readme-demo-hyperframes.test.ts`
  asserts it. Majors keep the `major update` label and manual merge. See
  [ADR 0149](../adr/0149-check-hyperframes-updates-by-rendering-in-ci.md),
  [ADR 0093](../adr/0093-renovate-updates-hyperframes.md) and
  [docs/demo/README.md](../demo/README.md#updating-hyperframes).
- Replace the README's uploaded demo video only when the `readme-demo-render` check, or a manual
  render's `README video:` line, says `re-upload the README video attachment`. The workflow then
  labels the pull request `needs-maintainer-review`, and the steps live in one place,
  [What needs a person](../demo/README.md#updating-hyperframes). An agent can upload the video with
  `gh pr edit --attach`, but README readers will see the difference, so an agent asks the maintainer
  instead of merging.
  When a version-only CI render says `keep the existing README video attachment`, it commits no
  generated media. Eligible Renovate updates merge with the existing attachment; major updates
  still require manual merge. A manual render with that verdict needs no upload, but composition
  changes still require fresh committed media and a render manifest.
  `scripts/readme-demo-visual-change.test.ts` checks the threshold
  against the measured noise and a one-word caption change; `scripts/readme-demo-hyperframes.test.ts`
  requires the Renovate notes to quote both verdicts, the check, the label, the three generated
  files and the guide section; `scripts/render-hyperframes-update.test.ts` covers the embed
  checks, both comparisons with the attachment and the incomplete outcomes. Pull-request review of a manual render checks that the
  PR states the verdict, that it compared with `main`, and that no agent merged past a re-upload
  verdict or asked for an upload after a keep verdict. See
  [ADR 0133](../adr/0133-re-upload-the-readme-video-only-after-a-visible-change.md).
- A security override imports the patched dependency BOM in `pom.xml` ahead of the Quarkus BOM
  while the Quarkus BOM manages a vulnerable release. Its comment names the advisory, the tracking
  issue, and the removal condition, and `SecurityOverrideExpiryTest` gets an entry whose ranges
  cover every advisory for the guarded artifact. List each advisory's range, or leave out one that a
  listed range contains in full. That test fails once the Quarkus BOM manages a release outside
  every listed range, so the override goes with the Quarkus upgrade that makes it unnecessary. It
  also fails when the import no longer precedes the Quarkus BOM or pins a release inside a listed
  range. The Jackson 3 override also has an `allowedVersions` hold below 3.2 in `renovate.json`,
  because the Quarkus BOM manages Jackson 3 on the 3.1 line and Renovate would otherwise offer
  3.3. The hold goes with the override, and the script test `Renovate keeps the Jackson 3 security
  override on the Quarkus BOM's 3.1 line` fails when they disagree.
- Keep Quarkus BOM, Maven plugin and `com.networknt:json-schema-validator` major upgrades in one
  Renovate group. The handler passes Jackson nodes from Quarkus to the validator. Both must use
  the same Jackson API. Review the migration guide and run the tool argument and YAML tests
  before merging. See [ADR 0088](../adr/0088-validate-dynamic-tool-arguments-with-json-schema.md).
- This public repository groups dependencies by release or compatibility contract. Unrelated
  non-major updates have separate pull requests and no weekly update schedule. The one exception
  is the `gcr.io/oss-fuzz-base` digest updates above, which would otherwise open a pull request
  every day. No other package rule and no top-level setting may add a schedule
  (`lockFileMaintenance` keeps its own), and the OSS-Fuzz test fails if one does.
- Keep majors reviewed and separate from non-major updates. Keep the coordinated OpenRewrite
  group and the Quarkus, vendored-guidance, and HyperFrames review exceptions intact. A passing check MUST NOT
  enable automatic merging for a dependency whose rule requires manual review.
- For each direct dependency and build plugin, document its failure surface and the required check
  that detects a bad update. A dependency is eligible for automatic merge only when that evidence is
  a required check. The script test enforces complete coverage in
  [Dependency upgrade confidence](../testing/dependency-upgrade-confidence.md).
- Re-measure verification concurrency and cache behavior after material runner, toolchain, or suite
  changes. Choose the fastest repeatably passing configuration; do not trade away determinism or
  coverage for a higher worker count.

## Proving Renovate ownership

Before finishing a change that adds, updates, or removes a dependency or a tool version pin, run
Renovate's local extraction against the checkout and read which manager claimed the file. Use the
Renovate version the `renovate` job in `.github/workflows/ci.yml` pins, so the proof and the
validator agree:

```bash
LOG_LEVEL=info pnpm dlx --allow-build=core-js-pure --allow-build=dtrace-provider \
  --allow-build=protobufjs --allow-build=re2 --package renovate@<version from ci.yml> \
  renovate --platform=local --dry-run=extract --require-config=ignored
```

The "Extracted dependencies" block lists every manager, package file, and `depName`. A declaration
that does not appear there has no owner: add a built-in manager's file to its expected location,
or a regex custom manager in `renovate.json` plus a regression test in
`scripts/dependency-governance.test.ts`, and run the Renovate config validator (the `renovate` CI
job's command). The custom managers in `renovate.json` name the known nonstandard declarations,
each with its reason: the Spotless formatter version in `pom.xml`, the Tessl tile, the Renovate
validator, the commitlint versions, the container images in the `*-docker.sh` scripts, the
OSS-Fuzz base images, and the HyperFrames version. The built-in GitHub Actions manager owns the
OpenTofu version in the `posthog-infra` CI job, and a governance test pairs it with the mise pin
in `infra/posthog/mise.toml`. `renovate.json` groups the two so one pull request updates both, and
turns `pinDigests` off for them: neither pin has a digest, and the digest lookup for the CI pin
fails on OpenTofu's `v` tag prefix and drops its update. Enforcement: the validator in CI, the
governance tests in `pnpm run verify:scripts`, and this dry run cited in the pull request when a
declaration changed.

## References

- [Static analysis policy](static-analysis.md)
- [Testing](testing.md)
- [ADR 0008](../adr/0008-renovate-and-github-actions-hardening.md)
- [ADR 0124](../adr/0124-look-up-betterleaks-through-the-github-package-feed.md)
- [ADR 0125](../adr/0125-read-mcr-push-times-for-the-dotnet-sdk-image.md)
- [ADR 0126](../adr/0126-offer-the-newest-oss-fuzz-build-past-the-cooldown.md)
- [ADR 0127](../adr/0127-run-powershell-tests-on-the-pinned-dotnet-sdk-image.md)
- [ADR 0133](../adr/0133-re-upload-the-readme-video-only-after-a-visible-change.md)
