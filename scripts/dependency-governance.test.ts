import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { parse } from "yaml";
import { applyRegexUpdate, extractRegexDependencies } from "./test-support/renovate-regex-manager.ts";
import { RENOVATE_CONFIG, matchesRegexOrGlobList, type RenovatePackageRule } from "./test-support/renovate-config.ts";

const POM = readFileSync(new URL("../pom.xml", import.meta.url), "utf8");
const CONFIDENCE_MAP = readFileSync(
  new URL("../docs/testing/dependency-upgrade-confidence.md", import.meta.url),
  "utf8",
);
const CI_WORKFLOW = readFileSync(
  new URL("../.github/workflows/ci.yml", import.meta.url),
  "utf8",
);

const PROJECT_ARTIFACTS = new Set([
  "${quarkus.platform.artifact-id}",
  "symphony-trello",
]);

test("Renovate owns both commitlint packages", () => {
  // given
  const path = "scripts/commitlint-versions";
  const content = readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

  // when
  const pins = extractRegexDependencies(path, content);

  // then
  assert.deepEqual(
    pins.map(({ depName, datasource }) => ({ depName, datasource })).sort(
      (left, right) => (left.depName ?? "").localeCompare(right.depName ?? ""),
    ),
    [
      { depName: "@commitlint/cli", datasource: "npm" },
      { depName: "@commitlint/config-conventional", datasource: "npm" },
    ],
    `${path} must expose exactly both commitlint packages to Renovate`,
  );
  assert.deepEqual(
    pins.filter(({ depName, currentValue }) => !content.includes(`"${depName}@${currentValue}"`)),
    [],
    `Renovate must read each full version pinned in ${path}`,
  );
});

test("Renovate updates the actual Palantir formatter pin without changing other POM content", () => {
  // given
  const formatterPins = extractRegexDependencies("pom.xml", POM).filter(
    ({ depName }) => depName === "com.palantir.javaformat:palantir-java-format",
  );
  assert.equal(formatterPins.length, 1, "the configured formatter must have exactly one Renovate owner");
  const [formatter] = formatterPins;
  assert.ok(formatter, "the configured formatter version must be extracted");
  assert.equal(formatter.datasource, "maven");

  // when
  const updated = applyRegexUpdate(POM, formatter, "99.0.0");

  // then
  assert.match(updated, /<palantirJavaFormat>\s*<version>99\.0\.0<\/version>/u);
  assert.equal(updated.replace("99.0.0", formatter.currentValue), POM);
});

