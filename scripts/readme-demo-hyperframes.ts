/**
 * The one place that names the HyperFrames CLI version for the README demo. The CLI version also
 * selects its Docker renderer image, so this value decides how the committed video is rendered.
 *
 * A Renovate regex manager in renovate.json reads and updates the version literal below, so keep
 * it an exact `x.y.z` string on this one line. This file is hashed as a render input with that
 * literal normalized: a new version alone keeps the committed media fresh, because the render
 * manifest records the version that rendered them, while any other change here makes the README
 * demo freshness test fail until `node scripts/render-readme-demo.ts` commits fresh media. See
 * docs/adr/0093-renovate-updates-hyperframes.md and
 * docs/adr/0149-check-hyperframes-updates-by-rendering-in-ci.md.
 */

import {delimiter} from "node:path";
import {fileURLToPath} from "node:url";
import {runRenderStep} from "./readme-demo-process.ts";

export const HYPERFRAMES_VERSION = "0.10.51";

export const HYPERFRAMES_PACKAGE = `hyperframes@${HYPERFRAMES_VERSION}`;

/** The pnpm arguments that run the pinned CLI without a package.json or install step. */
export function hyperframesPnpmArgs(cliArgs: readonly string[]): string[] {
  return ["dlx", HYPERFRAMES_PACKAGE, ...cliArgs];
}

/** Holds the `docker` wrapper that gives the renderer container a writable state directory. */
const DOCKER_WRAPPER_DIRECTORY = fileURLToPath(new URL("readme-demo-docker", import.meta.url));

function hyperframesEnvironment(): NodeJS.ProcessEnv {
  // On Windows the CLI only finds docker.exe, never a shell script.
  if (process.platform === "win32") {
    return process.env;
  }
  return {
    ...process.env,
    PATH: `${DOCKER_WRAPPER_DIRECTORY}${delimiter}${process.env.PATH ?? ""}`,
  };
}

export function runHyperframes(cliArgs: readonly string[], cwd: string): void {
  runRenderStep("pnpm", hyperframesPnpmArgs(cliArgs), cwd, hyperframesEnvironment());
}
