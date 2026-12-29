import assert from "node:assert/strict";
import {spawnSync} from "node:child_process";
import {
  chmodSync,
  copyFileSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  writeFileSync,
} from "node:fs";
import {tmpdir} from "node:os";
import {join, resolve} from "node:path";
import test from "node:test";

const scripts = resolve("scripts/fuzz-findings");
const crash = "java.lang.AssertionError: the input that nobody else may see";

function sandbox(command: string, body: string) {
  const root = mkdtempSync(join(tmpdir(), "fuzz-findings-"));
  const bin = join(root, "bin");
  mkdirSync(bin);
  writeFileSync(join(bin, command), `#!/bin/bash\nset -euo pipefail\n${body}`);
  chmodSync(join(bin, command), 0o755);
  return {calls: join(root, "calls"), path: `${bin}:${process.env.PATH}`, root};
}

function openssl(...args: string[]) {
  const result = spawnSync("openssl", args);
  assert.equal(result.status, 0, result.stderr.toString());
  return result.stdout;
}

test("shows only the exit code of a failed ClusterFuzzLite run, not what it found", () => {
  const {calls, path, root} = sandbox(
    "docker",
    `printf '%s\\n' "$*" >>"$CALLS"
[[ "$1" == run ]] || exit 0
echo '${crash}'
echo "fatal: unable to access '$STORE'" >&2
echo 'stat::number_of_executed_units: 42'
exit 1
`,
  );
  const log = join(root, "output.log");

  const result = spawnSync(join(scripts, "run-clusterfuzzlite"), [log], {
    encoding: "utf8",
    env: {
      ACTIONS_RUNTIME_TOKEN: "artifact-token",
      CALLS: calls,
      FUZZ_SECONDS: "60",
      GITHUB_EVENT_PATH: join(root, "event.json"),
      GITHUB_TOKEN: "github-token",
      GITHUB_WORKSPACE: root,
      GIT_STORE_REPO: "https://storage-token@github.com/owner/storage.git",
      LANGUAGE: "jvm",
      MODE: "batch",
      PATH: path,
      SANITIZER: "address",
      STORE: "https://storage-token@github.com/owner/storage.git",
    },
  });

  assert.equal(result.status, 1);
  assert.match(result.stdout, /exit code 1/);
  assert.doesNotMatch(result.stdout + result.stderr, /AssertionError|storage-token|stat::/);
  assert.match(readFileSync(log, "utf8"), /AssertionError/);
  assert.doesNotMatch(readFileSync(log, "utf8"), /storage-token/);
  assert.doesNotMatch(readFileSync(calls, "utf8"), /ACTIONS_RUNTIME_TOKEN|artifact-token|github-token/);
  assert.match(readFileSync(calls, "utf8"), /REPORT_TIMEOUTS=true.*REPORT_UNREPRODUCIBLE_CRASHES=true/);
});

test("fails when ClusterFuzzLite hides a crash or a lost corpus behind exit code 0", () => {
  const {path, root} = sandbox("docker", `[[ "$1" != run ]] || echo "$OUTPUT"\n`);
  const run = (output: string, mode = "prune") =>
    spawnSync(join(scripts, "run-clusterfuzzlite"), [join(root, "output.log")], {
      encoding: "utf8",
      env: {
        FUZZ_SECONDS: "60",
        GITHUB_EVENT_PATH: join(root, "event.json"),
        GITHUB_WORKSPACE: root,
        MODE: mode,
        OUTPUT: output,
        PATH: path,
      },
    }).status;
  mkdirSync(join(root, "out", "artifacts", "Target"), {recursive: true});

  assert.equal(run("Done uploading corpus."), 0);
  assert.equal(run("Failed to upload corpus for target: Target. Error: details."), 1);
  assert.equal(run("Not reporting crash in Target because process timed out.", "batch"), 1);
  assert.equal(run("Not reporting crash in Target because process timed out.", "code-change"), 0);
  writeFileSync(join(root, "out", "artifacts", "Target", "timeout-1"), "input");
  assert.equal(run("Done uploading corpus."), 1);
});

