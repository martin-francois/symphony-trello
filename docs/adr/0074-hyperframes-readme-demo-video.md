---
status: accepted
date: 2026-07-19
decision-makers: [François Martin, Codex]
consulted:
  - "[Polished README demo video issue](https://github.com/martin-francois/symphony-trello/issues/504)"
  - "[Earlier Remotion-based demo PR #503](https://github.com/martin-francois/symphony-trello/pull/503)"
  - "[Earlier Remotion-based demo PR #502](https://github.com/martin-francois/symphony-trello/pull/502)"
  - "[HyperFrames repository](https://github.com/heygen-com/hyperframes)"
  - "[Remotion license](https://www.remotion.dev/docs/license)"
  - "[MDN codec selection guidance](https://developer.mozilla.org/en-US/docs/Web/API/WebCodecs_API/Codec_selection)"
  - "[GitHub attachment limits and codec guidance](https://docs.github.com/en/get-started/writing-on-github/working-with-advanced-formatting/attaching-files)"
informed: [Future maintainers, Contributors]
---

# Render the README Demo Video With HyperFrames From Real UI Captures

How the HyperFrames version is pinned and updated is amended by
[ADR 0093](0093-renovate-updates-hyperframes.md). The version lives in one Renovate-managed file,
`scripts/readme-demo-hyperframes.ts`, which is hashed with its version literal normalized
([ADR 0149](0149-check-hyperframes-updates-by-rendering-in-ci.md)).

[ADR 0176](0176-show-each-handoff-in-the-readme-demo-with-color.md) replaces the visual design, the
board drawn over captures, the reading hold before each action, and the encoding settings (30 frames
per second, a single encode by HyperFrames, and the 6 MiB lower bound). The choice of HyperFrames,
the real captures, and the freshness manifest are unchanged. The video is no longer silent.

## Context and Problem Statement

The README needs a polished, silent demo video and poster that show the real workflow: a Trello
card moves through the board lists, Codex implements the task, a GitHub pull request is reviewed
and merged, and the card reaches `Done`. The video must be regenerable from committed source with
one command, must use only free and open-source tooling, must use real Trello and GitHub UI as the
primary visual source, and must stay small and readable enough for a README. CI must also fail when
a render input changes without regenerated video and poster artifacts.

Which code-first video stack should render the demo, where should the captured UI come from, and how
should CI detect stale rendered artifacts?

## Decision Drivers

* Every video-generation dependency must be free and open source; no paid, hosted, or
  source-available-only tooling in the regeneration path.
* The durable artifact is code: changing captions, timing, or crops must be a source edit plus a
  render command, not manual video editing.
* Real Trello and GitHub UI captures are the primary visual source, not stylized mockups.
* The result must be verifiable: automated layout/contrast/motion checks plus frame snapshots
  for visual review.
* The render must be regenerable from a Git working tree on a fresh machine with Git, Node, Docker,
  FFmpeg, and pnpm.
* The required CI gate must detect source/artifact drift without adding a full Docker video render
  to every pull request.

## Considered Options

* HyperFrames composition (HTML + Web Animations API) rendered by the HyperFrames CLI
* Remotion (React/TypeScript) composition, continuing the earlier attempts
* Revideo or Motion Canvas (MIT-licensed TypeScript animation frameworks)
* Hand-written FFmpeg filter graphs over the captures

For artifact freshness, the considered options are:

* A committed manifest that binds every render input to both generated artifacts with SHA-256
* A fresh Docker render in CI followed by byte comparison
* Git timestamps or a manually maintained list of watched files

For delivery encoding, the considered options are:

* H.264 with constant-quality rate control
* H.264 with a fixed target bitrate
* H.265/HEVC in an MP4 container

## Decision Outcome

Chosen option: "HyperFrames composition rendered by the HyperFrames CLI", because it is the only
candidate that is both fully open source (Apache-2.0) and actively maintained as a
render-from-code pipeline, it was explicitly requested for this implementation, and its built-in
gates (`lint`, `check` with layout/motion/contrast audits, `snapshot`) give the demo automated
verification the other options would need custom tooling for.

Two consequences of that choice are part of this decision:

