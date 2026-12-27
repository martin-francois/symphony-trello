import assert from "node:assert/strict";
import {execFileSync, spawnSync} from "node:child_process";
import {mkdtempSync, rmSync} from "node:fs";
import {tmpdir} from "node:os";
import {join} from "node:path";
import test from "node:test";

import {assertStreams} from "./readme-demo-process.ts";

const FFMPEG_TOOLS_AVAILABLE = ["ffmpeg", "ffprobe"].every(
  (tool) => spawnSync(tool, ["-version"]).status === 0,
);
const NEEDS_FFMPEG = {skip: FFMPEG_TOOLS_AVAILABLE ? false : "FFmpeg and ffprobe are not on PATH"};
const FILM_SECONDS = 2;

function encodeFilm(t: test.TestContext, pictureSeconds: number, soundSeconds: number): string {
  const directory = mkdtempSync(join(tmpdir(), "readme-demo-process-"));
  t.after(() => rmSync(directory, {recursive: true, force: true}));
  const path = join(directory, "film.mp4");
  execFileSync("ffmpeg", [
    "-v", "error",
    "-f", "lavfi", "-i", `color=c=white:s=64x64:r=30:d=${pictureSeconds}`,
    "-f", "lavfi", "-i", `sine=duration=${soundSeconds}`,
    "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac",
    path,
  ]);
  return path;
}

test("a film whose picture and sound last as long as the timeline passes", NEEDS_FFMPEG, (t) => {
  assertStreams(encodeFilm(t, FILM_SECONDS, FILM_SECONDS), ["h264", "aac"], FILM_SECONDS);
});

test("a stream that ends early fails although the other one has the full length", NEEDS_FFMPEG, (t) => {
  const endsEarly = FILM_SECONDS - 0.5;
  assert.throws(
    () => assertStreams(encodeFilm(t, endsEarly, FILM_SECONDS), ["h264", "aac"], FILM_SECONDS),
    /the h264 stream of film\.mp4 lasts 1\.5\d*s, but the film lasts 2s/,
  );
  assert.throws(
    () => assertStreams(encodeFilm(t, FILM_SECONDS, endsEarly), ["h264", "aac"], FILM_SECONDS),
    /the aac stream of film\.mp4 lasts 1\.5\d*s, but the film lasts 2s/,
  );
});

test("a missing or unexpected stream fails", NEEDS_FFMPEG, (t) => {
  assert.throws(
    () => assertStreams(encodeFilm(t, FILM_SECONDS, FILM_SECONDS), ["h264"], FILM_SECONDS),
    /film\.mp4 must have the streams h264, found h264, aac/,
  );
});
