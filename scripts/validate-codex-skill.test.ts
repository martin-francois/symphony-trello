import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmod, copyFile, mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import type { TestContext } from "node:test";
import test from "node:test";
import { fileURLToPath } from "node:url";

const wrapperPath = fileURLToPath(new URL("./validate-codex-skill", import.meta.url));

// A stand-in for Python that models only the wrapper's local venv, pip, and import calls.
// Unexpected calls fail, including any attempt to recreate the environment with --clear.
const fakePython = `#!/usr/bin/env node
const fs = require("node:fs");
const path = require("node:path");
const { execFileSync } = require("node:child_process");
const args = process.argv.slice(2);
const venv = process.env.TEST_VENV;
const pip = path.join(venv, "pip-installed");
const yaml = path.join(venv, "yaml-version");
fs.appendFileSync(process.env.TEST_CALLS, JSON.stringify(args) + "\\n");
if (args[0] === "-m" && args[1] === "venv" && args.length === 3 && args[2] === venv) {
  fs.mkdirSync(path.join(venv, "bin"), { recursive: true });
  fs.copyFileSync(__filename, path.join(venv, "bin/python"));
  fs.chmodSync(path.join(venv, "bin/python"), 0o755);
  if (process.env.TEST_VENV_CREATION_FAILS === "1") {
    console.error("ensurepip is not available");
    process.exit(1);
  }
  fs.writeFileSync(pip, "");
} else if (args[0] === "-") {
  process.exit(fs.existsSync(yaml) && fs.readFileSync(yaml, "utf8") === args[1] ? 0 : 1);
} else if (args[0] === "-m" && args[1] === "pip") {
  if (!fs.existsSync(pip)) {
    console.error("No module named pip");
    process.exit(1);
  }
  if (args[2] === "--version" && args.length === 3) {
    console.log("pip (fake)");
  } else if (JSON.stringify(args.slice(2)) === JSON.stringify([
    "install", "--disable-pip-version-check", "--quiet", "PyYAML==6.0.2"
  ])) {
    fs.writeFileSync(yaml, "6.0.2");
  } else {
    process.exit(99);
  }
} else if (args[0] === process.env.CODEX_SKILL_QUICK_VALIDATE && args.length === 2) {
  if (!fs.existsSync(yaml) || fs.readFileSync(yaml, "utf8") !== "6.0.2") process.exit(99);
  process.stdout.write(execFileSync(process.execPath, args, { encoding: "utf8" }));
} else {
  process.exit(99);
}
`;

async function createFixture(t: TestContext) {
  const directory = await mkdtemp(join(tmpdir(), "validate-codex-skill-"));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const cache = join(directory, "cache");
  const venv = join(cache, "symphony-trello", "skill-validate-venv");
  const python = join(directory, "python");
  const venvPython = join(venv, "bin", "python");
  const validator = join(directory, "quick_validate.py");
  const skill = join(directory, "skill");
  const calls = join(directory, "calls.jsonl");
  const sentinel = join(venv, "keep-me");

  await writeFile(python, fakePython);
  await chmod(python, 0o755);
  await writeFile(validator, 'console.log("validated " + process.argv[2]);\n');
  await mkdir(skill);
  await writeFile(calls, "");

  function run(creationFails = false) {
    const env: NodeJS.ProcessEnv = {
      ...process.env,
      PYTHON: python,
      CODEX_SKILL_QUICK_VALIDATE: validator,
      XDG_CACHE_HOME: cache,
      TEST_VENV: venv,
      TEST_CALLS: calls,
      TEST_VENV_CREATION_FAILS: creationFails ? "1" : "0",
    };
    delete env.CODEX_SKILL_VALIDATE_VENV;
    const result = spawnSync("bash", [wrapperPath, skill], {
      env,
      encoding: "utf8",
      timeout: 10_000,
    });
    assert.ifError(result.error);
    return result;
  }

  async function recordedCalls() {
    const log = await readFile(calls, "utf8");
    return log.trim().split("\n").filter(Boolean).map((line) => JSON.parse(line));
  }

  return { run, recordedCalls, venv, python, venvPython, validator, skill, sentinel };
}

test("repairs an interrupted virtualenv creation before installing the pinned PyYAML", async (t) => {
  // given
  const fixture = await createFixture(t);
  const failedCreation = fixture.run(true);
  assert.equal(failedCreation.status, 1);
  assert.match(failedCreation.stderr, /ensurepip is not available/);
  assert.equal(existsSync(fixture.venvPython), true);
  await writeFile(fixture.sentinel, "preserve existing files");
  assert.equal(existsSync(join(fixture.venv, "pip-installed")), false);

  // when
  const repaired = fixture.run();

  // then
  assert.equal(repaired.status, 0, repaired.stderr);
  assert.equal(repaired.stdout.trim(), "validated " + fixture.skill);
  assert.equal(await readFile(fixture.sentinel, "utf8"), "preserve existing files");
  assert.equal(await readFile(join(fixture.venv, "yaml-version"), "utf8"), "6.0.2");
  assert.deepEqual(await fixture.recordedCalls(), [
    ["-m", "venv", fixture.venv],
    ["-", "6.0.2"],
    ["-m", "pip", "--version"],
    ["-m", "venv", fixture.venv],
    ["-m", "pip", "install", "--disable-pip-version-check", "--quiet", "PyYAML==6.0.2"],
    [fixture.validator, fixture.skill],
  ]);
});

test("reuses a virtualenv with pinned PyYAML even when pip is absent", async (t) => {
  // given
  const fixture = await createFixture(t);
  await mkdir(dirname(fixture.venvPython), { recursive: true });
  await copyFile(fixture.python, fixture.venvPython);
  await chmod(fixture.venvPython, 0o755);
  await writeFile(join(fixture.venv, "yaml-version"), "6.0.2");

  // when
  const reused = fixture.run();

  // then
  assert.equal(reused.status, 0, reused.stderr);
  assert.equal(reused.stdout.trim(), "validated " + fixture.skill);
  assert.equal(existsSync(join(fixture.venv, "pip-installed")), false);
  assert.deepEqual(await fixture.recordedCalls(), [
    ["-", "6.0.2"],
    [fixture.validator, fixture.skill],
  ]);
});