* The composition is plain HTML/CSS/JS (HyperFrames' native format) instead of the TypeScript
  source the original issue sketched for a Remotion-style stack. The TypeScript surface is the
  render/verification script `scripts/render-readme-demo.ts`; the scene timing and animation
  logic live in `docs/demo/index.html`.
* Animations use the native Web Animations API adapter, not HyperFrames' default GSAP runtime.
  GSAP is free but not open source (custom Webflow license, not OSI-approved), and dropping it
  also removes the render-time CDN script dependency, so a render needs no network access beyond
  fetching the pinned CLI.

The visual source stays the committed, already-sanitized captures of the real disposable demo run
(real Trello board, real Codex run, real GitHub PR review/rework/merge) that the earlier Remotion
attempts produced. This environment has no Trello credentials, and those captures are real product
UI from a real run, which is exactly what the issue asks for; re-recording would add risk without
adding authenticity. The still captures are composited with a code-rendered moving card, and the
two Trello lists involved in each move are re-rendered in code over the capture so placeholders,
list growth and shrink, and counter changes animate the way Trello animates them between the
captured states. The Done list, which the capture cuts off at the right edge, is code-rendered in
full where the story needs it; the completion of its two truncated background card titles is
documented in [docs/demo/README.md](../demo/README.md).

Artifact freshness uses a committed `docs/demo/render-manifest.json`. The manifest records the
automatically discovered render-input paths, one digest over their paths and contents, and separate
digests for the MP4 and poster. `scripts/render-readme-demo.ts` writes it only after rendering and
all media validation succeeds. The normal script-test CI job recomputes the same values and fails on
any mismatch. The input discovery covers committed and non-ignored untracked files under
`docs/demo/`, except contributor documentation, font licenses, and the manifest itself. It also
includes the render and manifest scripts, so render-setting changes require regeneration.
`.gitattributes` is also an input and requests LF checkout bytes for demo files and render scripts.
The source digest uses Git-canonicalized blob identities instead of raw working-tree bytes, so it
also remains stable in an existing Windows checkout that still contains CRLF files.
The render script copies every composition input into an immutable temporary directory while hashing
the same read bytes, renders from that snapshot, and requires the working tree to match after media
validation. Container input and output are staged outside the checkout; SELinux hosts label only that
temporary render directory. An edit made during rendering therefore cannot be paired with stale
output, even when the edit is restored before rendering finishes, and a failed container render does
not overwrite the committed media.

The committed video remains H.264, but rendering uses CRF 26 instead of a fixed 1 Mb/s target.
Constant-quality rate control spends fewer bits on the demo's long static UI holds while preserving
more detail during motion. The render script requires the result to exceed 6 MiB and stay below
10 MB. HyperFrames accepts integer CRF values; direct renders measured 10.4 MB at CRF 25 and
9.2 MB at CRF 26, so CRF 26 is the highest-quality supported setting below the limit.
GitHub limits free-plan video attachments to 10 MB and recommends H.264 for maximum compatibility.
The README inline player uses the attachment URL created by dragging the MP4 into GitHub's editor,
so an artifact at or above that upload ceiling cannot be published through this workflow. The upper
bound therefore uses decimal megabytes. H.265/HEVC offers better compression, but MDN's codec
guidance documents significant browser-support gaps outside Apple platforms. A README video
provides no codec-fallback source, so HEVC is not the delivery format.

CI does not re-render and compare the MP4 byte for byte. HyperFrames' Docker image uses mutable
upstream browser and system packages, so fresh renders are not guaranteed to be byte-identical, and
a multi-minute Docker render would make the required CI path slower. Git timestamps are not
preserved reliably across clones, and a manually maintained watch list would create the same omission
risk this check is intended to remove.

### Consequences

* Good, because the whole regeneration path is FOSS: HyperFrames (Apache-2.0), its Docker renderer
  with Chromium and FFmpeg, and browser-native animations.
* Good, because `hyperframes check` gates layout overflows, WCAG contrast, frozen frames, and
  motion assertions (`docs/demo/index.motion.json`) on every re-render.
* Good, because the CLI version is pinned to an exact release in
  `scripts/readme-demo-hyperframes.ts`, so future renders use the same HyperFrames behavior.
* Good, because CRF 26 keeps the 136.5-second 1080p video below 10 MB without changing its H.264
  browser-compatibility profile.
* Good, because required CI fails deterministically when render inputs or either committed artifact
  drift from the successful render manifest.
* Bad, because the composition is not TypeScript, so `pnpm run check:scripts` type-checks only
  the render script, not the scene code; the HyperFrames linter and browser checks cover the
  composition instead.
* Bad, because board movement between still captures is reconstructed overlay code that must
  match Trello's visual behavior; the geometry constants in `docs/demo/index.html` document the
  measured capture layout, and snapshots must be re-reviewed when captures change.
* Bad, because HyperFrames builds its versioned Docker renderer from mutable upstream system and
  browser packages. A fresh host is not guaranteed to produce byte-identical output, so the render
  script verifies the required format, duration, size, and representative text regions, and
  maintainers must review extracted frames before committing a regenerated video.

### Confirmation

`node scripts/render-readme-demo.ts` regenerates and verifies both assets with the Docker
renderer; it fails if the MP4 is not a single silent H.264 stream of the expected duration, does not
exceed 6 MiB, reaches 10 MB, or lacks dark text pixels in representative text-only regions. `node
scripts/readme-demo-hyperframes-cli.ts check` passes. The committed MP4 and poster match the composition
when re-rendered at the pinned CLI version. `pnpm run verify:scripts` recomputes
`docs/demo/render-manifest.json` and fails when the source digest, source-file list, video digest, or
poster digest differs.

## Pros and Cons of the Options

### HyperFrames composition (HTML + Web Animations API)

HyperFrames (Apache-2.0, by HeyGen) turns HTML/CSS compositions with `data-*` timing attributes
into deterministic MP4s using headless Chromium and FFmpeg. Compositions are previewed live and
audited with built-in lint/check/snapshot commands.

* Good, because Apache-2.0 covers the whole render pipeline with no usage thresholds.
* Good, because deterministic seek-based rendering plus built-in layout, contrast, and motion
  audits catch regressions automatically.
* Good, because no `package.json` or dependency install is needed in the repo; the pinned CLI is
  fetched on demand, matching this repository's rule against tool-only Node packages.
* Bad, because the composition language is HTML/CSS/JS rather than TypeScript, so type checking
  does not cover scene code.
* Neutral, because it is young (2026) but very actively maintained with a large contributor base.

### Remotion (React/TypeScript)

Remotion renders React components to video, as used by the earlier `docs/readme-demo-antigravity-polish`
attempts.

* Good, because scenes are TypeScript and the earlier attempts prove the approach works.
* Bad, because Remotion is source-available under a custom company license, not open source; the
  issue requires a free and open source stack, which makes this a first-order disqualifier.
* Bad, because the previous Remotion attempts accumulated exactly the polish problems this issue
  reopens, and they had no automated layout/contrast/motion gating.

### Revideo or Motion Canvas

MIT-licensed TypeScript animation frameworks; Revideo forked Motion Canvas to add headless
`renderVideo()` rendering.

* Good, because MIT license and TypeScript scene code.
* Bad, because Revideo's maintainers have publicly shifted to a commercial product and upstream
  development has stalled, which is a poor foundation for a long-lived repo asset.
* Bad, because Motion Canvas alone has no first-class headless render path, and neither ships
  automated layout/contrast verification.

### Hand-written FFmpeg filter graphs

Compose the captures, captions, and movement directly with FFmpeg `filter_complex` expressions in
a shell script.

* Good, because it adds no framework dependency at all.
* Bad, because caption layout, easing, cursor motion, and list patches in filter-graph syntax are
  effectively unmaintainable and unreviewable compared to HTML/CSS.
* Bad, because there is no preview or audit tooling; every change needs a full render to see.

### Committed SHA-256 render manifest

The render command records the automatically discovered input set and cryptographic hashes for the
inputs, MP4, and poster. The existing script-test CI job recomputes and compares those values.

* Good, because source additions, deletions, renames, content changes, and direct artifact changes
  all fail the same fast CI test.
* Good, because the check adds no dependency and does not run Chromium, Docker, or FFmpeg in CI.
* Bad, because the manifest proves that committed files match the last successful local render; it
  does not make the non-byte-reproducible renderer deterministic.

### Fresh render and byte comparison in CI

Every pull request would render the full video in Docker and compare the result with the committed
MP4 and poster.

* Good, because the comparison directly exercises the production render path.
* Bad, because mutable browser and system packages can change encoded bytes without a source change.
* Bad, because rendering the multi-minute 1080p video would slow required CI substantially.

### H.264 with constant-quality rate control

The renderer gives every frame the quality target CRF 26 and varies the bitrate with visual
complexity.

* Good, because static UI holds need fewer bits than card movement and zooms.
* Good, because the output remains the most widely supported browser video codec.
* Bad, because output size can change when scene complexity changes, so the render script must
  enforce the 10 MB ceiling.

### H.264 with a fixed target bitrate

The renderer allocates an average 1 Mb/s across the complete video, independent of scene
complexity.

* Good, because duration predicts the output size closely.
* Bad, because it spends unnecessary bits on static UI and produced a 16.6 MiB artifact.

### H.265/HEVC in an MP4 container

The renderer would encode the same 1080p frames with H.265 and tag the MP4 for Apple playback.

* Good, because HEVC can preserve similar visual quality at a lower bitrate than H.264.
* Bad, because browser playback depends on the operating system and hardware outside Apple
  platforms, and a GitHub README cannot provide a second codec source as a fallback.

### Timestamps or a manual watch list

CI would compare file modification times or hash a fixed list of known composition files.

* Good, because either check is small and fast.
* Bad, because Git does not preserve useful source/render timestamps across clones.
* Bad, because a fixed list does not detect a newly added render input unless someone remembers to
  update the list.

## More Information

The demo project layout, re-render commands, and the capture provenance/masking notes live in
[docs/demo/README.md](../demo/README.md). The suggestion to weigh Remotion and HyperFrames equally
came from [GitHub issue #504](https://github.com/martin-francois/symphony-trello/issues/504); the
maintainer then explicitly selected HyperFrames during implementation.
