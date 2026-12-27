/**
 * Renders the README demo video and poster from the HyperFrames composition
 * in docs/demo, then verifies the committed outputs:
 *
 * - docs/assets/demo.mp4 (H.264 with the AAC soundtrack from docs/demo/assets)
 * - docs/assets/readme-demo-poster.png (hero frame near the end)
 * - docs/demo/render-manifest.json (source and artifact SHA-256 values)
 *
 * It then compares the new MP4 with the one committed at a Git revision, HEAD unless
 * --compare-with names another, and reports whether the README's uploaded video attachment needs
 * replacing.
 *
 * Usage: node scripts/render-readme-demo.ts [--skip-check] [--compare-with <revision>]
 *
 * Requires a Git working tree, Node 22.18+, Docker, FFmpeg, ffprobe, and pnpm. The HyperFrames
 * CLI is fetched on demand at the exact version pinned in scripts/readme-demo-hyperframes.ts, and
 * its Docker renderer supplies the production browser and fonts. The local FFmpeg makes the final
 * encode.
 */

import { spawnSync } from "node:child_process";
import {
  chmodSync,
  copyFileSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  rmSync,
  statSync,
} from "node:fs";
import {tmpdir} from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import {parseArgs} from "node:util";
import {
  assertBelowGitHubVideoAttachmentLimit,
  createReadmeDemoSourceSnapshot,
  writeReadmeDemoManifest,
} from "./readme-demo-manifest.ts";
import {runHyperframes} from "./readme-demo-hyperframes.ts";
import {assertStreams, runRenderStep} from "./readme-demo-process.ts";
import {
  type CompositionTiming,
  materializeReadmeDemoTiming,
} from "./readme-demo-timing.ts";
import {
  compareRenderWithBaseline,
  describeVisualComparison,
  resolveBaseline,
} from "./readme-demo-visual-change.ts";

/** HyperFrames encodes for speed, so it writes a near-lossless master that FFmpeg then compresses. */
const MASTER_CRF = "8";
/**
 * Constant quality spends fewer bits on static UI while keeping text crisp. The slow preset fits 60
 * frames per second under GitHub's attachment limit, and the animation tune suits flat color.
 */
const VIDEO_ENCODING = [
  "-c:v", "libx264",
  "-preset", "veryslow",
  "-tune", "animation",
  "-crf", "27",
  "-pix_fmt", "yuv420p",
  // The soundtrack is already encoded, so its packets are copied and stay the same in every render.
  "-c:a", "copy",
  "-movflags", "+faststart",
];
const SOUNDTRACK = join("assets", "soundtrack.m4a");
/** The camera and the cards move most of the time; 30 frames per second visibly stutters. */
const VIDEO_FPS = 60;
const MEBIBYTE = 1024 * 1024;
const MIN_VIDEO_BYTES = 4 * MEBIBYTE;
const MIN_TEXT_PIXEL_RATIO = 0.05;
const DARK_TEXT_MAX_LUMINANCE = 60;
const LIGHT_TEXT_MIN_LUMINANCE = 200;

interface TextRegionSample {
  label: string;
  time: string;
  crop: string;
  /** Whether the text is darker or lighter than the solid field behind it. */
  text: "dark" | "light";
}

const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const {values: options} = parseArgs({
  options: {
    "skip-check": {type: "boolean", default: false},
    "compare-with": {type: "string", default: "HEAD"},
  },
});
const baseline = resolveBaseline(repoRoot, options["compare-with"]);
const videoPath = join(repoRoot, "docs", "assets", "demo.mp4");
const posterPath = join(repoRoot, "docs", "assets", "readme-demo-poster.png");

function textRegionSamples(timing: CompositionTiming): TextRegionSample[] {
  const sceneTime = (sceneId: string, offset: number): string =>
    ((timing.sceneStarts.get(sceneId) ?? 0) + offset).toFixed(1);
  return [
    // The README player shows frame 0 until someone presses play.
    {label: "opening", time: "0", crop: "crop=880:540:80:480", text: "dark"},
    {label: "drag caption", time: sceneTime("s03", 1.2), crop: "crop=1300:130:96:124", text: "dark"},
    {label: "pick-up caption", time: sceneTime("s04", 1.5), crop: "crop=1080:130:96:124", text: "light"},
    {label: "Codex caption", time: sceneTime("s05", 3), crop: "crop=1080:130:96:124", text: "light"},
    {label: "phone caption", time: sceneTime("s13", 1.5), crop: "crop=720:460:90:110", text: "dark"},
    {label: "closing message", time: sceneTime("s16", 6), crop: "crop=800:480:96:180", text: "light"},
  ];
}

function labelContainerMountForSelinux(path: string): void {
  if (process.platform !== "linux" || !existsSync("/sys/fs/selinux/enforce")) {
    return;
  }
  const result = spawnSync("chcon", ["-Rt", "container_file_t", path], {encoding: "utf8"});
  if (result.status !== 0) {
    const detail = result.stderr?.trim() || result.error?.message || "no error detail";
    throw new Error(`could not label the README demo render directory for SELinux: ${detail}`);
  }
}

