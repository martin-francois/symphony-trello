import assert from "node:assert/strict";
import {spawnSync} from "node:child_process";
import {chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync} from "node:fs";
import {tmpdir} from "node:os";
import {join} from "node:path";
import test from "node:test";

// The wrapper entry point against the real OpenTofu executable: each selected state directory
// must be bound to its own backend, and state commands must refuse a data directory bound to
// another state. Skipped where `tofu` is not installed; no network beyond the provider download.
const WRAPPER = join(process.cwd(), "scripts", "posthog-infra");
const HAS_TOFU = spawnSync("tofu", ["version"], {encoding: "utf8"}).status === 0;

function run(stateDir: string, keyFile: string, args: readonly string[], extraEnv: Record<string, string> = {}) {
  return spawnSync(WRAPPER, args, {
    encoding: "utf8",
    env: {
      ...process.env,
      SYMPHONY_TRELLO_POSTHOG_STATE_DIR: stateDir,
      SYMPHONY_TRELLO_POSTHOG_KEY_FILE: keyFile,
      TF_CLI_ARGS: "-no-color",
      // The wrapper also runs init when a state command finds no backend record.
      TF_CLI_ARGS_init: "-lockfile=readonly",
      TF_PLUGIN_CACHE_DIR: process.env["TF_PLUGIN_CACHE_DIR"] ?? join(tmpdir(), "posthog-infra-plugin-cache"),
      ...extraEnv,
    },
  });
}

test("each state directory gets its own bound backend and a mismatch stops state commands", {skip: !HAS_TOFU && "tofu not installed"}, () => {
  // given
  const root = mkdtempSync(join(tmpdir(), "posthog-infra-wrapper-"));
  const keyFile = join(root, "key");
  writeFileSync(keyFile, "phx_fake_personal_key_for_wrapper_test\n");
  const stateA = join(root, "a");
  const stateB = join(root, "b");

  // when
  const initA = run(stateA, keyFile, ["init"]);
  const initB = run(stateB, keyFile, ["init"]);
  const boundA = run(stateA, keyFile, ["state-path"]).stdout.trim();
  const boundB = run(stateB, keyFile, ["state-path"]).stdout.trim();
  const listA = run(stateA, keyFile, ["tofu", "show"]);
  const recordA = JSON.parse(readFileSync(join(stateA, ".terraform", "terraform.tfstate"), "utf8")) as {backend?: {config?: {path?: string}}};
  // Simulate the old shared-cache layout: point A's selection at B's data directory.
  const crossed = run(stateA, keyFile, ["tofu", "show"], {TF_DATA_DIR: join(stateB, ".terraform")});
  const destroyCrossed = run(stateA, keyFile, ["destroy", "-auto-approve"], {TF_DATA_DIR: join(stateB, ".terraform")});
  const tokenCrossed = run(stateA, keyFile, ["release-token", "owner/repo"], {TF_DATA_DIR: join(stateB, ".terraform")});

  // then
  assert.equal(initA.status, 0, initA.stderr);
  assert.equal(initB.status, 0, initB.stderr);
  assert.equal(boundA, join(stateA, "terraform.tfstate"));
  assert.equal(boundB, join(stateB, "terraform.tfstate"));
  assert.equal(recordA.backend?.config?.path, join(stateA, "terraform.tfstate"));
  assert.ok(existsSync(join(stateB, ".terraform")));
  assert.equal(listA.status, 0, listA.stderr);
  for (const result of [crossed, destroyCrossed, tokenCrossed]) {
    assert.equal(result.status, 2);
    assert.ok(result.stderr.includes("is bound to"), result.stderr);
    assert.ok(result.stderr.includes(join(stateB, "terraform.tfstate")));
  }
});

test("apply refuses arguments that would reach only some phases", {skip: !HAS_TOFU && "tofu not installed"}, () => {
  // given
  const root = mkdtempSync(join(tmpdir(), "posthog-infra-wrapper-"));
  const keyFile = join(root, "key");
  writeFileSync(keyFile, "phx_fake_personal_key_for_wrapper_test\n");

  // when
  const result = run(join(root, "state"), keyFile, ["apply", "-target=module.test.posthog_project.this"]);

  // then
  assert.equal(result.status, 2);
  assert.ok(result.stderr.includes("apply accepts only"), result.stderr);
});

test("the Hog probe requires opt-in before initializing state or loading credentials", () => {
  const root = mkdtempSync(join(tmpdir(), "posthog-probe-opt-in-"));
  const stateDir = join(root, "state");
  const result = run(stateDir, join(root, "missing-key"), ["hog-probe"], {SYMPHONY_TRELLO_POSTHOG_LIVE_PROBE: ""});
  assert.equal(result.status, 2);
  assert.match(result.stderr, /SYMPHONY_TRELLO_POSTHOG_LIVE_PROBE=1/);
  assert.equal(existsSync(stateDir), false);
});

