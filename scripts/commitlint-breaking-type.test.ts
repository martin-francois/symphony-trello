import assert from "node:assert/strict";
import { createRequire } from "node:module";
import test from "node:test";

type Commit = { header: string; type: string; notes: { title: string; text: string }[] };

const config = createRequire(import.meta.url)("../commitlint.config.cjs");
const rule: (commit: Commit) => [boolean, string] = config.plugins[0].rules["breaking-change-affects-users"];
const FOOTER = [{ title: "BREAKING CHANGE", text: "synthetic" }];

for (const { header, type, notes, accepted } of [
  { header: "feat!: x", type: "feat", notes: FOOTER, accepted: true },
  { header: "fix(setup)!: x", type: "fix", notes: FOOTER, accepted: true },
  { header: "chore: x", type: "chore", notes: [], accepted: true },
  { header: "chore!: x", type: "chore", notes: [], accepted: false },
  { header: "ci(release)!: x", type: "ci", notes: [], accepted: false },
  { header: "docs: x", type: "docs", notes: FOOTER, accepted: false },
]) {
  test(`${header} with ${notes.length} breaking footers is ${accepted ? "accepted" : "rejected"}`, () => {
    // when
    const [valid, message] = rule({ header, type, notes });

    // then
    assert.equal(valid, accepted, message);
  });
}

test("the rule applies to titles and commit messages", () => {
  // when
  const messageConfig = createRequire(import.meta.url)("../commitlint.message.config.cjs");

  // then
  assert.deepEqual(config.rules["breaking-change-affects-users"], [2, "always"]);
  assert.deepEqual(messageConfig.extends, ["./commitlint.config.cjs"]);
});
