import assert from "node:assert/strict";
import {spawnSync} from "node:child_process";
import {existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync} from "node:fs";
import {tmpdir} from "node:os";
import {delimiter, join} from "node:path";
import {fileURLToPath} from "node:url";
import test from "node:test";

// Runs the pinned-CLI wrapper with a fake `pnpm`, which calls `docker` the way the HyperFrames CLI
// does, and a fake `docker`, which records the arguments that reach the container engine.

const CLI = fileURLToPath(new URL("readme-demo-hyperframes-cli.ts", import.meta.url));
const STATE_MOUNT = ["--tmpfs", "/project/.hyperframes"];
const RENDERER = ["hyperframes-renderer:1.2.3", "/project", "--output", "/output/demo.mp4"];

interface EngineRun {
  readonly engineCalls: string[][];
  readonly projectDir: string;
  readonly status: number | null;
  readonly stderr: string;
}

function hyperframesCallsDocker(
  t: test.TestContext,
  dockerArgs: (projectDir: string) => string[],
  engineStatus = 0,
): EngineRun {
  const root = mkdtempSync(join(tmpdir(), "readme demo docker-"));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  const bin = join(root, "bin");
  const projectDir = join(root, "demo");
  const engineLog = join(root, "engine.log");
  mkdirSync(bin);
  mkdirSync(projectDir);
  writeFileSync(join(root, "docker-args"), dockerArgs(projectDir).map((arg) => `${arg}\0`).join(""));
  writeFileSync(
    join(bin, "pnpm"),
    `#!/bin/bash
args=()
while IFS= read -r -d '' arg; do args+=("$arg"); done <"$FIXTURE_ROOT/docker-args"
docker "\${args[@]}"
`,
    {mode: 0o755},
  );
  writeFileSync(
    join(bin, "docker"),
    `#!/bin/bash
printf '%s\\0' "$@" >>"$FIXTURE_ROOT/engine.log"
printf '\\n' >>"$FIXTURE_ROOT/engine.log"
exit ${engineStatus}
`,
    {mode: 0o755},
  );
  const result = spawnSync(process.execPath, [CLI, "render", "--docker"], {
    encoding: "utf8",
    env: {...process.env, FIXTURE_ROOT: root, PATH: `${bin}${delimiter}${process.env.PATH}`},
  });
  const log = existsSync(engineLog) ? readFileSync(engineLog, "utf8") : "";
  return {
    engineCalls: log.split("\n").filter(Boolean).map((call) => call.split("\0").slice(0, -1)),
    projectDir,
    status: result.status,
    stderr: result.stderr,
  };
}

test(
  "the renderer container keeps its bookkeeping off the read-only project mount",
  {skip: process.platform === "win32"},
  (t) => {
    // given
    const hyperframesArgs = (projectDir: string): string[] =>
      ["--rm", "-v", `${projectDir}:/project:ro`, "-v", "/tmp/output:/output", ...RENDERER];

    // when
    const {engineCalls, projectDir, status, stderr} = hyperframesCallsDocker(
      t,
      (dir) => ["run", ...hyperframesArgs(dir)],
    );

    // then
    assert.equal(status, 0, stderr);
    assert.deepEqual(engineCalls, [["run", ...STATE_MOUNT, ...hyperframesArgs(projectDir)]]);
    // The engine cannot create a mount point below a read-only mount.
    assert.ok(existsSync(join(projectDir, ".hyperframes")), "the state mount point must exist in the project");
  },
);

test(
  "other docker commands of the HyperFrames CLI pass through unchanged",
  {skip: process.platform === "win32"},
  (t) => {
    // given
    const inspect = ["image", "inspect", "hyperframes-renderer:1.2.3"];

    // when
    const {engineCalls, projectDir, status} = hyperframesCallsDocker(t, () => inspect, 7);

    // then
    assert.deepEqual(engineCalls, [inspect]);
    assert.equal(status, 1, "a failing docker command must fail the HyperFrames step");
    assert.equal(existsSync(join(projectDir, ".hyperframes")), false);
  },
);

test(
  "a container without the read-only project mount is refused before it starts",
  {skip: process.platform === "win32"},
  (t) => {
    // when
    const {engineCalls, status, stderr} = hyperframesCallsDocker(
      t,
      (dir) => ["run", "--rm", "-v", `${dir}:/project`, ...RENDERER],
    );

    // then
    assert.deepEqual(engineCalls, []);
    assert.equal(status, 1);
    assert.match(stderr, /no longer mounts the project read-only at \/project/);
  },
);
