import assert from "node:assert/strict";
import {mkdtempSync, readFileSync, rmSync, writeFileSync} from "node:fs";
import {tmpdir} from "node:os";
import {join} from "node:path";
import test from "node:test";
import {materializeReadmeDemoTiming} from "./readme-demo-timing.ts";

function createDemoFixture(t: test.TestContext, normalWpm: number, reflectiveWpm: number): string {
  const demoDir = mkdtempSync(join(tmpdir(), "readme-demo-timing-"));
  t.after(() => rmSync(demoDir, {recursive: true, force: true}));
  // The HTML and destination are test-owned constants; neither contains external input.
  writeFileSync(
    join(demoDir, "index.html"), // nosemgrep: javascript.lang.security.audit.unknown-value-with-script-tag.unknown-value-with-script-tag
    `
      <div id="root" data-duration="0">
        <section
          id="s01"
          class="clip"
          data-start="0"
          data-duration="2"
          data-reading-pace="normal"
        ><h1 data-reading-copy>one two three four five</h1></section>
        <section
          id="s02"
          class="clip move-scene"
          data-start="s01"
          data-duration="3"
          data-reading-pace="normal"
        ><header class="cap" data-reading-copy>one two three four five</header></section>
        <section
          id="s03"
          class="clip move-scene"
          data-start="s02"
          data-duration="4"
          data-reading-pace="reflective"
        ><header class="cap" data-reading-copy>one two three four</header></section>
      </div>
      <script>
        const NORMAL_READING_WORDS_PER_MINUTE = ${normalWpm};
        const REFLECTIVE_READING_WORDS_PER_MINUTE = ${reflectiveWpm};
      </script>
    `,
    "utf8",
  );
  return demoDir;
}

test("materializes all demo timings from the two reading-rate constants", (t) => {
  // given
  const demoDir = createDemoFixture(t, 75, 50);

  // when
  const timing = materializeReadmeDemoTiming(demoDir);

  // then
  assert.equal(timing.duration, 12.8);
  assert.deepEqual([...timing.sceneStarts], [["s01", 0], ["s02", 4], ["s03", 8]]);
  const html = readFileSync(join(demoDir, "index.html"), "utf8");
  assert.match(html, /id="root" data-duration="12\.8" data-timing-resolved/);
  assert.match(html, /id="s02"[\s\S]*?data-start="4"[\s\S]*?data-duration="4"/);
  assert.match(html, /id="s03"[\s\S]*?data-start="8"[\s\S]*?data-duration="4\.8"/);
});

test("changing one reading-rate constant recalculates the complete timeline", (t) => {
  // given
  const demoDir = createDemoFixture(t, 30, 50);

  // when
  const timing = materializeReadmeDemoTiming(demoDir);

  // then
  assert.equal(timing.duration, 24.8);
  assert.equal(timing.sceneStarts.get("s03"), 20);
});

test("counts only explicitly marked authored copy", (t) => {
  // given
  const demoDir = createDemoFixture(t, 60, 60);
  const htmlPath = join(demoDir, "index.html");
  const html = readFileSync(htmlPath, "utf8").replace(
    "</header></section>",
    "</header><article>decorative workpad words are not reading copy</article></section>",
  );
  writeFileSync(htmlPath, html, "utf8");

  // when
  const timing = materializeReadmeDemoTiming(demoDir);

  // then
  assert.equal(timing.duration, 14);
});

test("a scene longer than its reading time keeps its designed length", (t) => {
  // given
  const demoDir = createDemoFixture(t, 75, 50);
  const htmlPath = join(demoDir, "index.html");
  const html = readFileSync(htmlPath, "utf8").replace('data-duration="3"', 'data-duration="9"');
  writeFileSync(htmlPath, html, "utf8");

  // when
  const timing = materializeReadmeDemoTiming(demoDir);

  // then
  assert.equal(timing.duration, 17.8);
  assert.equal(timing.sceneStarts.get("s03"), 13);
});

test("words outside the caption get reading time too", (t) => {
  // given
  const demoDir = createDemoFixture(t, 60, 60);
  const htmlPath = join(demoDir, "index.html");
  const html = readFileSync(htmlPath, "utf8")
    .replace('data-duration="3"', 'data-duration="3" data-extra-words="7"');
  writeFileSync(htmlPath, html, "utf8");

  // when
  const timing = materializeReadmeDemoTiming(demoDir);

  // then
  assert.equal(timing.sceneStarts.get("s03"), 17);
});
