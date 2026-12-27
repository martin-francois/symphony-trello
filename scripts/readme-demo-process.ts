import {spawnSync} from "node:child_process";
import {basename} from "node:path";

/** A few frames: an encoder may round the end of a stream, but a cut-off stream is much shorter. */
const MAX_STREAM_DIFFERENCE_SECONDS = 0.1;

/** Runs one README demo render step with inherited output and fails on a nonzero exit. */
export function runRenderStep(
  command: string,
  args: readonly string[],
  cwd: string,
  env: NodeJS.ProcessEnv = process.env,
): void {
  console.log(`\n$ ${command} ${args.join(" ")}`);
  // Windows installs pnpm as a .cmd shim, which spawnSync cannot run without a shell.
  const windowsPnpm = process.platform === "win32" && command === "pnpm";
  const result = spawnSync(
    windowsPnpm ? "cmd.exe" : command,
    windowsPnpm ? ["/d", "/s", "/c", "pnpm.cmd", ...args] : args,
    {cwd, env, stdio: "inherit"},
  );
  if (result.status !== 0) {
    const detail = result.error?.message;
    throw new Error(
      `${command} ${args[0] ?? ""} failed with status ${result.status}`
      + (detail === undefined ? "" : `: ${detail}`),
    );
  }
}

interface MediaStream {
  codec_name: string;
  duration?: string;
}

function probeStreams(path: string): MediaStream[] {
  const result = spawnSync(
    "ffprobe",
    ["-v", "error", "-print_format", "json", "-show_entries", "stream=codec_name,duration", path],
    {encoding: "utf8"},
  );
  if (result.status !== 0) {
    const detail = result.stderr?.trim() || result.error?.message || "no error detail";
    throw new Error(`ffprobe failed for ${path}: ${detail}`);
  }
  return (JSON.parse(result.stdout) as {streams: MediaStream[]}).streams;
}

/**
 * Fails unless the file has exactly these streams and each one lasts as long as the film. The
 * duration of the whole file is that of its longest stream, so it would hide one that ends early.
 */
export function assertStreams(path: string, codecs: readonly string[], filmSeconds: number): void {
  const streams = probeStreams(path);
  const found = streams.map((stream) => stream.codec_name);
  if (found.join() !== codecs.join()) {
    throw new Error(`${basename(path)} must have the streams ${codecs.join(", ")}, found ${found.join(", ")}`);
  }
  for (const {codec_name: codec, duration} of streams) {
    if (!(Math.abs(Number(duration) - filmSeconds) <= MAX_STREAM_DIFFERENCE_SECONDS)) {
      throw new Error(
        `the ${codec} stream of ${basename(path)} lasts ${duration}s, but the film lasts ${filmSeconds}s`,
      );
    }
  }
}