// A row documents its artifacts only when both evidence cells are filled; a name that appears in
// prose, or beside an empty cell, proves nothing about the required check.
function artifactsWithEvidence(confidenceMap: string): Set<string> {
  const documented = new Set<string>();

  for (const row of confidenceMap.split("\n")) {
    const cells = row
      .split("|")
      .slice(1, -1)
      .map((cell) => cell.trim());
    const [artifacts, failureSurface, requiredDetection] = cells;
    if (
      cells.length !== 3 ||
      artifacts === undefined ||
      failureSurface === undefined ||
      requiredDetection === undefined ||
      failureSurface === "" ||
      requiredDetection === ""
    ) {
      continue;
    }

    for (const match of artifacts.matchAll(/`([^`]+)`/gu)) {
      if (match[1] !== undefined) {
        documented.add(match[1]);
      }
    }
  }

  return documented;
}

test("every Maven dependency and plugin has upgrade-confidence evidence", () => {
  // given
  const declaredArtifacts = [
    ...new Set(
      [...POM.matchAll(/<artifactId>([^<]+)<\/artifactId>/gu)].map(
        (match) => match[1],
      ),
    ),
  ].filter(
    (artifact): artifact is string =>
      artifact !== undefined && !PROJECT_ARTIFACTS.has(artifact),
  );
  const documented = artifactsWithEvidence(CONFIDENCE_MAP);

  // when
  const missingEvidence = declaredArtifacts.filter(
    (artifact) => !documented.has(artifact),
  );

  // then
  assert.deepEqual(
    missingEvidence,
    [],
    "every Maven artifact must name its required update checks",
  );
});

test("an artifact without both evidence cells has no upgrade-confidence evidence", () => {
  // given
  const confidenceMap = [
    "| Dependencies and plugins | Primary failure surface | Required detection |",
    "| ------------------------ | ----------------------- | ------------------ |",
    "| `documented-artifact`    | Configuration parsing   | Parser tests       |",
    "| `missing-detection`      | Configuration parsing   |                    |",
    "| `missing-surface`        |                         | Parser tests       |",
    "",
    "The map also mentions `prose-only-artifact` outside the table.",
  ].join("\n");

  // when
  const documented = artifactsWithEvidence(confidenceMap);

  // then
  assert.deepEqual([...documented], ["documented-artifact"]);
});

test("Renovate validation is reproducible and permits only required builds", () => {
  // given
  const expectedCommand =
    "pnpm dlx --allow-build=core-js-pure --allow-build=dtrace-provider " +
    "--allow-build=protobufjs --allow-build=re2 --package renovate@45.30.10 " +
    "renovate-config-validator renovate.json --strict";
  const ciWorkflow = parse(CI_WORKFLOW) as {
    jobs?: {
      renovate?: {
        steps?: Array<{ name?: unknown; run?: unknown }>;
      };
    };
  };

  // when
  const validationCommand = ciWorkflow.jobs?.renovate?.steps?.find(
    ({ name }) => name === "Validate Renovate config",
  )?.run;

  // then
  assert.equal(validationCommand, expectedCommand);
});

function allowedVersionsHoldsFor(packageName: string): Array<string | undefined> {
  return RENOVATE_CONFIG.packageRules
    .filter(
      ({ allowedVersions, enabled, matchDatasources, matchPackageNames }) =>
        allowedVersions !== undefined &&
        enabled !== false &&
        (matchDatasources === undefined || matchDatasources.includes("maven")) &&
        matchPackageNames !== undefined &&
        matchesRegexOrGlobList(matchPackageNames, packageName),
    )
    .map(({ allowedVersions }) => allowedVersions);
}

test("Renovate groups Quarkus and validator majors that share Jackson nodes", () => {
  // given
  const validator = "com.networknt:json-schema-validator";

  // when
  const group = RENOVATE_CONFIG.packageRules.find(({ groupSlug }) => groupSlug === "quarkus-json-schema");

  // then
  assert.ok(group?.groupName);
  assert.equal(RENOVATE_CONFIG.separateMajorMinor, true);
  assert.deepEqual(group.matchPackageNames?.toSorted(), [
    validator,
    "io.quarkus.platform:quarkus-bom",
    "io.quarkus.platform:quarkus-maven-plugin",
  ]);
  assert.equal(group.separateMultipleMajor, false, "Quarkus and the validator use different major numbers");
  assert.deepEqual(allowedVersionsHoldsFor(validator), []);
});

function pomElementValue(xml: string, name: "artifactId" | "groupId" | "scope"): string | undefined {
  // Maven trims element values, so surrounding whitespace does not change the coordinates.
  return new RegExp(`<${name}>([^<]*)</${name}>`, "u").exec(xml)?.[1]?.trim();
}

/** The POM without its comments, which cannot nest in XML, so a commented-out element never counts. */
function pomOutsideComments(): string {
  let text = "";
  let position = 0;
  for (let start = POM.indexOf("<!--"); start !== -1; start = POM.indexOf("<!--", position)) {
    text += POM.slice(position, start);
    const end = POM.indexOf("-->", start + "<!--".length);
    if (end === -1) {
      return text;
    }
    position = end + "-->".length;
  }
  return text + POM.slice(position);
}

function pomImportsBom(groupId: string, artifactId: string): boolean {
  return [...pomOutsideComments().matchAll(/<dependency>[\s\S]*?<\/dependency>/gu)].some(
    ([dependency]) =>
      pomElementValue(dependency, "groupId") === groupId &&
      pomElementValue(dependency, "artifactId") === artifactId &&
      pomElementValue(dependency, "scope") === "import",
  );
}

test("Renovate keeps the Jackson 3 security override on the Quarkus BOM's 3.1 line", () => {
  // given
  const overrideImported = pomImportsBom("tools.jackson", "jackson-bom");

  // when
  const holds = allowedVersionsHoldsFor("tools.jackson:jackson-bom");

  // then
  // The hold lives exactly as long as the override that SecurityOverrideExpiryTest guards.
  assert.deepEqual(
    holds,
    overrideImported ? ["(,3.2)"] : [],
    overrideImported
      ? "pom.xml imports the tools.jackson:jackson-bom security override, so renovate.json must hold it below 3.2"
      : "pom.xml no longer imports tools.jackson:jackson-bom: remove its Renovate hold, this test, and its note in " +
          "docs/agents/dependency-updates.md, then follow the remaining steps in " +
          "https://github.com/martin-francois/symphony-trello/issues/1520",
  );
});

test("the OpenTofu version is pinned once per owner and the owners agree", () => {
  // given
  const ciWorkflow = parse(CI_WORKFLOW) as {
    jobs?: {"posthog-infra"?: {steps?: Array<{uses?: unknown; with?: {tofu_version?: unknown}}>}};
  };
  const miseConfig = readFileSync("infra/posthog/mise.toml", "utf8");
  const renovateConfig = JSON.parse(readFileSync("renovate.json", "utf8")) as {
    customManagers?: Array<{depNameTemplate?: string}>;
  };

  // when
  const workflowVersion = ciWorkflow.jobs?.["posthog-infra"]?.steps?.find(
    ({uses}) => typeof uses === "string" && uses.startsWith("opentofu/setup-opentofu@"),
  )?.with?.tofu_version;
  const miseVersion = /opentofu\s*=\s*"([^"]+)"/.exec(miseConfig)?.[1];
  const manager = renovateConfig.customManagers?.find(({depNameTemplate}) => depNameTemplate === "opentofu/opentofu");

  const registryRule = (renovateConfig as {packageRules?: Array<{matchDatasources?: string[]; registryUrls?: string[]}>}).packageRules?.find(
    ({matchDatasources}) => matchDatasources?.includes("terraform-provider"),
  );

  // then
  assert.deepEqual(registryRule?.registryUrls, ["https://registry.opentofu.org"]);
  assert.equal(workflowVersion, miseVersion);
  assert.equal(manager, undefined, "the built-in GitHub Actions manager owns the action input");
  const releaseRule = RENOVATE_CONFIG.packageRules.find(({matchPackageNames}) => matchPackageNames?.includes("opentofu/opentofu"));
  const extraction = (releaseRule as {extractVersion?: string} | undefined)?.extractVersion;
  assert.ok(extraction, "both owners must extract the version from the release tag");
  assert.equal(new RegExp(extraction).exec("v99.1.2")?.groups?.["version"], "99.1.2");
});

// Renovate's mise manager reports the `opentofu` tool as package opentofu/opentofu from GitHub
// releases; the built-in GitHub Actions manager reports the same package for tofu_version.
const OPENTOFU_PINS = [
  {source: "infra/posthog/mise.toml", declaration: /^opentofu\s*=/m, manager: "mise", depType: "tools", packageName: "opentofu/opentofu", datasource: "github-releases"},
  {source: ".github/workflows/ci.yml", declaration: /tofu_version:\s*\d+\.\d+\.\d+/, manager: "github-actions", depType: "uses-with", packageName: "opentofu/opentofu", datasource: "github-releases"},
] as const;

type OpenTofuPin = (typeof OPENTOFU_PINS)[number];

const OPENTOFU_PIN_MATCHERS = {
  matchPackageNames: (pin: OpenTofuPin) => pin.packageName,
  matchDatasources: (pin: OpenTofuPin) => pin.datasource,
  matchManagers: (pin: OpenTofuPin) => pin.manager,
  matchDepTypes: (pin: OpenTofuPin) => pin.depType,
} as const satisfies Partial<Record<keyof RenovatePackageRule, (pin: OpenTofuPin) => string>>;

// A rule can reach the pin unless one of the matchers above excludes it; other matchers, such as
// update types, are assumed to match, so a broad rule counts against the pinDigests guard below.
function ruleCanReach(rule: RenovatePackageRule, pin: OpenTofuPin): boolean {
  return Object.entries(OPENTOFU_PIN_MATCHERS).every(([key, value]) => {
    const patterns = rule[key as keyof typeof OPENTOFU_PIN_MATCHERS];
    return patterns === undefined || matchesRegexOrGlobList(patterns, value(pin));
  });
}

// Renovate applies package rules in order, so the last rule that sets the option wins.
function openTofuPinSetting<K extends keyof RenovatePackageRule>(pin: OpenTofuPin, option: K): RenovatePackageRule[K] | undefined {
  return RENOVATE_CONFIG.packageRules.filter((rule) => option in rule && ruleCanReach(rule, pin)).at(-1)?.[option];
}

test("one Renovate group moves both OpenTofu pins, since each alone would fail the agreement test", () => {
  // given
  for (const pin of OPENTOFU_PINS) {
    assert.match(readFileSync(pin.source, "utf8"), pin.declaration, `${pin.source} no longer declares the OpenTofu version`);
  }

  // when
  const groups = OPENTOFU_PINS.map((pin) => openTofuPinSetting(pin, "groupName"));

  // then
  assert.equal(typeof groups[0], "string", "the OpenTofu pins need a Renovate group");
  assert.equal(groups[1], groups[0]);
});

test("Renovate looks up no digest for the OpenTofu pins, so the tofu_version update is not dropped", () => {
  // given
  // With pinDigests on, Renovate looks up the commit of tag X.Y.Z for tofu_version, but OpenTofu
  // tags its releases vX.Y.Z. The lookup fails and Renovate drops that update while the mise pin
  // still moves, which fails the agreement test above. Neither pin has a digest, and Renovate does
  // not retry with the prefix (https://github.com/renovatebot/renovate/pull/47155).
  const repositoryDefault = RENOVATE_CONFIG.pinDigests;

  // when
  const pinDigests = OPENTOFU_PINS.map((pin) => openTofuPinSetting(pin, "pinDigests") ?? repositoryDefault);

  // then
  assert.equal(repositoryDefault, true, "the OpenTofu pinDigests override exists only because digest pinning is on by default");
  assert.deepEqual(pinDigests, [false, false], "the last package rule that reaches each OpenTofu pin must set pinDigests to false");
});
