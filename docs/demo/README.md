# README demo video

This [HyperFrames](https://github.com/heygen-com/hyperframes) project renders the README hero
video and poster. A Trello board drawn in code carries the story, and captures of a real disposable
Trello-to-GitHub run show the evidence:

- `docs/assets/demo.mp4` (H.264 with AAC sound)
- `docs/assets/readme-demo-poster.png`
- `docs/demo/render-manifest.json` (render-input and artifact checksums)

The whole render stack is free and open source: HyperFrames is Apache-2.0, the composition is
plain HTML/CSS with native Web Animations API motion (no GSAP, no CDN scripts), and encoding uses
FFmpeg. See [ADR 0074](../adr/0074-hyperframes-readme-demo-video.md) for why HyperFrames was
chosen over Remotion and the other candidates, and
[ADR 0176](../adr/0176-show-each-handoff-in-the-readme-demo-with-color.md) for the visual design.

## Visual design

| Rule | How the composition applies it |
| --- | --- |
| Tasks are written on screen. | The task and the four later tasks appear key by key with a caret, in the place where a person types them in Trello. |
| The color says who acts. | `data-actor` on each scene picks the field: yellow for you, violet for Symphony, green for Codex, dark for the closing frame. |
| Every handoff is visible. | When a card is dropped, the next color floods the frame from the point of the drop. |
| Frame 0 is the thumbnail. | The README player shows it until someone presses play, so it is a finished poster. |
| The last frame says what to do next. | It sends the viewer to Quick Start in the README, because nobody can copy a command from a video. |
| People and automation move cards differently. | A cursor drags the card for you. An outline in the color and with the name of `Symphony` or `Codex` marks an automatic move. Symphony moves a card to `In Progress`, and Codex makes the later moves. |
| Text stays readable on a phone. | One short headline per scene at 112 pixels, with at least 7:1 contrast on its field. |
| No gradients. | They show visible bands in the encoded video. All fields and arcs are solid colors. |

## Re-rendering

Requirements: a Git working tree, Git on `PATH`, Node.js 22.18+, Docker, FFmpeg with `ffprobe`, and
pnpm. The HyperFrames CLI is fetched on demand at the version pinned in
`scripts/readme-demo-hyperframes.ts`, and rendering uses its Docker environment so the production
browser has the system font support needed to load the bundled fonts.
No `package.json` or install step is needed here. The script validates the Git requirement before it
starts the Docker render.

Render and verify both assets in one step from the repository root:

```bash
node scripts/render-readme-demo.ts
```

The script runs the composition checks and renders a near-lossless master at 60 frames per second.
FFmpeg then compresses the master with a slow preset at constant-quality CRF 27 and adds the
soundtrack from `assets/soundtrack.m4a` without encoding it again. The script extracts the poster
frame from the master. It fails if the soundtrack and the film differ in length by more than 0.1
seconds, or if the MP4 is not one H.264 and one AAC stream of the expected length, does not exceed 4 MiB, reaches GitHub's 10 MB free-plan video-attachment limit,
or has missing text in its first frame, in representative captions, or in the closing message. After
every check passes, it updates `render-manifest.json` with the exact
render-input file list and SHA-256 values for the inputs, MP4, and poster. It also fails instead of writing the manifest when any input
changes while the render is running. HyperFrames reads an immutable temporary snapshot populated
from the same file reads used to calculate the source state, so even an edit that is restored before
the render finishes cannot affect the artifact without affecting its recorded state. Container input
and output stay in a system temporary directory until media validation passes; on SELinux hosts the
script labels only that directory for the renderer, leaving the checkout's security labels unchanged.
The container reads that snapshot through a read-only mount. HyperFrames also wants to record each
render inside the project, so `scripts/readme-demo-docker/docker` gives the container an in-memory
directory for that record. See
[ADR 0173](../adr/0173-give-the-demo-renderer-an-in-memory-state-directory.md).
It also compares the new MP4 with the committed one and reports whether the README attachment needs
replacing. See [Updating the inline README video](#updating-the-inline-readme-video).

The normal `pnpm run verify:scripts` CI gate recomputes that manifest. It fails when a composition,
capture, font, render configuration, render script, MP4, or poster changes without running the
render command and committing all three generated files; the HyperFrames version is recorded, not
hashed, so a newer pin alone keeps the gate green (see [Updating HyperFrames](#updating-hyperframes)). It also fails when the committed MP4 is
not strictly below GitHub's video-attachment limit, `GITHUB_VIDEO_ATTACHMENT_LIMIT_BYTES` in
`scripts/readme-demo-manifest.ts`. This ceiling exists
because [GitHub limits video attachments to 10 MB for repositories owned by users or organizations
on its free plan](https://docs.github.com/en/get-started/writing-on-github/working-with-advanced-formatting/attaching-files),
and uploading such an attachment supplies the URL used by the inline README player. Documentation
and font license files are excluded because they do not affect rendered pixels. The manifest also
covers `.gitattributes`, which requests LF checkout bytes for demo inputs and render scripts.
Hashing uses Git's canonical blob content, so an existing Windows checkout with CRLF files produces
the same digest as CI.

## Updating the inline README video

GitHub serves an inline README video from an uploaded attachment URL, not directly from the MP4 in
the repository. Replacing that attachment is a separate step after the render, so the render command
tells you whether it is needed. After its checks pass, it compares the new MP4 with
`docs/assets/demo.mp4` as committed at `HEAD` and prints one of these lines:

- `README video: keep the existing README video attachment (no visible change, ...)`. No frame
  differs visibly from the committed video, and the soundtrack is the same. Commit the generated
  files and leave `README.md` as it is. The attachment then shows the previous render, which looks
  the same.
- `README video: re-upload the README video attachment as docs/demo/README.md describes (...)`.
  At least one region of one frame differs visibly, the soundtrack changed, the two videos differ in
  size, frame rate, or frame count, or the compared commit has no video. Replace the attachment as described below.

The comparison splits every frame into tiles of 120 by 120 pixels and computes FFmpeg's SSIM, a
similarity score from 0 to 1, for each tile in each frame. A change is visible when any tile scores
below 0.95. `scripts/readme-demo-visual-change.ts` defines both numbers.
[ADR 0133](../adr/0133-re-upload-the-readme-video-only-after-a-visible-change.md) records the
measured re-render noise, a measured one-word caption change, and why whole-frame SSIM was not
enough. If the comparison itself fails, the render keeps the new media and asks for an upload.

The comparison reads the video from a commit, not from the working tree, so running the render twice
before committing compares both runs with the same video. Compare with `main` when `HEAD` already
holds a newer render, for example after rebasing a branch that has a render commit:

```bash
node scripts/render-readme-demo.ts --compare-with origin/main
```

The README attachment can be older than the video on `main`: every render merged with the `keep`
verdict leaves the previous attachment in place, so several small steps can add up between the
attachment and `main`. The HyperFrames Renovate check therefore compares with the attachment
itself. To run the same comparison by hand, download the URL on the first non-blank line after the
`<!-- readme-demo-video -->` comment in `README.md` and compare the new render with it:

```bash
curl -fL --proto =https --proto-redir =https -o /tmp/readme-attachment.mp4 <attachment URL>
node scripts/readme-demo-compare-videos.ts /tmp/readme-attachment.mp4 docs/assets/demo.mp4
```

Anyone who opens a pull request can replace the attachment, in one of two ways.

**With GitHub CLI.** Agents use this way whenever they have write access to the repository, which
`--attach` requires. It needs GitHub CLI 2.99.0 or newer, the first version with
[`--attach`](https://github.blog/changelog/2026-09-01-github-cli-media-in-issues-pull-requests-and-comments/).
Do not send the file to GitHub's upload address yourself to keep it out of the pull request: GitHub
does not document that address, so it can change without notice.

1. Push the committed `docs/assets/demo.mp4` to the pull-request branch, then attach the same file
   to the pull request. GitHub CLI adds the video to the end of the description:

   ```bash
   gh pr edit <number> --attach docs/assets/demo.mp4
   gh pr view <number> --json body --jq .body | grep -o 'https://github.com/user-attachments/assets/[^ )"]*'
   ```

2. Download the new URL as shown above and check with `cmp` that it is the committed file. A new
   attachment can return 404 to a download without a login for the first minutes, as on 2026-12-27
   for about five minutes. Wait until it works, because the `readme-demo-render` check downloads it
   the same way.
3. In `README.md`, replace the URL on the line after the `<!-- readme-demo-video -->` comment. Keep
   the comment; the HyperFrames Renovate check reads the first non-blank line after it through
   `scripts/readme-demo-embed`, `script-tests` fails without it, and the old URL must not stay
   anywhere in `README.md`.
4. Commit and push the README edit. For a HyperFrames update, commit it to the Renovate branch, so
   the `readme-demo-render` check sees the new URL on the pull request.
5. Open the README on the branch and confirm that GitHub shows the URL as an inline video player and
   that playback works.

**By hand in the browser.** This works without write access and without GitHub CLI. Commit and push
`docs/assets/demo.mp4`, open `README.md` on the pull-request branch in GitHub's web editor, delete
the old URL and
[drag the MP4 onto that line](https://docs.github.com/en/get-started/writing-on-github/getting-started-with-writing-and-formatting-on-github/basic-writing-and-formatting-syntax#uploading-assets)
instead. GitHub inserts the new URL. Check the download as in step 2, commit the edit to the
pull-request branch, then check the playback as in step 5. An agent without write access asks the
person it works for to do this part.

The uploaded file MUST remain strictly below `GITHUB_VIDEO_ATTACHMENT_LIMIT_BYTES` in
`scripts/readme-demo-manifest.ts`; a file of exactly that size fails the render and CI checks.

Words and action share the screen, so a scene lasts as long as the slower of the two needs. Each
scene declares its designed length in `data-duration`. The two reading rates are named constants in
`index.html`: the normal rate, and a slower reflective rate for scenes that ask the viewer to think
about a review or an approval. Elements marked with `data-reading-copy` supply the word count of the
captions. `data-extra-words` on a scene adds the other words a viewer has to read there: on cards, in
windows, and in the marked parts of captures. Leave out code such as branch names, paths, and
commands, and an "and" between two commands: viewers recognize code at a glance and do not read it
word by word. Update that number when such a text changes. A scene whose words need more time than
its designed length grows to fit. Every later scene and the whole film shift with it, because all
animations are placed relative to the start or end of a scene.

For iterating on the composition, run the pinned CLI in this directory from the repository root.
The wrapper reads the version from `scripts/readme-demo-hyperframes.ts`, so these commands never go
out of date:

```bash
node scripts/readme-demo-hyperframes-cli.ts lint      # fast static feedback
node scripts/readme-demo-hyperframes-cli.ts check     # full browser gate (layout, motion, contrast)
node scripts/readme-demo-hyperframes-cli.ts preview   # live preview in the browser
ffmpeg -i docs/assets/demo.mp4 -ss 30.5 -frames:v 1 /tmp/demo-frame.png
```

Extract review stills from the rendered MP4 so they use the same browser and font render as the
committed video.

### Accepted check findings

`check` still reports the findings below. They were reviewed in the rendered video on 2026-12-27 and
are intentional. Treat any other finding as a possible defect: look at the frame it names before you
change the composition or add a row here.

| Finding | What the frames show | Why it stays |
| --- | --- | --- |
| `text_below_floor` for the comment count on the task card | The count is 24 pixels high while three lists are in view. Frame 1 below. | It is part of the real card. No caption refers to it. |
| `line_unread` for the typed texts | The title, the description, and the tasks on the phone appear key by key. Frame 2 below. | Each key is an element of its own, so the check counts every letter as a word. `data-extra-words` counts the real words. |
| `film_silent` and `audio_none` | Not visible. | HyperFrames renders the picture only. The render script adds the soundtrack afterwards. |
| `composition_file_too_large`, `timeline_track_too_dense`, and `nested_structure_needs_subcomposition` | Not visible. | The composition is one file on purpose. See [Structure](#structure). |
| `info` findings such as `canvas_overflow` and `container_overflow` | Lists continue beyond the frame, and each headline word rises out of its own clipped box. | The camera shows a part of the board, and the clipping is the text animation. |

The colored fields are marked with `data-layout-ignore`, so `check` does not report the background
arcs behind the captions as crossing lines. The arcs differ from their field by a contrast of about
1.1:1.

![Two frames of the demo: the task card dragged back to Ready for Codex, and the description being typed into the open card](../assets/readme-demo-accepted-findings.webp)

The frames are from `docs/assets/demo.mp4` at 40.8 and 8.5 seconds.

## Soundtrack

`soundtrack/soundtrack.py` synthesizes the music and all sound effects with Python 3 and numpy. It
uses no samples, so there are no third-party audio licenses. GitHub starts README videos muted, so
the film has to be understandable without sound, and the sound must not add information.

`soundtrack/cues.json` holds the times of the typed keys, card moves, windows, and scenes. The
composition provides them as `soundCues`. Make the soundtrack again after every change that moves
something in the film. The render notices only a different length, not a card that lands earlier.

1. Start the preview (see above), open the composition in the browser, and run this in the browser
   console. Save the clipboard as `soundtrack/cues.json`:

   ```js
   copy(JSON.stringify(soundCues, (_, value) =>
     typeof value === "number" ? Number(value.toFixed(3)) : value, 1))
   ```

2. Update `soundtrack/extra-cues.json` when an easing curve or offset named there changes.
3. Create and encode the soundtrack from the repository root:

   ```bash
   python3 docs/demo/soundtrack/soundtrack.py docs/demo/soundtrack/cues.json /tmp/soundtrack.wav
   ffmpeg -y -i /tmp/soundtrack.wav -c:a aac -b:a 96k docs/demo/assets/soundtrack.m4a
   ```

4. Listen to the result together with the film. `MUSIC_LEVEL` and `EFFECTS_LEVEL` in the script set
   the balance.

## Updating HyperFrames

`scripts/readme-demo-hyperframes.ts` is the only file that names the HyperFrames version. The render
script and the CLI wrapper above import it, and the CLI version also selects the Docker renderer
image. A regex manager in `renovate.json` reads the same line, so Renovate opens an update pull
request with the `hyperframes` label once a release has passed the repository's seven-day release
age.

The version file is hashed as a render input with its version literal normalized:
`render-manifest.json` records the version that rendered the committed media as
`hyperframesVersion`, and the freshness check accepts a pinned version that is the recorded one or
newer. A Renovate update therefore passes `script-tests` without a render commit, and the committed
media are rendered with an older version than the pin until the next render for a composition
change. Any other change to the version file, or to any other render input, still fails the check
until a render is committed. Do not edit `render-manifest.json` by hand to make the check pass: the
manifest would then claim that media from an older render came from the current inputs.

The `readme-demo-render` check of the `HyperFrames Renovate automation` workflow decides the
update instead ([ADR 0149](../adr/0149-check-hyperframes-updates-by-rendering-in-ci.md)). On a
same-repository `renovate/hyperframes` pull request by Renovate it renders the README demo with
the proposed version and discards the result. The baseline is the README attachment, the video
README readers see, which the check downloads (GitHub serves a public repository's attachments
without authentication):

- First, the README demo embed: in `README.md` on `main` and on the pull request, the first
  non-blank line after the `<!-- readme-demo-video -->` comment must be a `user-attachments` URL.
  Without it on `main`, the check fails before rendering and says so. When the pull request
  changes that URL, `main`'s URL must be gone from `README.md` and the file GitHub serves at the
  new URL must be the committed `docs/assets/demo.mp4` byte for byte; that new attachment is then
  the baseline.
- While the pull request keeps `main`'s `docs/assets/demo.mp4`, the usual Renovate update, the
  render is compared with the attachment
  (`node scripts/readme-demo-compare-videos.ts`, the same comparison as a local render). If it looks
  and sounds the same, the check passes and Renovate merges once every check is green. Nothing is pushed to the branch.
- Once the pull request commits its own `docs/assets/demo.mp4`, the render must reproduce that
  committed video, and the committed video is compared with the attachment. If they look and sound
  the same, no new attachment is needed. Otherwise the check passes only after the committed video
  is uploaded and its URL is on the embed line.

Every part holds: the check passes. Otherwise it fails and says which part is missing.

A render takes about 15 minutes on a hosted runner, and a newer version or a rebase renders again.

What needs a person:

- **The check fails with `re-upload the README video attachment`.** The new render looks or sounds
  different from the README attachment. The workflow adds the `needs-maintainer-review` label and a
  comment; the run log names what differs: the soundtrack, or the frame and tile position of the
  lowest score. Render by hand as described next and compare the sound, or stills around that frame,
  with the attachment, downloaded as shown in
  [Updating the inline README video](#updating-the-inline-readme-video). If the change is wanted:
  1. Commit the three generated files to the Renovate branch and push.
  2. If the new video looks or sounds different from the attachment, which the check reports,
     replace the README inline video on that branch as described in
     [Updating the inline README video](#updating-the-inline-readme-video), committing the
     `README.md` edit to the Renovate branch, not to `main`. A committed video that looks and
     sounds the same as the attachment, for example after a composition fix with no visible effect,
     needs no upload.
  3. Wait for the check to pass on the new head: it requires the reproduced video and, after a
     change that people can see or hear, the new attachment, and its comment names whichever part is
     still missing.
  4. Merge the pull request by hand. Renovate does not merge a branch a person pushed to, and the
     metadata check needs the pull request template sections in the body
     ([GitHub issue #1185](https://github.com/martin-francois/symphony-trello/issues/1185)).

  If the change is not wanted, close the pull request; Renovate then skips that version.
- **The check fails as incomplete.** The comment says what is missing: the embed line or its
  marker is gone or holds no `user-attachments` URL, the CI render does not reproduce the
  committed video, the embed line still holds `main`'s URL although the committed video looks or
  sounds different from that attachment, `main`'s URL is still mentioned elsewhere, the new
  attachment is not the committed file, or its download failed. Finish the missing step from the
  list above.
- **The render or one of its checks fails.** The check fails and the comment links the run. If
  the new version needs a composition change, make it on the Renovate branch, render by hand and
  commit the three generated files. Otherwise close the pull request. Renovate then skips that
  version, or the whole major version for a major update, and proposes the next newer release.

To render by hand on the Renovate branch:

1. Read the [HyperFrames release notes](https://github.com/heygen-com/hyperframes/releases) for
   every version between the old and the new pin.
2. Check out the Renovate branch and run
   `node scripts/render-readme-demo.ts --compare-with origin/main` from the repository root. It
   has the same requirements as a normal re-render and runs the same checks.
3. Read the `README video:` line the render prints and act on it as described above. Renovate
   stops updating a branch after a person pushes to it, so rebase it yourself if it falls behind
   `main`, and do not tick the rebase checkbox: Renovate would recreate the branch without the
   render commit.

## Structure

- `index.html` — the whole composition. Persistent layers (fields, poster arcs, board, windows) run
  through the film, and one `<section class="clip">` per scene holds only the words. The `moves`
  list in the script is the score: from each card move it derives the card flight, list heights,
  counters, drop targets, cursor, ripples, and the point where the next color starts. The file stays
  monolithic on purpose: all layers share that list and the board geometry, which sub-composition
  files would have to duplicate, so the lint warnings that ask for smaller files are accepted (see
  [Accepted check findings](#accepted-check-findings)).
- `index.motion.json` — motion assertions `check` verifies against the seeked timeline. It omits
  HyperFrames' optional `duration` field so the composition duration is not duplicated.
- `render-manifest.json` — generated freshness proof checked by the script-test CI job.
- `soundtrack/` — the soundtrack generator and its input (see [Soundtrack](#soundtrack)). The
  finished sound is `assets/soundtrack.m4a`.
- `assets/captures/` — safe, optimized exports from the real run (see below).
- `assets/fonts/` — pinned Inter and JetBrains Mono files from Fontsource 5.3.0, with their OFL-1.1
  license texts, so rendering does not fetch mutable hosted fonts.

## Source captures

`assets/captures/` contains real Trello and GitHub UI captures from a disposable demo run: a
throwaway Trello board (`Symphony for Trello — Demo`), a demo repository, and a real Codex run
that opened, reworked, and merged pull request `fix: clarify missing Trello token error`. Larger
raw recordings and full browser screenshots are intentionally not committed because they can
include browser/session metadata and UI chrome that is not needed to regenerate the demo.

The GitHub captures intentionally retain project owner François Martin's `martinfrancois`
account name and headshot as product branding. Capture refreshes MUST preserve that owner
branding and MUST NOT replace it with a synthetic identity. Browser/session metadata and other
personal details remain excluded.

What comes from the captures:

- the GitHub diff, the review comment, Codex's reply, and the merged pull request with its badge.

What is drawn in code:

- the whole Trello board. Its geometry, colors, list names, and card texts are measured from the
  `trello-board-*` captures, which stay in the repository as the reference. Code keeps the lists
  sharp when the camera is close, and lets cards, counters, and list heights move like in Trello;
- the open card. It has the title and description of the real card, which `trello-card-task.webp`
  shows, but only these two parts, so the text is large enough to read while it is typed;
- the phone with its board, modelled on `trello-mobile-card.jpg`;
- the end of two card titles in `Done` that the capture cuts off, completed as "Retry Trello polling
  on errors" and "Add status page for runs";
- the four new tasks in the phone and queue scenes. They are illustrative and not part of the real
  run. They run one at a time, as with the default settings;
- the Codex Workpad panel, set from the workpad text of the real run so that it is readable at video
  size;
- captions, fields, arcs, window frames, the yellow text markers, and the `Merged`
  label on the card in the closing frame.

What is covered or timed differently from the captures:

- in the review and fix scenes, the comment and the reply appear line by line, as if somebody writes
  them;
- in the review scene, Codex's later replies stay covered, because they belong to a later scene;
- in the fix scene, the added lines of the real diff appear one after another, and the second,
  near-duplicate Codex reply stays covered (the run replied twice);
- the card shows its comment count only after Codex has reported on it.

No credentials, tokens, Trello ids, or private paths appear in the captures or the composition;
`scripts/check-private-context` is the gate for that.
