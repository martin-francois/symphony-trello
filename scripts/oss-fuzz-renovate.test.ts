import assert from "node:assert/strict";
import {test} from "node:test";
import jsonata from "jsonata";

import {RENOVATE_CONFIG} from "./test-support/renovate-config.ts";
const now = Date.parse("2026-12-14T12:00:00.000Z");
const cutoff = "2026-12-07T12:00:00.000Z";
const day = 86_400_000;
const prefix = "infrastructure-public-image-ubuntu-24-04-";

for (const [image, suffix, extraAliases] of [
  ["base-builder-jvm", "20261207030022", []],
  ["clusterfuzzlite-run-fuzzers", "8acb266b-2339-4cba-ba63-0463ac53cdc4", ["ubuntu-24-04-v1"]],
] as const) {
  const path = `projects/oss-fuzz-base/locations/us/repositories/gcr.io/packages/${image}`;
  const manifest = (digit: string, createTime: string, ...tags: string[]) => {
    const name = `${path}/versions/sha256:${digit.repeat(64)}`;
    return {
      name,
      createTime,
      metadata: {mediaType: "application/vnd.docker.distribution.manifest.v2+json"},
      relatedTags: tags.map((tag) => ({name: `${path}/tags/${tag}`, version: name})),
    };
  };
  const build = (digit: string) => prefix + digit + suffix.slice(1);
  const current = manifest("a", new Date(now).toISOString(), build("1"), "latest", "v1", "ubuntu-24-04", ...extraAliases);
  const mature = manifest("b", cutoff, build("2"));
  const old = new Date(now - 8 * day).toISOString();
  const transform = RENOVATE_CONFIG.customDatasources?.[`oss-fuzz-${image}`]?.transformTemplates?.[0];
  assert.ok(transform);
  const lookup = (...versions: ReturnType<typeof manifest>[]) =>
    jsonata(transform.replaceAll("$millis()", String(now))).evaluate({versions});

  test(`${image} offers the newest eligible v1 digest, including the exact seven-day boundary`, async () => {
    const fresh = manifest("c", "2026-12-07T12:00:00.001Z", build("3"));
    const older = manifest("d", old, build("4"));
    const result = await lookup(current, fresh, mature, older);
    assert.deepEqual(structuredClone(result.releases), [
      {version: "v1", digest: "sha256:" + "b".repeat(64), releaseTimestamp: cutoff},
    ]);
    assert.deepEqual((await lookup(current, fresh)).releases, []);
  });

  test(`${image} ignores unrelated tags, other packages and provenance attachments`, async () => {
    const experimental = manifest("d", cutoff, build("4"), "testing-only");
    const another = {...mature, name: mature.name.replace(image, "other-package")};
    const provenance = {...mature, metadata: {mediaType: "application/vnd.oci.image.index.v1+json"}};
    const result = await lookup(current, experimental, another, provenance, manifest("e", cutoff));
    assert.deepEqual(result.releases, []);
  });

  test(`${image} rejects a changed v1 family and ambiguous timestamps`, async () => {
    const unknown = manifest("f", new Date(now).toISOString(), "v1", "latest", "unknown");
    await assert.rejects(lookup(unknown, mature), {code: "D3141"});
    await assert.rejects(lookup(current, manifest("e", current.createTime, build("3")), mature), {code: "D3141"});
    await assert.rejects(lookup(current, manifest("d", cutoff, build("4")), mature), {code: "D3141"});
  });
}
