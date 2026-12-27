---
status: accepted
date: 2026-12-27
decision-makers: [François Martin]
consulted:
  - "[ADR 0074](0074-hyperframes-readme-demo-video.md)"
  - "[Polished README demo video issue](https://github.com/martin-francois/symphony-trello/issues/504)"
  - "[GitHub attachment limits and codec guidance](https://docs.github.com/en/get-started/writing-on-github/working-with-advanced-formatting/attaching-files)"
informed: [Future maintainers, Contributors]
---

# Show each handoff in the README demo with color

## Context and Problem Statement

The README demo has to make a visitor understand Symphony for Trello and want to install it. The
first version from [ADR 0074](0074-hyperframes-readme-demo-video.md) ran for 136.5 seconds, although
[GitHub issue #504](https://github.com/martin-francois/symphony-trello/issues/504) asked for 60 to 90
seconds. Each board move started with a text slide on an empty background, most of the board was an
empty blue area, all scenes looked alike, and the video ended without telling the viewer how to
start.

How should the demo present the workflow so that a visitor follows it, stays until the end, and
knows the next step?

## Decision Drivers

* A viewer must see who acts at any moment: the person, Symphony, or Codex.
* The first frame must work as a still image, because the README player shows it before playback.
* Trello and GitHub must look like the real products, and the evidence must come from a real run.
* Text must be readable on a phone.
* The video must stay below GitHub's 10 MB attachment limit and must not show gradient banding.

## Considered Options

* A new composition with one color per actor and one continuous board
* The existing composition with shorter scenes
* A new screen recording of a live run

## Decision Outcome

Chosen option: "A new composition with one color per actor and one continuous board", because the
color answers "who acts now?" before the viewer reads a word, and a board that stays in the scene
makes the text slides unnecessary.

* **Color per actor.** The field behind the board is yellow for the person, violet for Symphony, and
  green for Codex. When a card is dropped, the next color spreads from that point.
* **Board drawn in code.** The complete board is drawn from the geometry of the captures instead of
  being drawn over them. The 1920-pixel captures get blurry when the camera is close enough for phone
  viewers.
* **Captures for evidence.** The diff, review comment, reply, and merged pull request still come from
  the real run.
* **Writing drawn in code.** The open card and the phone are drawn too, because a still capture of
  them stops the motion of the film, and a capture cannot show how a person types a task. The open
  card keeps the text of the real card.
* **Words and action together.** A scene is never shorter than its words need at the reading rates of
  the composition, but the action no longer waits for that time to pass. The words include short texts
  on cards and in windows, not only the caption, because viewers try to read whatever appears.
* **Quick Start at the end.** The closing frame, which is also the poster, sends the viewer to Quick
  Start in the README. It does not show the install command, because nobody can copy it from a video.
* **One typeface.** Captions use Inter, like the rest of the film. A separate display
  typeface was harder to read.
* **Generated sound.** The film has electronic music and sound effects that follow the picture. A
  committed script synthesizes both from the times of the composition, because downloaded music would
  bring license terms into the repository and would not follow the cuts. GitHub starts README videos
  muted, so the captions still carry the whole story.
* **60 frames per second with a second encode.** The camera moves in most scenes, and 30 frames per
  second visibly stutter. HyperFrames encodes for speed and wrote 35.9 MB at CRF 18, so it now writes
  a master at CRF 8 and FFmpeg compresses that with the `veryslow` preset. The final film measured
  10.4 MB at CRF 26, above the limit, so the encode uses CRF 27. The lower size bound of the
  render check moves from 6 MiB to 4 MiB.

The check from [ADR 0133](0133-re-upload-the-readme-video-only-after-a-visible-change.md) now also
asks for a new upload when only the soundtrack changed.

### Consequences

* Good, because the film takes about two thirds of the time and shows the same workflow, including
  the rework after a review.
* Good, because all card moves are in one list. Card flights, list heights, counters, and color
  changes follow from it.
* Bad, because the board, the open card, and the phone are reconstructions. A visible change of Trello's design needs a change in
  the composition, not only new captures.
* Bad, because the final encode depends on the local FFmpeg version and adds about a minute to a
  render.
* Bad, because a timing change in the composition needs new sound cues and a new soundtrack. The
  render only notices a different length.
* Bad, because the sound takes about 1 MB of the 10 MB limit.
* Bad, because the four tasks in the queue scene are illustrative. `docs/demo/README.md` says so.

### Confirmation

`node scripts/render-readme-demo.ts` renders the film and checks its format, length, size, and the
text of representative scenes. `scripts/readme-demo-timing.test.ts` covers the scene lengths.
Reviewers look at the rendered frames before a new video is committed.

## Pros and Cons of the Options

### A new composition with one color per actor and one continuous board

A new HyperFrames composition draws the complete Trello board in code and keeps it in view while one
card moves from task to merged pull request. The background color shows whether the person, Symphony,
or Codex acts, and captures of a real run show the diff, the review, and the merge.

* Good, because handoffs, the main idea of the product, become the main visual event.
* Good, because solid colors compress well and show no banding.
* Bad, because the whole composition has to be reviewed again.

### The existing composition with shorter scenes

The film from ADR 0074 keeps its text slides, its board, and its look. Only the scene lengths shrink
until it fits into 60 to 90 seconds.

* Good, because it is the smallest change.
* Bad, because the empty board, the similar scenes, and the missing next step remain.

### A new screen recording of a live run

Someone records the screen while Symphony and Codex work on a real card in Trello and GitHub, and
then cuts the recording to length.

* Good, because every pixel comes from the real product.
* Bad, because waiting times, small text, and private browser details need the same amount of editing
  again.
* Bad, because a recording cannot be changed in code, which ADR 0074 requires.

## More Information

Reconsider this design when Trello changes the look of its lists and cards, or when Symphony gets another
visible actor.