function verifyRenderedText(path: string, samples: TextRegionSample[]): void {
  for (const sample of samples) {
    const result = spawnSync(
      "ffmpeg",
      [
        "-v",
        "error",
        "-ss",
        sample.time,
        "-i",
        path,
        "-vf",
        `${sample.crop},format=gray`,
        "-frames:v",
        "1",
        "-f",
        "rawvideo",
        "pipe:1",
      ],
      { maxBuffer: 8 * MEBIBYTE },
    );
    if (result.status !== 0 || !Buffer.isBuffer(result.stdout) || result.stdout.length === 0) {
      const detail = Buffer.isBuffer(result.stderr)
        ? result.stderr.toString().trim()
        : result.error?.message;
      throw new Error(
        `could not inspect rendered text in the ${sample.label} frame` +
        (detail === undefined || detail === "" ? "" : `: ${detail}`),
      );
    }

    const isText = sample.text === "dark"
      ? (luminance: number): boolean => luminance < DARK_TEXT_MAX_LUMINANCE
      : (luminance: number): boolean => luminance > LIGHT_TEXT_MIN_LUMINANCE;
    const textPixelRatio = result.stdout.filter(isText).length / result.stdout.length;
    if (textPixelRatio < MIN_TEXT_PIXEL_RATIO) {
      throw new Error(
        `${sample.label} frame has too little rendered text: ` +
        `${(textPixelRatio * 100).toFixed(2)}% ${sample.text} pixels`,
      );
    }
  }
}

const renderRoot = mkdtempSync(join(tmpdir(), "symphony-trello-readme-demo-"));
// Keep container labels and partial render output away from the Git working tree.
chmodSync(renderRoot, 0o755);
const snapshotDemoDir = join(renderRoot, "demo");
const renderOutputDir = join(renderRoot, "output");
mkdirSync(renderOutputDir, {recursive: true});
chmodSync(renderOutputDir, 0o777);
const masterVideoPath = join(renderOutputDir, "master.mp4");
const renderedVideoPath = join(renderOutputDir, "demo.mp4");
const renderedPosterPath = join(renderOutputDir, "readme-demo-poster.png");

try {
  // Hash and copy each composition input from the same read, then render only that immutable copy.
  const sourceBeforeRender = createReadmeDemoSourceSnapshot(repoRoot, snapshotDemoDir);
  const timing = materializeReadmeDemoTiming(snapshotDemoDir);
  labelContainerMountForSelinux(renderRoot);
  const expectedDurationSeconds = timing.duration;
  const soundtrackPath = join(snapshotDemoDir, SOUNDTRACK);
  // A soundtrack made for an older cut of the film would drift away from the picture. The section
  // "Soundtrack" in docs/demo/README.md describes how to generate it again.
  assertStreams(soundtrackPath, ["aac"], expectedDurationSeconds);
  if (!options["skip-check"]) {
    runHyperframes(["check"], snapshotDemoDir);
  }

  runHyperframes([
    "render",
    "--docker",
    "--quality",
    "high",
    "--crf",
    MASTER_CRF,
    "--fps",
    String(VIDEO_FPS),
    "--output",
    masterVideoPath,
  ], snapshotDemoDir);
  runRenderStep("ffmpeg", [
    "-y",
    "-loglevel",
    "error",
    "-i",
    masterVideoPath,
    "-i",
    soundtrackPath,
    "-map",
    "0:v",
    "-map",
    "1:a",
    ...VIDEO_ENCODING,
    renderedVideoPath,
  ], snapshotDemoDir);

  // Extract the poster from the final hero so it uses the exact same font
  // and browser render as the MP4. HyperFrames' standalone snapshot path can
  // fail to load bundled fonts independently of the render path.
  const posterTimeSeconds = (expectedDurationSeconds - 0.5).toFixed(1);
  runRenderStep("ffmpeg", [
    "-y",
    "-loglevel",
    "error",
    "-i",
    masterVideoPath,
    "-ss",
    posterTimeSeconds,
    "-frames:v",
    "1",
    renderedPosterPath,
  ], snapshotDemoDir);

  assertStreams(renderedVideoPath, ["h264", "aac"], expectedDurationSeconds);
  const videoBytes = statSync(renderedVideoPath).size;
  if (videoBytes <= MIN_VIDEO_BYTES) {
    throw new Error(
      `expected demo.mp4 to exceed ${MIN_VIDEO_BYTES / MEBIBYTE} MiB, found ${(videoBytes / MEBIBYTE).toFixed(1)} MiB`,
    );
  }
  assertBelowGitHubVideoAttachmentLimit(renderedVideoPath);
  verifyRenderedText(renderedVideoPath, textRegionSamples(timing));
  copyFileSync(renderedVideoPath, videoPath);
  copyFileSync(renderedPosterPath, posterPath);
  writeReadmeDemoManifest(repoRoot, sourceBeforeRender);
  // Compare only after the validated media is saved, because the comparison only reports.
  console.log(
    `\nComparing the new video with the video committed in revision ${baseline.revision}`,
  );
  const visualComparison = compareRenderWithBaseline(
    repoRoot,
    baseline,
    renderedVideoPath,
    renderRoot,
  );

  console.log(`\ndemo.mp4: ${(videoBytes / MEBIBYTE).toFixed(1)} MiB, ` +
    `${expectedDurationSeconds.toFixed(1)}s, H.264 with AAC sound`);
  console.log(`readme-demo-poster.png: ${(statSync(posterPath).size / MEBIBYTE).toFixed(1)} MiB`);
  console.log("render-manifest.json: source and artifact checksums updated");
  console.log(describeVisualComparison(visualComparison));
  console.log("Done.");
} finally {
  rmSync(renderRoot, {recursive: true, force: true});
}