test("encrypts a finding so that only the private key opens it", () => {
  const root = mkdtempSync(join(tmpdir(), "fuzz-findings-"));
  const key = join(root, "key.pem");
  const encrypted = join(root, "finding.cms");
  copyFileSync(join(scripts, "encrypt"), join(root, "encrypt"));
  openssl(
    ..."req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=test".split(" "),
    ...["-keyout", key, "-out", join(root, "certificate.pem")],
  );
  writeFileSync(join(root, "crash"), crash);

  const result = spawnSync(join(root, "encrypt"), [encrypted, "crash", "missing"], {
    cwd: root,
    encoding: "utf8",
  });

  assert.equal(result.status, 0, result.stderr);
  assert.doesNotMatch(result.stdout, /AssertionError/);
  assert.equal(readFileSync(encrypted).includes("AssertionError"), false);
  const archive = openssl(..."cms -decrypt -binary -inform DER -in".split(" "), encrypted, "-inkey", key);
  const unpacked = spawnSync("tar", ["-xzO", "crash"], {encoding: "utf8", input: archive});
  assert.equal(unpacked.stdout, crash);
});

test("leaves no file behind and names no input when encryption fails", () => {
  const {path, root} = sandbox("tar", `echo partial\necho "tar: $3: Cannot open" >&2\nexit 2\n`);
  const encrypted = join(root, "finding.cms");
  copyFileSync(join(scripts, "encrypt"), join(root, "encrypt"));
  copyFileSync(join(scripts, "certificate.pem"), join(root, "certificate.pem"));
  writeFileSync(join(root, "crash"), crash);

  for (const [input, status] of [["crash", 2], ["missing", 1]] as const) {
    const result = spawnSync(join(root, "encrypt"), [encrypted, input], {
      cwd: root,
      encoding: "utf8",
      env: {PATH: path},
    });

    assert.equal(result.status, status, input);
    assert.match(result.stdout, /::error::/);
    assert.doesNotMatch(result.stderr, /Cannot open/);
    assert.equal(existsSync(encrypted), false, input);
  }
});

function report(artifacts: string, openTitles: string) {
  const {calls, path} = sandbox(
    "gh",
    `printf '%s\\n' "$*" >>"$CALLS"
case "$1 $2" in
"api repos/owner/project/actions/runs/7/artifacts?per_page=100") printf '%s' "$ARTIFACTS" ;;
"issue list") printf '%s' "$OPEN_TITLES" ;;
esac
`,
  );
  const result = spawnSync(join(scripts, "report"), {
    encoding: "utf8",
    env: {
      ARTIFACTS: artifacts,
      CALLS: calls,
      GITHUB_REPOSITORY: "owner/project",
      GITHUB_RUN_ID: "7",
      GITHUB_SERVER_URL: "https://github.com",
      GITHUB_SHA: "0123456789abcdef",
      OPEN_TITLES: openTitles,
      PATH: path,
    },
  });
  assert.equal(result.status, 0, result.stderr);
  return readFileSync(calls, "utf8");
}

test("opens one assigned issue for each target without an open issue", () => {
  const calls = report(
    "fuzz-finding-WorkflowLoaderFuzzer\nfuzz-finding-prune\nfuzz-finding-prune\n",
    "Fuzzing failed: prune\nFuzzing failed: WorkflowLoaderFuzzer2\n",
  );

  assert.equal(calls.match(/^issue create /gm)?.length, 1);
  assert.match(
    calls,
    /--title Fuzzing failed: WorkflowLoaderFuzzer --label bug --label fuzzed --assignee martinfrancois/,
  );
  assert.match(calls, /artifact `fuzz-finding-WorkflowLoaderFuzzer`.*actions\/runs\/7/);
});

test("changes nothing on GitHub when a run found nothing", () => {
  assert.doesNotMatch(report("", ""), /issue|label/);
});