test("retire-project stops when the managed-project check fails instead of reading it as unmanaged", () => {
  // given: a bound state whose outputs cannot be parsed, from a stand-in tofu on PATH
  const root = mkdtempSync(join(tmpdir(), "posthog-retire-guard-"));
  const stateDir = join(root, "state");
  const bin = join(root, "bin");
  const keyFile = join(root, "key");
  writeFileSync(keyFile, "phx_fake_personal_key_for_wrapper_test\n");
  mkdirSync(join(stateDir, ".terraform"), {recursive: true});
  writeFileSync(join(stateDir, ".terraform", "terraform.tfstate"), JSON.stringify({backend: {config: {path: join(stateDir, "terraform.tfstate")}}}));
  mkdirSync(bin);
  const fakeTofu = join(bin, "tofu");
  writeFileSync(fakeTofu, `#!/bin/sh
for argument in "$@"; do
  case "$argument" in
    list) echo module.test.posthog_project.this; exit 0 ;;
    -json) echo "not json"; exit 0 ;;
  esac
done
exit 0
`);
  chmodSync(fakeTofu, 0o755);

  // when: the closed port means a retire request that slipped through would fail, never reach PostHog
  const result = run(stateDir, keyFile, ["retire-project", "4242", "Unrelated project"],
    {PATH: `${bin}:${process.env["PATH"] ?? ""}`, SYMPHONY_TRELLO_POSTHOG_HOST: "http://127.0.0.1:9"});

  // then
  assert.equal(result.status, 1, result.stderr);
  assert.match(result.stderr, /JSON/);
  assert.doesNotMatch(result.stderr, /\/api\/projects\//);
});

for (const scenario of ["state-read-failure", "wrong-backend"] as const) {
  test(`retire-project refuses ${scenario} before any project request`, () => {
    const root = mkdtempSync(join(tmpdir(), "posthog-retire-closed-"));
    const stateDir = join(root, "state");
    const bin = join(root, "bin");
    const keyFile = join(root, "key");
    writeFileSync(keyFile, "phx_fake_personal_key_for_wrapper_test\n");
    mkdirSync(join(stateDir, ".terraform"), {recursive: true});
    const boundPath = join(stateDir, scenario === "wrong-backend" ? "other.tfstate" : "terraform.tfstate");
    writeFileSync(join(stateDir, ".terraform", "terraform.tfstate"), JSON.stringify({backend: {config: {path: boundPath}}}));
    mkdirSync(bin);
    writeFileSync(join(bin, "tofu"), "#!/bin/sh\necho 'state read refused' >&2\nexit 7\n", {mode: 0o755});

    const result = run(stateDir, keyFile, ["retire-project", "4242", "Unrelated project"],
      {PATH: `${bin}:${process.env["PATH"] ?? ""}`, SYMPHONY_TRELLO_POSTHOG_HOST: "http://127.0.0.1:9"});

    assert.notEqual(result.status, 0);
    assert.match(result.stderr, scenario === "wrong-backend" ? /is bound to/ : /state read refused/);
    assert.doesNotMatch(result.stderr, /\/api\/projects\//);
  });
}

test("bootstrap imports receive the same variable file as the targeted apply", () => {
  const root = mkdtempSync(join(tmpdir(), "posthog-import-inputs-"));
  const stateDir = join(root, "state");
  const bin = join(root, "bin");
  const keyFile = join(root, "key");
  const importArgs = join(root, "import-args");
  const variableFile = join(root, "deployment variables.tfvars");
  writeFileSync(keyFile, "phx_fake_personal_key_for_wrapper_test\n");
  writeFileSync(variableFile, 'repository = "example/project"\n');
  mkdirSync(join(stateDir, ".terraform"), {recursive: true});
  writeFileSync(join(stateDir, ".terraform", "terraform.tfstate"), JSON.stringify({backend: {config: {path: join(stateDir, "terraform.tfstate")}}}));
  mkdirSync(bin);
  writeFileSync(join(bin, "tofu"), `#!/bin/sh
case "$2" in
  import) printf '%s\\n' "$@" > "$TEST_IMPORT_ARGS"; exit 7 ;;
esac
exit 0
`, {mode: 0o755});
  writeFileSync(join(bin, "node"), `#!/bin/sh
case "$2" in
  project-id-from-show) echo 4242 ;;
  geoip-id) echo fixture-function ;;
  *) exec "$TEST_REAL_NODE" "$@" ;;
esac
`, {mode: 0o755});

  const result = run(stateDir, keyFile, ["apply", "-auto-approve", `-var-file=${variableFile}`, "-no-color"], {
    PATH: `${bin}:${process.env["PATH"] ?? ""}`,
    TEST_IMPORT_ARGS: importArgs,
    TEST_REAL_NODE: process.execPath,
    SYMPHONY_TRELLO_ERASURE_LIFECYCLE_DIR: join(root, "no-ledger"),
  });

  assert.equal(result.status, 7, result.stderr);
  const args = readFileSync(importArgs, "utf8").trimEnd().split("\n");
  assert.ok(args.includes(`-var-file=${variableFile}`), args.join("\n"));
  assert.ok(args.includes("-no-color"));
  assert.ok(!args.includes("-auto-approve"));
  assert.ok(!args.includes(""), "imports receive no empty argument");
});
