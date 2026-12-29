import assert from "node:assert/strict";
import {execFileSync, spawnSync} from "node:child_process";
import {mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync} from "node:fs";
import {tmpdir} from "node:os";
import {dirname, join} from "node:path";
import test from "node:test";
import {parse} from "yaml";
import {
  APACHE_RELEASE_AGE_RULE,
  isApacheReleaseAgeRule,
  matchesMajor,
  matchesNonMajor,
  RENOVATE_CONFIG,
} from "./test-support/renovate-config.ts";
import {loadWorkflowScript, withEnvironment, workflowScriptPath} from "./test-support/workflow-script.ts";

interface PullRequest {
  readonly base: {readonly ref: string; readonly repo: {readonly full_name: string}};
  readonly head: {
    readonly ref: string;
    readonly repo: {readonly full_name: string};
    readonly sha: string;
  };
  readonly html_url: string;
  readonly labels: readonly {readonly name: string}[];
  readonly number: number;
  readonly state: string;
  readonly user: {readonly login: string};
}

interface CommitStatus {
  readonly context: string;
  readonly description: string;
  readonly owner: string;
  readonly repo: string;
  readonly sha: string;
  readonly state: string;
  readonly target_url: string;
}

interface WorkflowStep {
  readonly name?: unknown;
  readonly run?: unknown;
  readonly uses?: unknown;
  readonly with?: Readonly<Record<string, unknown>>;
}

interface WorkflowDocument {
  readonly jobs?: Readonly<
    Record<
      string,
      {
        readonly "runs-on"?: unknown;
        readonly steps?: readonly WorkflowStep[];
      }
    >
  >;
}

const WORKFLOW = readFileSync(
  new URL("../.github/workflows/openrewrite-renovate.yml", import.meta.url),
  "utf8",
);
const CI_WORKFLOW = readFileSync(new URL("../.github/workflows/ci.yml", import.meta.url), "utf8");
const PRIVATE_CONTEXT_WORKFLOW = readFileSync(
  new URL("../.github/workflows/private-context.yml", import.meta.url),
  "utf8",
);
const PACKAGE = JSON.parse(
  readFileSync(new URL("../package.json", import.meta.url), "utf8"),
) as {readonly packageManager?: string};
const PNPM_LOCK = readFileSync(new URL("../pnpm-lock.yaml", import.meta.url), "utf8");
const PNPM_WORKSPACE = parse(
  readFileSync(new URL("../pnpm-workspace.yaml", import.meta.url), "utf8"),
) as {
  readonly minimumReleaseAge?: number;
  // Two settings that would leave minimumReleaseAge present but inert. Typed here so the
  // test below can assert they stay unset; see "Nothing quietly exempts a package".
  readonly minimumReleaseAgeIgnoreMissingTime?: boolean;
  readonly minimumReleaseAgeStrict?: boolean;
  readonly pmOnFail?: string;
  readonly trustLockfile?: boolean;
};
const SCRIPTS = new URL("./", import.meta.url);
const POWERSHELL_IMAGE_CHECK_INPUTS = [
  "scripts/pwsh-docker.sh",
  "scripts/check-pwsh-docker",
  "src/test/java/ch/fmartin/symphony/trello/setup/InstallerScriptTest.java",
];
const OPENREWRITE_GENERATION = [
  "run-openrewrite-maintenance",
  "run-openrewrite-maintenance-container",
]
  .map((name) => readFileSync(new URL(name, SCRIPTS), "utf8"))
  .join("\n");
const OPENREWRITE_PUBLICATION = [
  "find-openrewrite-derived-pr",
  "require-openrewrite-publication",
  "publish-openrewrite-result",
]
  .map((name) => readFileSync(new URL(name, SCRIPTS), "utf8"))
  .join("\n");
const OPENREWRITE_WORKFLOW_FILE = "openrewrite-renovate.yml";
const RESOLVE_SCRIPT = loadWorkflowScript(OPENREWRITE_WORKFLOW_FILE, "Resolve OpenRewrite Renovate pull requests");
const ATTEST_SCRIPT = loadWorkflowScript(OPENREWRITE_WORKFLOW_FILE, "Attest the Renovate source sender");
const REPORT_SCRIPT = loadWorkflowScript(OPENREWRITE_WORKFLOW_FILE, "Report source validation");
const CI_OPENREWRITE = `${CI_WORKFLOW}\n${readFileSync(new URL("run-openrewrite-ci", SCRIPTS), "utf8")}`;
const WORKFLOW_DIRECTORY = new URL("../.github/workflows/", import.meta.url);
const PNPM_COMMAND = /(?:^|[\s;&|(])pnpm(?=\s|$)/mu;
const PNPM_SETUP_ACTION = "pnpm/action-setup";
const SETUP_NODE_ACTION = "actions/setup-node";
const CANDIDATE: PullRequest = {
  base: {ref: "main", repo: {full_name: "owner/repo"}},
  head: {
    ref: "renovate/openrewrite-toolchain",
    repo: {full_name: "owner/repo"},
    sha: "1111111111111111111111111111111111111111",
  },
  html_url: "https://github.com/owner/repo/pull/42",
  labels: [{name: "dependencies"}, {name: "openrewrite"}],
  number: 42,
  state: "open",
  user: {login: "renovate[bot]"},
};

/** The source of the module a github-script step loads, for the job-slice assertions below. */
function workflowScriptSource(stepName: string): string {
  return readFileSync(new URL(`../${workflowScriptPath(OPENREWRITE_WORKFLOW_FILE, stepName)}`, import.meta.url), "utf8");
}

/** Every workflow file name with its text. */
function readWorkflows(): {readonly fileName: string; readonly text: string}[] {
  return readdirSync(WORKFLOW_DIRECTORY)
    .filter((name) => /\.ya?ml$/u.test(name))
    .map((fileName) => ({
      fileName,
      text: readFileSync(new URL(fileName, WORKFLOW_DIRECTORY), "utf8"),
    }));
}

/**
 * Whether a run step calls pnpm itself or through a repository script it names. Only the named
 * script is read, not scripts it calls in turn. The OpenRewrite workflow runs some scripts from a
 * second checkout of this repository under `trusted/`.
 */
function stepRunsPnpm({run}: WorkflowStep): boolean {
  if (typeof run !== "string") {
    return false;
  }
  const scripts = [...run.matchAll(/(?:trusted\/)?(scripts\/[\w./-]+)/gu)].map(
    ([, script]) => readFileSync(new URL(`../${script}`, import.meta.url), "utf8"),
  );
  return [run, ...scripts].some((command) => PNPM_COMMAND.test(command));
}

function stepUses({uses}: WorkflowStep, action: string): boolean {
  return typeof uses === "string" && uses.startsWith(`${action}@`);
}

async function resolve(
  eventName: "pull_request_target" | "schedule" | "workflow_dispatch",
  pullRequest: PullRequest | undefined,
  openPullRequests: readonly PullRequest[] = [],
  requestedPullRequest = "",
  payloadAction = "",
  payloadLabel = "",
): Promise<{readonly failures: readonly string[]; readonly numbers: readonly number[]}> {
  const failures: string[] = [];
  let output = "[]";
  const listPullRequests = async (): Promise<void> => {};
  const github = {
    paginate: async (): Promise<readonly PullRequest[]> => openPullRequests,
    rest: {
      pulls: {
        get: async (): Promise<{readonly data: PullRequest}> => {
          assert.ok(pullRequest);
          return {data: pullRequest};
        },
        list: listPullRequests,
      },
    },
  };
  const core = {
    setFailed: (message: string): void => {
      failures.push(message);
    },
    setOutput: (name: string, value: unknown): void => {
      if (name === "pull_request_numbers") {
        output = String(value);
      }
    },
  };
  const context = {
    eventName,
    payload: {action: payloadAction, label: {name: payloadLabel}, pull_request: pullRequest},
    repo: {owner: "owner", repo: "repo"},
  };

  await withEnvironment(
    {
      GENERATED_BRANCH_PREFIX: "automation/openrewrite/renovate-",
      REQUESTED_PULL_REQUEST: requestedPullRequest,
    },
    () => RESOLVE_SCRIPT({context, github, core}),
  );
  return {failures, numbers: JSON.parse(output) as number[]};
}

async function runFreshnessScript(
  stepName:
    | "Invalidate stale generated source"
    | "Invalidate generated result before reconciliation"
    | "Verify current Renovate source",
  payload: PullRequest,
  source: PullRequest,
  generatedPullRequests: readonly PullRequest[],
  generatedParentSha: string,
  provenanceStatuses: readonly unknown[] = [
    {
      context: "OpenRewrite source provenance",
      creator: {login: "github-actions[bot]"},
      description: "Source SHA delivered by Renovate",
      state: "success",
      target_url: source.html_url,
    },
  ],
  associatedPullRequests?: readonly PullRequest[],
): Promise<{readonly failures: readonly string[]; readonly statuses: readonly CommitStatus[]}> {
  const failures: string[] = [];
  const statuses: CommitStatus[] = [];
  const listPullRequests = async (): Promise<void> => {};
  const listCommitStatusesForRef = async (): Promise<void> => {};
  const listPullRequestsAssociatedWithCommit = async (): Promise<void> => {};
  const github = {
    paginate: async (method: unknown): Promise<readonly unknown[]> => {
      if (method === listPullRequests) {
        return generatedPullRequests;
      }
      if (method === listCommitStatusesForRef) {
        return provenanceStatuses;
      }
      return associatedPullRequests ?? [payload];
    },
    rest: {
      pulls: {
        get: async (): Promise<{readonly data: PullRequest}> => ({data: source}),
        list: listPullRequests,
      },
      repos: {
        createCommitStatus: async (status: CommitStatus): Promise<void> => {
          statuses.push(status);
        },
        listCommitStatusesForRef,
        getCommit: async (): Promise<{
          readonly data: {readonly parents: readonly {readonly sha: string}[]};
        }> => ({data: {parents: [{sha: generatedParentSha}]}}),
        listPullRequestsAssociatedWithCommit,
      },
    },
  };
  const core = {
    setFailed: (message: string): void => {
      failures.push(message);
    },
  };
  const context = {
    payload: {pull_request: payload},
    repo: {owner: "owner", repo: "repo"},
  };

  await withEnvironment(
    {
      GENERATED_BRANCH_PREFIX: "automation/openrewrite/renovate-",
      SOURCE_PULL_REQUEST: String(source.number),
    },
    () => loadWorkflowScript(OPENREWRITE_WORKFLOW_FILE, stepName)({context, github, core}),
  );
  return {failures, statuses};
}

async function attestSource(sender: string): Promise<readonly CommitStatus[]> {
  const statuses: CommitStatus[] = [];
  const github = {
    rest: {
      repos: {
        createCommitStatus: async (status: CommitStatus): Promise<void> => {
          statuses.push(status);
        },
      },
    },
  };
  const context = {
    payload: {
      action: "synchronize",
      pull_request: CANDIDATE,
      sender: {login: sender},
    },
    repo: {owner: "owner", repo: "repo"},
  };

  await ATTEST_SCRIPT({context, github, core: {}});
  return statuses;
}

async function reportSourceValidation(
  source: PullRequest,
  environment: Readonly<Record<string, string>>,
): Promise<readonly CommitStatus[]> {
  const statuses: CommitStatus[] = [];
  const github = {
    rest: {
      pulls: {
        get: async (): Promise<{readonly data: PullRequest}> => ({data: source}),
      },
      repos: {
        createCommitStatus: async (status: CommitStatus): Promise<void> => {
          statuses.push(status);
        },
      },
    },
  };
  const context = {repo: {owner: "owner", repo: "repo"}};

  await withEnvironment(
    environment,
    () => REPORT_SCRIPT({context, github, core: {}}),
  );
  return statuses;
}

test("direct reconciliation accepts only the exact same-repository Renovate candidate", async () => {
  assert.deepEqual(await resolve("pull_request_target", CANDIDATE), {failures: [], numbers: [42]});
  assert.deepEqual(
    await resolve("pull_request_target", {...CANDIDATE, user: {login: "contributor"}}),
    {failures: [], numbers: []},
  );
  assert.deepEqual(
    await resolve("pull_request_target", {
      ...CANDIDATE,
      head: {...CANDIDATE.head, repo: {full_name: "fork/repo"}},
    }),
    {failures: [], numbers: []},
  );
});

test("scheduled reconciliation filters and orders open candidates", async () => {
  const otherPackage = {
    ...CANDIDATE,
    head: {...CANDIDATE.head, ref: "renovate/all"},
    number: 44,
    labels: [{name: "dependencies"}],
  };
  const laterCandidate = {...CANDIDATE, number: 43};
  const labelRemovedManagedSource = {
    ...CANDIDATE,
    labels: [{name: "dependencies"}],
    number: 46,
  };
  const generated = {
    ...otherPackage,
    head: {...otherPackage.head, ref: "automation/openrewrite/renovate-41"},
    number: 45,
    user: {login: "openrewrite-automation[bot]"},
  };

  const result = await resolve(
    "schedule",
    undefined,
    [otherPackage, generated, laterCandidate, labelRemovedManagedSource, CANDIDATE],
  );

  assert.deepEqual(result, {failures: [], numbers: [41, 42, 43, 46]});
});

test("an explicitly removed OpenRewrite label still schedules cleanup", async () => {
  const unlabeled = {...CANDIDATE, labels: [{name: "dependencies"}]};

  const result = await resolve(
    "pull_request_target",
    unlabeled,
    [],
    "",
    "unlabeled",
    "openrewrite",
  );

  assert.deepEqual(result, {failures: [], numbers: [42]});
});

test("editing a Renovate pull request away from main still schedules cleanup", async () => {
  const retargeted = {...CANDIDATE, base: {...CANDIDATE.base, ref: "maintenance"}};

  const result = await resolve("pull_request_target", retargeted, [], "", "edited");

  assert.deepEqual(result, {failures: [], numbers: [42]});
});

test("manual reconciliation rejects an invalid pull request number", async () => {
  const result = await resolve("workflow_dispatch", undefined, [], "not-a-number");

  assert.deepEqual(result.failures, ["Invalid pull request number: not-a-number"]);
  assert.deepEqual(result.numbers, []);
});

test("a source update immediately makes the previous generated head pending", async () => {
  const generated = {
    ...CANDIDATE,
    head: {
      ...CANDIDATE.head,
      ref: "automation/openrewrite/renovate-42",
      sha: "2222222222222222222222222222222222222222",
    },
    number: 43,
    user: {login: "openrewrite-automation[bot]"},
  };

  const result = await runFreshnessScript(
    "Invalidate stale generated source",
    CANDIDATE,
    CANDIDATE,
    [generated],
    "0000000000000000000000000000000000000000",
  );

  assert.deepEqual(result.failures, []);
  assert.deepEqual(result.statuses, [
    {
      context: "OpenRewrite update validation",
      description: "Validating Renovate PR #42",
      owner: "owner",
      repo: "repo",
      sha: CANDIDATE.head.sha,
      state: "pending",
      target_url: CANDIDATE.html_url,
    },
    {
      context: "OpenRewrite source freshness",
      description: "Waiting for current Renovate PR #42",
      owner: "owner",
      repo: "repo",
      sha: generated.head.sha,
      state: "pending",
      target_url: CANDIDATE.html_url,
    },
  ]);
});

test("source provenance follows the webhook sender rather than commit authorship", async () => {
  const renovate = await attestSource("renovate[bot]");
  assert.equal(renovate[0]?.context, "OpenRewrite source provenance");
  assert.equal(renovate[0]?.state, "success");
  assert.equal(renovate[0]?.sha, CANDIDATE.head.sha);

  const impersonator = await attestSource("maintainer");
  assert.equal(impersonator[0]?.state, "failure");
  assert.equal(impersonator[0]?.description, "Source SHA was not delivered by Renovate");
});

test("scheduled reconciliation makes a stale generated head pending before generation", async () => {
  const generated = {
    ...CANDIDATE,
    head: {
      ...CANDIDATE.head,
      ref: "automation/openrewrite/renovate-42",
      sha: "2222222222222222222222222222222222222222",
    },
    number: 43,
    user: {login: "openrewrite-automation[bot]"},
  };

  const result = await runFreshnessScript(
    "Invalidate generated result before reconciliation",
    CANDIDATE,
    CANDIDATE,
    [generated],
    "0000000000000000000000000000000000000000",
  );

  assert.deepEqual(result.failures, []);
  assert.equal(result.statuses[0]?.context, "OpenRewrite update validation");
  assert.equal(result.statuses[0]?.sha, CANDIDATE.head.sha);
  assert.equal(result.statuses[1]?.state, "pending");
  assert.equal(result.statuses[1]?.sha, generated.head.sha);
});

test("scheduled reconciliation fails before generation without trusted provenance", async () => {
  const generated = {
    ...CANDIDATE,
    head: {
      ...CANDIDATE.head,
      ref: "automation/openrewrite/renovate-42",
      sha: "2222222222222222222222222222222222222222",
    },
    number: 43,
    user: {login: "openrewrite-automation[bot]"},
  };
  const result = await runFreshnessScript(
    "Invalidate generated result before reconciliation",
    CANDIDATE,
    CANDIDATE,
    [generated],
    "0000000000000000000000000000000000000000",
    [],
  );

  assert.deepEqual(result.failures, ["Pull request #42 lacks trusted Renovate provenance"]);
  assert.equal(result.statuses[0]?.context, "OpenRewrite update validation");
  assert.equal(result.statuses[0]?.state, "failure");
  assert.equal(result.statuses[1]?.context, "OpenRewrite source freshness");
  assert.equal(result.statuses[1]?.state, "failure");
  assert.equal(result.statuses[1]?.sha, generated.head.sha);
});

test("a not-applicable status cannot substitute for Renovate sender provenance", async () => {
  const result = await runFreshnessScript(
    "Invalidate generated result before reconciliation",
    CANDIDATE,
    CANDIDATE,
    [],
    CANDIDATE.head.sha,
    [
      {
        context: "OpenRewrite source provenance",
        creator: {login: "github-actions[bot]"},
        description: "Not an OpenRewrite Renovate source",
        state: "success",
        target_url: CANDIDATE.html_url,
      },
    ],
  );

  assert.deepEqual(result.failures, ["Pull request #42 lacks trusted Renovate provenance"]);
  assert.equal(result.statuses[0]?.context, "OpenRewrite update validation");
  assert.equal(result.statuses[0]?.state, "failure");
});

test("ineligible source cleanup does not require trusted provenance", async () => {
  const ineligible = {...CANDIDATE, labels: [{name: "dependencies"}]};
  const result = await runFreshnessScript(
    "Invalidate generated result before reconciliation",
    ineligible,
    ineligible,
    [],
    ineligible.head.sha,
    [],
  );

  assert.deepEqual(result.failures, []);
  assert.equal(result.statuses[0]?.context, "OpenRewrite update validation");
  assert.equal(result.statuses[0]?.state, "failure");
});

test("only a current fully validated no-result source receives a successful gate", async () => {
  const successfulEnvironment = {
    GENERATED_CHANGES: "false",
    SOURCE_PULL_REQUEST: "42",
    SOURCE_SHA: CANDIDATE.head.sha,
    VALIDATION_PASSED: "true",
  };

  const successful = await reportSourceValidation(CANDIDATE, successfulEnvironment);
  assert.equal(successful[0]?.context, "OpenRewrite update validation");
  assert.equal(successful[0]?.state, "success");
  assert.equal(successful[0]?.sha, CANDIDATE.head.sha);

  const generated = await reportSourceValidation(CANDIDATE, {
    ...successfulEnvironment,
    GENERATED_CHANGES: "true",
  });
  assert.equal(generated[0]?.state, "failure");
  assert.equal(generated[0]?.description, "Generated changes require the derived pull request");

  const failed = await reportSourceValidation(CANDIDATE, {
    ...successfulEnvironment,
    VALIDATION_PASSED: "false",
  });
  assert.equal(failed[0]?.state, "failure");
  assert.equal(failed[0]?.description, "OpenRewrite update validation failed");

  const stale = await reportSourceValidation(
    {...CANDIDATE, head: {...CANDIDATE.head, sha: "2".repeat(40)}},
    successfulEnvironment,
  );
  assert.equal(stale[0]?.state, "failure");
});

test("a generated head passes only when its parent is the current eligible source", async () => {
  const generated = {
    ...CANDIDATE,
    head: {
      ...CANDIDATE.head,
      ref: "automation/openrewrite/renovate-42",
      sha: "2222222222222222222222222222222222222222",
    },
    number: 43,
    user: {login: "openrewrite-automation[bot]"},
  };

  const current = await runFreshnessScript(
    "Verify current Renovate source",
    generated,
    CANDIDATE,
    [],
    CANDIDATE.head.sha,
  );
  assert.deepEqual(current.failures, []);
  assert.equal(current.statuses[0]?.context, "OpenRewrite source provenance");
  assert.equal(current.statuses[0]?.state, "success");
  assert.equal(current.statuses[1]?.context, "OpenRewrite update validation");
  assert.equal(current.statuses[1]?.state, "success");
  assert.equal(current.statuses[2]?.context, "OpenRewrite source freshness");
  assert.equal(current.statuses[2]?.state, "success");

  const stale = await runFreshnessScript(
    "Verify current Renovate source",
    generated,
    CANDIDATE,
    [],
    "0000000000000000000000000000000000000000",
  );
  assert.deepEqual(stale.failures, [
    "Generated pull request does not match current Renovate PR #42",
  ]);
  assert.equal(stale.statuses[2]?.state, "failure");
});

test("an unrelated Renovate pull request receives not-applicable successes", async () => {
  const unrelatedRenovate = {
    ...CANDIDATE,
    head: {...CANDIDATE.head, ref: "renovate/all"},
  };

  const result = await runFreshnessScript(
    "Verify current Renovate source",
    unrelatedRenovate,
    CANDIDATE,
    [],
    CANDIDATE.head.sha,
  );

  assert.deepEqual(result.failures, []);
  assert.equal(result.statuses[0]?.state, "success");
  assert.equal(result.statuses[0]?.description, "Not an OpenRewrite Renovate source");
  assert.equal(result.statuses[1]?.state, "success");
  assert.equal(result.statuses[1]?.description, "Not an OpenRewrite Renovate source");
  assert.equal(result.statuses[2]?.state, "success");
  assert.equal(result.statuses[2]?.description, "Not a generated OpenRewrite pull request");
});

test("an unrelated pull request cannot overwrite statuses on a shared governed commit", async () => {
  const unrelated = {
    ...CANDIDATE,
    head: {...CANDIDATE.head, ref: "contributor/change"},
    user: {login: "contributor"},
  };
  const generated = {
    ...CANDIDATE,
    head: {
      ...CANDIDATE.head,
      ref: "automation/openrewrite/renovate-42",
      sha: unrelated.head.sha,
    },
    number: 43,
    user: {login: "openrewrite-automation[bot]"},
  };

  const result = await runFreshnessScript(
    "Verify current Renovate source",
    unrelated,
    CANDIDATE,
    [],
    CANDIDATE.head.sha,
    [],
    [unrelated, generated],
  );

  assert.deepEqual(result.failures, []);
  assert.deepEqual(result.statuses, []);
});

test("a fork branch cannot impersonate a generated pull request", async () => {
  const fork = {
    ...CANDIDATE,
    head: {
      ...CANDIDATE.head,
      ref: "automation/openrewrite/renovate-42",
      repo: {full_name: "fork/repo"},
    },
    user: {login: "contributor"},
  };

  const result = await runFreshnessScript(
    "Verify current Renovate source",
    fork,
    CANDIDATE,
    [],
    CANDIDATE.head.sha,
  );

  assert.deepEqual(result.failures, []);
  assert.equal(result.statuses.length, 3);
  assert.ok(result.statuses.every(({state}) => state === "success"));
});

const SOURCE_SCRIPT = loadWorkflowScript(OPENREWRITE_WORKFLOW_FILE, "Validate source pull request metadata");
const WORKFLOW_SHA = "2222222222222222222222222222222222222222";

/** Exercise the real source validator without fetching or executing pull request files. */
async function validateSource(
  eventName: string,
  overrides: Partial<PullRequest> & {readonly base?: PullRequest["base"] & {readonly sha?: string}} = {},
) {
  const candidate = {...CANDIDATE, base: {...CANDIDATE.base, sha: WORKFLOW_SHA}, ...overrides};
  const failures: string[] = [];
  const outputs = new Map<string, string>();
  const fetched: string[] = [];
  const listFiles = Symbol("files");
  const listCommits = Symbol("commits");
  await withEnvironment({SOURCE_PULL_REQUEST: "42"}, () => SOURCE_SCRIPT({
    context: {repo: {owner: "owner", repo: "repo"}, sha: WORKFLOW_SHA, eventName},
    core: {
      setFailed: (message: string) => failures.push(message),
      setOutput: (name: string, value: string) => outputs.set(name, value),
    },
    github: {
      rest: {pulls: {get: async () => ({data: candidate}), listFiles, listCommits}},
      paginate: async (method: symbol) => {
        fetched.push(method === listFiles ? "files" : "commits");
        return method === listFiles ? [{filename: "pom.xml"}] : [{
          author: {login: "renovate[bot]"}, sha: candidate.head.sha,
          parents: [{sha: candidate.base.sha}],
        }];
      },
    },
  }));
  return {failures, outputs, fetched};
}

for (const eventName of ["pull_request_target", "schedule", "workflow_dispatch"]) {
  test(`${eventName} accepts a source based on the workflow commit`, async () => {
    const result = await validateSource(eventName);
    assert.deepEqual(result.failures, []);
    assert.equal(result.outputs.get("state"), "open");
    assert.deepEqual(result.fetched.sort(), ["commits", "files"]);
  });

  test(`${eventName} rejects a stale base before publishing executable source state`, async () => {
    const result = await validateSource(eventName, {
      base: {...CANDIDATE.base, sha: "3333333333333333333333333333333333333333"},
    });
    assert.equal(result.failures.length, 1);
    assert.match(result.failures[0] ?? "", /rebase.*rerun/i);
    assert.equal(result.outputs.get("state"), undefined);
    assert.deepEqual(result.fetched, []);
  });
}

test("source validation rejects forks and skips retargeted pull requests", async () => {
  const fork = await validateSource("schedule", {
    head: {...CANDIDATE.head, repo: {full_name: "outsider/repo"}},
  });
  assert.equal(fork.failures.length, 1);
  assert.equal(fork.outputs.get("state"), undefined);
  assert.deepEqual(fork.fetched, []);
  const retargeted = await validateSource("workflow_dispatch", {
    base: {...CANDIDATE.base, ref: "other", sha: WORKFLOW_SHA},
  });
  assert.deepEqual(retargeted.failures, []);
  assert.equal(retargeted.outputs.get("state"), "ineligible");
  assert.deepEqual(retargeted.fetched, []);
});

test("both execution checkouts use the immutable workflow commit", () => {
  const document = parse(WORKFLOW) as WorkflowDocument;
  const checkouts = document.jobs?.["generate"]?.steps?.filter(
    (step) => step.with?.["path"] === "trusted" || step.with?.["path"] === "source",
  );
  assert.equal(checkouts?.length, 2);
  assert.deepEqual(checkouts?.map((step) => step.with?.["ref"]), ["${{ github.sha }}", "${{ github.sha }}"]);
});

test("write credentials are isolated from recipe execution", () => {
  const invalidationStart = WORKFLOW.indexOf("\n  invalidate-derived-source:");
  const verificationStart = WORKFLOW.indexOf("\n  verify-derived-source:");
  const generateStart = WORKFLOW.indexOf("\n  generate:");
  const reportStart = WORKFLOW.indexOf("\n  report-source-validation:");
  const publishStart = WORKFLOW.indexOf("\n  publish:");
  assert.ok(
    invalidationStart > 0
      && verificationStart > invalidationStart
      && generateStart > verificationStart
      && reportStart > generateStart
      && publishStart > reportStart,
  );
  const invalidationJob = `${WORKFLOW.slice(invalidationStart, verificationStart)}\n${
    workflowScriptSource("Invalidate stale generated source")}`;
  const generateJob = [
    WORKFLOW.slice(generateStart, reportStart),
    workflowScriptSource("Validate source pull request metadata"),
    workflowScriptSource("Materialize the exact Renovate POM"),
    OPENREWRITE_GENERATION,
  ].join("\n");
  const reportJob = `${WORKFLOW.slice(reportStart, publishStart)}\n${workflowScriptSource("Report source validation")}`;
  const publishJob = `${WORKFLOW.slice(publishStart)}\n${OPENREWRITE_PUBLICATION}`;

  assert.match(invalidationJob, /contents: read/);
  assert.match(invalidationJob, /pull-requests: read/);
  assert.match(invalidationJob, /statuses: write/);
  assert.match(
    WORKFLOW,
    /invalidate-reconciled-source:\n    needs: \[resolve, attest-source, invalidate-derived-source\]/,
  );
  assert.doesNotMatch(generateJob, /OPENREWRITE_AUTOMATION_(?:APP_ID|PRIVATE_KEY)/);
  assert.match(generateJob, /persist-credentials: false/g);
  assert.match(generateJob, /contents: read/);
  assert.doesNotMatch(generateJob, /statuses: write/);
  assert.doesNotMatch(generateJob, /context: "OpenRewrite update validation"/);
  assert.doesNotMatch(generateJob, /ref: \$\{\{ steps\.source\.outputs\.source_sha \}\}/);
  assert.match(generateJob, /name: Materialize the exact Renovate POM/);
  assert.match(generateJob, /commits\[0\]\?\.parents\[0\]\?\.sha !== pullRequest\.base\.sha/);
  assert.match(
    generateJob,
    /commit --no-gpg-sign -m "chore\(deps\): establish validated OpenRewrite source"/,
  );
  assert.match(
    generateJob,
    /docker\.io\/library\/maven:3\.9\.11-eclipse-temurin-25@sha256:407c4423cec0cf2981055bc2c6c0dc211d9605b6669279b95997f2d1c7e91e2c/,
  );
  assert.match(generateJob, /--user "\$\(id -u\):\$\(id -g\)"/);
  assert.match(generateJob, /--cap-drop ALL/);
  assert.match(generateJob, /--security-opt no-new-privileges/);
  assert.match(generateJob, /--env GIT_OPTIONAL_LOCKS=0/);
  assert.match(generateJob, /--env MAVEN_CONFIG=\/cache\/home\/\.m2/);
  assert.match(
    generateJob,
    /--env "MAVEN_OPTS=-Duser\.home=\/cache\/home -Dmaven\.repo\.local=\/cache\/m2"/,
  );
  assert.match(generateJob, /--env RUNNER_TEMP=\/output/);
  assert.match(generateJob, /--volume "\$PWD:\/workspace"/);
  assert.match(generateJob, /--volume "\$PWD\/\.git:\/workspace\/\.git:ro"/);
  assert.match(generateJob, /--volume "\$container_cache:\/cache"/);
  assert.match(generateJob, /--volume "\$container_output:\/output"/);
  assert.doesNotMatch(generateJob, /--volume "\$RUNNER_TEMP:/);
  assert.match(generateJob, /--entrypoint bash/);
  assert.doesNotMatch(generateJob, /--privileged/);
  assert.doesNotMatch(generateJob, /\/var\/run\/docker\.sock/);
  assert.doesNotMatch(generateJob, /github\.token|GITHUB_TOKEN/);
  assert.match(generateJob, /find "\$container_output" -mindepth 1 -maxdepth 1 -printf '%f\\0'/);
  assert.match(generateJob, /\[\[ -L "\$container_output\/generated-files\.txt" \]\]/);
  assert.match(generateJob, /\[\[ -L "\$container_output\/openrewrite\.patch" \]\]/);
  assert.match(
    generateJob,
    /group: openrewrite-renovate-generate-\$\{\{ matrix\.pull_request_number \}\}/,
  );
  assert.equal(generateJob.match(/check_untracked_output/g)?.length, 4);
  assert.equal(
    generateJob.match(/git diff --name-only HEAD > ?"\$RUNNER_TEMP\/generated-files\.txt"/g)
      ?.length,
    2,
  );
  assert.match(generateJob, /The full Maven gate changed the verified fixed-point result/);
  assert.match(reportJob, /statuses: write/);
  assert.match(reportJob, /context: "OpenRewrite update validation"/);
  assert.doesNotMatch(reportJob, /(?:rewrite:run|spotless:apply|OPENREWRITE_AUTOMATION_)/);
  assert.match(
    publishJob,
    /^ {8}uses: actions\/create-github-app-token@[0-9a-f]{40} # v[0-9]+(?:\.[0-9]+){0,2}$/m,
  );
  assert.match(publishJob, /if: \$\{\{ steps\.publication\.outputs\.required == 'true' \}\}/g);
  assert.match(publishJob, /permission-contents: write/);
  assert.match(publishJob, /permission-pull-requests: write/);
  assert.match(publishJob, /contents: read/);
  assert.match(publishJob, /statuses: write/);
  assert.doesNotMatch(publishJob, /\n      contents: write/);
  assert.doesNotMatch(publishJob, /needs\.generate\.result == 'success'/);
  assert.match(
    publishJob,
    /matching-refs\/heads\/\$branch" \|[\s\S]*--arg ref "refs\/heads\/\$branch"[\s\S]*select\(\.ref == \$ref\)/,
  );
  assert.match(publishJob, /closed \| ineligible\) ;;/);
  assert.match(
    publishJob,
    /Source state is unknown; preserving any previous derived pull request/,
  );
  assert.match(
    publishJob,
    /group: openrewrite-renovate-publish-\$\{\{ matrix\.pull_request_number \}\}/,
  );
  assert.doesNotMatch(publishJob, /gh pr list/);
  assert.equal(
    publishJob.match(/-f head="\$GITHUB_REPOSITORY_OWNER:\$branch"/g)?.length,
    1,
  );
  assert.equal(
    publishJob.match(/\.head\.repo\.full_name == \$repository/g)?.length,
    2,
  );
  assert.match(
    publishJob,
    /pom\.xml \| src\/main\/java\/\*\.java \| src\/test\/java\/\*\.java/,
  );
  assert.match(publishJob, /git ls-files --stage/);
  const metadataValidation = publishJob.indexOf("validate-metadata");
  const sourceFetch = publishJob.indexOf('git fetch origin "$source_sha"');
  assert.ok(
    metadataValidation > 0 && metadataValidation < sourceFetch,
    "artifact metadata must be validated before its source SHA reaches Git",
  );
  const idempotenceCheck = publishJob.indexOf('generated_tree="$(git write-tree)"');
  const firstEligibilityCheck = publishJob.indexOf("if ! source_is_current; then");
  const finalEligibilityCheck = publishJob.indexOf(
    "if ! source_is_current; then",
    firstEligibilityCheck + 1,
  );
  const generatedCommit = publishJob.indexOf(
    'git commit -m "refactor(build): apply OpenRewrite toolchain update"',
  );
  const publicationPush = publishJob.indexOf('git push origin "HEAD:refs/heads/$branch"');
  assert.ok(
    firstEligibilityCheck > 0
      && firstEligibilityCheck < idempotenceCheck
      && idempotenceCheck < generatedCommit
      && generatedCommit < finalEligibilityCheck
      && finalEligibilityCheck < publicationPush,
    "source eligibility must be revalidated before idempotence and immediately before publication",
  );
  assert.match(
    publishJob.slice(idempotenceCheck, generatedCommit),
    /remote_parent[\s\S]*remote_tree[\s\S]*-n "\$existing_pr"[\s\S]*"\$remote_parent" == "\$source_sha"[\s\S]*"\$remote_tree" == "\$generated_tree"[\s\S]*exit 0/,
  );
  assert.match(
    publishJob.slice(finalEligibilityCheck, publicationPush),
    /fail_stale_generated[\s\S]*Renovate source became ineligible/,
  );
  assert.match(publishJob, /GH_TOKEN="\$STATUS_TOKEN" gh api[\s\S]*OpenRewrite source freshness/);
  assert.match(publishJob, /--force-with-lease=refs\/heads\/\$branch:\$remote_sha/);
  assert.match(publishJob, /--reviewer "martinfrancois"/);
  assert.match(publishJob, /--add-reviewer "martinfrancois"/);
});

test("the generated branch prefix has one workflow source of truth", () => {
  const workflowScripts = readdirSync(SCRIPTS)
    .filter((name) => name.startsWith("openrewrite-renovate-") && name.endsWith(".cjs"))
    .map((name) => readFileSync(new URL(name, SCRIPTS), "utf8"))
    .join("\n");
  assert.equal(
    `${WORKFLOW}\n${workflowScripts}`.match(/automation\/openrewrite\/renovate-/g)?.length,
    1,
  );
  assert.match(
    WORKFLOW,
    /GENERATED_BRANCH_PREFIX: automation\/openrewrite\/renovate-/,
  );
  assert.match(
    workflowScripts,
    /const branch = `\$\{process\.env\.GENERATED_BRANCH_PREFIX\}\$\{source\.number\}`/,
  );
  assert.match(
    OPENREWRITE_PUBLICATION,
    /branch="\$\{GENERATED_BRANCH_PREFIX\}\$\{SOURCE_PULL_REQUEST\}"/,
  );
});

test("updated OpenRewrite artifacts remain isolated in pull request CI", () => {
  assert.match(
    CI_WORKFLOW,
    /github\.head_ref == 'renovate\/openrewrite-toolchain'/g,
  );
  assert.match(
    CI_WORKFLOW,
    /startsWith\(github\.head_ref, 'automation\/openrewrite\/renovate-'\)/g,
  );
  assert.match(CI_WORKFLOW, /persist-credentials: false/);
  assert.match(CI_WORKFLOW, /name: Test the OpenRewrite update in isolation/);
  assert.match(
    CI_WORKFLOW,
    /docker\.io\/library\/maven:3\.9\.11-eclipse-temurin-25@sha256:407c4423cec0cf2981055bc2c6c0dc211d9605b6669279b95997f2d1c7e91e2c/,
  );
  assert.match(CI_OPENREWRITE, /--cap-drop ALL/);
  assert.match(CI_OPENREWRITE, /--security-opt no-new-privileges/);
  assert.match(CI_OPENREWRITE, /--env GIT_OPTIONAL_LOCKS=0/);
  assert.match(CI_OPENREWRITE, /--volume "\$PWD\/\.git:\/workspace\/\.git:ro"/);
  assert.doesNotMatch(CI_OPENREWRITE, /--volume "\$RUNNER_TEMP:/);
  assert.doesNotMatch(CI_OPENREWRITE, /\/var\/run\/docker\.sock/);
});

test("Blacksmith runners are reserved for the critical-path test jobs", () => {
  const blacksmithJobs: string[] = [];
  const hostedUbuntuVersions = new Set<string>();

  for (const {fileName, text} of readWorkflows()) {
    const workflow = parse(text) as WorkflowDocument;
    for (const [jobName, job] of Object.entries(workflow.jobs ?? {})) {
      if (typeof job["runs-on"] !== "string") {
        continue;
      }
      if (job["runs-on"].startsWith("blacksmith-")) {
        blacksmithJobs.push(`${fileName}:${jobName}:${job["runs-on"]}`);
      }
      const hostedUbuntu = /^ubuntu-(\d+)\.(\d+)$/u.exec(job["runs-on"]);
      if (hostedUbuntu) {
        hostedUbuntuVersions.add(`${hostedUbuntu[1]}${hostedUbuntu[2]}`);
      }
    }
  }

  // Renovate moves the pinned GitHub-hosted Ubuntu labels but not the Blacksmith one, and the
  // supporting jobs must run the same Ubuntu as the test job (ADR 0048).
  const [ubuntuVersion, ...otherUbuntuVersions] = hostedUbuntuVersions;
  assert.ok(ubuntuVersion, "the supporting jobs pin a GitHub-hosted Ubuntu version");
  assert.deepEqual(otherUbuntuVersions, [], "the supporting jobs pin one Ubuntu version");
  assert.deepEqual(blacksmithJobs.sort(), [
    `ci.yml:test:blacksmith-2vcpu-ubuntu-${ubuntuVersion}`,
    "ci.yml:windows-powershell:blacksmith-2vcpu-windows-2025",
  ]);
});

test("the OpenRewrite rule selects exact toolchain packages across Maven dependency types", () => {
  const rule = RENOVATE_CONFIG.packageRules.find(
    ({groupName}) => groupName === "OpenRewrite toolchain",
  );

  assert.equal(rule?.matchDepTypes, undefined);
  for (const packageName of [
    "com.google.errorprone:error_prone_core",
    "com.google.errorprone:error_prone_annotations",
    "tech.picnic.error-prone-support:error-prone-contrib",
    "tech.picnic.error-prone-support:refaster-runner",
  ]) {
    assert.ok(rule?.matchPackageNames?.includes(packageName), `${packageName} must remain grouped`);
  }
  assert.equal(rule?.branchTopic, "openrewrite-toolchain");
  assert.equal(rule?.platformAutomerge, false);
});

test("major update pull requests require manual merge", () => {
  const openRewriteRule = RENOVATE_CONFIG.packageRules.findIndex(
    ({groupName}) => groupName === "OpenRewrite toolchain",
  );
  const majorRule = RENOVATE_CONFIG.packageRules.findIndex(
    ({matchUpdateTypes}) => matchUpdateTypes?.includes("major"),
  );
  const majorUpdateRule = RENOVATE_CONFIG.packageRules.at(majorRule);

  assert.ok(openRewriteRule >= 0);
  assert.ok(majorRule > openRewriteRule);
  assert.equal(majorUpdateRule?.automerge, false);
});

test("update-type predicates follow Renovate's match-everything default", () => {
  assert.equal(matchesMajor({}), true);
  assert.equal(matchesNonMajor({}), true);
  assert.equal(matchesMajor({matchUpdateTypes: ["major"]}), true);
  assert.equal(matchesNonMajor({matchUpdateTypes: ["major"]}), false);
  assert.equal(matchesMajor({matchUpdateTypes: ["minor", "patch"]}), false);
  assert.equal(matchesNonMajor({matchUpdateTypes: ["minor", "patch"]}), true);
  assert.equal(matchesMajor({matchUpdateTypes: ["major", "minor"]}), true);
  assert.equal(matchesNonMajor({matchUpdateTypes: ["major", "minor"]}), true);
});

test("public updates separate unrelated dependencies and keep majors reviewed", () => {
  // group:all sets separateMajorMinor to false, which forces majors into the same
  // branch as every other update. A single pending major would then hold back the
  // whole automergeable bundle, so the preset must stay out of extends.
  assert.ok(!RENOVATE_CONFIG.extends?.includes("group:all"));
  assert.equal(RENOVATE_CONFIG.separateMajorMinor, true);
  assert.equal(RENOVATE_CONFIG.separateMultipleMajor, true);

  const automaticUpdates = RENOVATE_CONFIG.packageRules.find(
    (rule) => rule.automerge === true && !matchesMajor(rule),
  );

  assert.ok(automaticUpdates, "eligible non-major updates must retain automerge");
  assert.equal(automaticUpdates.groupName, undefined);
  assert.equal(automaticUpdates.groupSlug, undefined);
  assert.ok(
    RENOVATE_CONFIG.packageRules.every(
      ({groupName}) => groupName !== "all non-major dependencies",
    ),
    "unrelated public updates must not share a broad bundle",
  );

  // Renovate applies package rules in order and the last match wins, so the
  // invariant is not "no automergeable rule matches a major" but "the last rule
  // that decides automerge for a major decides false". The OpenRewrite rule sets
  // automerge: true with no matchUpdateTypes, which matches majors too; it is the
  // trailing major rule that makes the effective answer false.
  const majorAutomergeDecisions = RENOVATE_CONFIG.packageRules.filter(
    (rule) => matchesMajor(rule) && rule.automerge !== undefined,
  );

  assert.ok(majorAutomergeDecisions.length > 0);
  assert.equal(
    majorAutomergeDecisions.at(-1)?.automerge,
    false,
    "the last rule deciding automerge for a major update must decide false",
  );
});

test("manual-merge exceptions remain independent of compatibility groups", () => {
  // Quarkus and vendored guidance need their own migration work. Keep their
  // review-required updates independent of automatic compatibility groups.
  for (const rule of RENOVATE_CONFIG.packageRules) {
    if (rule.automerge !== false || !matchesNonMajor(rule)) {
      continue;
    }
    assert.equal(
      rule.groupName,
      null,
      "manual-merge exceptions must clear inherited compatibility groups",
    );
  }
});

test("Renovate never requires dependency dashboard approval", () => {
  assert.equal(RENOVATE_CONFIG.dependencyDashboardApproval, false);
  for (const rule of RENOVATE_CONFIG.packageRules) {
    assert.equal(rule.dependencyDashboardApproval, undefined);
  }
});

test("Renovate enforces the repository-wide seven-day dependency cooldown", () => {
  assert.equal(RENOVATE_CONFIG.minimumReleaseAge, "7 days");
  assert.equal(RENOVATE_CONFIG.minimumReleaseAgeBehaviour, "timestamp-required");
  assert.equal(RENOVATE_CONFIG.internalChecksFilter, "strict");
  assert.equal(RENOVATE_CONFIG.statusCheckWhen?.minimumReleaseAge, "never");
  assert.equal(RENOVATE_CONFIG.pinDigests, true);
  for (const rule of RENOVATE_CONFIG.packageRules) {
    if (!isApacheReleaseAgeRule(rule)) {
      assert.equal(rule.minimumReleaseAge, undefined);
    }
    assert.equal(rule.minimumReleaseAgeBehaviour, undefined);
    assert.equal(rule.internalChecksFilter, undefined);
  }

  for (const immutableUpdateType of ["digest", "pin", "pinDigest"]) {
    assert.ok(
      RENOVATE_CONFIG.packageRules.every(
        ({enabled, matchUpdateTypes}) =>
          enabled !== false || !matchUpdateTypes?.includes(immutableUpdateType),
      ),
      `${immutableUpdateType} updates must remain enabled`,
    );
  }
});

test("Apache artifacts wait longer than the global cooldown, because Renovate dates them before the release vote", () => {
  // given
  const days = (value: string | undefined) => Number(/^(\d+) days$/u.exec(value ?? "")?.[1]);

  // when
  const apacheRules = RENOVATE_CONFIG.packageRules.filter(isApacheReleaseAgeRule);

  // then
  assert.equal(apacheRules.length, 1, "renovate.json needs exactly one Apache release-age rule");
  assert.ok(apacheRules[0]?.description, "the Apache release-age rule must say why it exists");
  assert.ok(
    days(APACHE_RELEASE_AGE_RULE.minimumReleaseAge) > days(RENOVATE_CONFIG.minimumReleaseAge),
    "the Apache rule may only lengthen the cooldown",
  );

  // Renovate copies vulnerabilityAlerts into the force block of every alert rule, and force beats
  // package rules, so a security fix skips the Apache wait as well as the global one.
  assert.equal(RENOVATE_CONFIG.vulnerabilityAlerts?.minimumReleaseAge, null);
});

test("Renovate owns immutable tool-image declarations", () => {
  const managedImagePatterns = RENOVATE_CONFIG.customManagers.flatMap(
    ({matchStrings}) => matchStrings ?? [],
  );

  for (const script of [
    "betterleaks-docker.sh",
    "pwsh-docker.sh",
    "semgrep-docker.sh",
    "snapshot-tests-docker.sh",
  ]) {
    const source = readFileSync(new URL(script, SCRIPTS), "utf8");
    assert.match(source, /:[^\s"'}]+@sha256:[a-f0-9]{64}/u);
    assert.ok(
      managedImagePatterns.some((pattern) => new RegExp(pattern, "u").test(source)),
      `${script} must contain a digest-pinned image owned by Renovate`,
    );
  }
});

test("Renovate looks up GHCR images through a feed with release timestamps", () => {
  // Renovate's docker datasource reads release timestamps only from Docker Hub. Under
  // timestamp-required, a GHCR image looked up through it stays pending forever.
  const ghcrManagers = RENOVATE_CONFIG.customManagers.filter(({matchStrings}) =>
    matchStrings?.some((pattern) => pattern.includes("ghcr\\.io/")),
  );

  assert.ok(ghcrManagers.length > 0);
  for (const {datasourceTemplate} of ghcrManagers) {
    assert.match(datasourceTemplate ?? "", /^custom\./u, "a GHCR image needs a custom datasource");
    const datasourceName = datasourceTemplate?.slice("custom.".length) ?? "";
    const datasource = RENOVATE_CONFIG.customDatasources?.[datasourceName];
    assert.match(
      datasource?.defaultRegistryUrlTemplate ?? "",
      /^https:\/\/api\.github\.com\/users\/[^/]+\/packages\/container\/[^/]+\/versions\?per_page=100$/u,
    );
  }
});

test("Renovate looks up MCR images through the catalog's push times", () => {
  // Renovate's docker datasource reads release timestamps only from Docker Hub. Under
  // timestamp-required, an MCR image looked up through it stays pending forever.
  const mcrManagers = RENOVATE_CONFIG.customManagers.filter(({matchStrings}) =>
    matchStrings?.some((pattern) => pattern.includes("mcr\\.microsoft\\.com/")),
  );

  assert.ok(mcrManagers.length > 0);
  for (const {datasourceTemplate} of mcrManagers) {
    assert.match(datasourceTemplate ?? "", /^custom\./u, "an MCR image needs a custom datasource");
    const datasourceName = datasourceTemplate?.slice("custom.".length) ?? "";
    const datasource = RENOVATE_CONFIG.customDatasources?.[datasourceName];
    assert.match(
      datasource?.defaultRegistryUrlTemplate ?? "",
      /^https:\/\/mcr\.microsoft\.com\/api\/v1\/catalog\/[^?]+\/tags\?reg=mar$/u,
    );
    const transform = datasource?.transformTemplates?.join("\n") ?? "";
    // lastModifiedDate is the registry's time of the push that set the tag's current digest.
    assert.match(transform, /"releaseTimestamp": \$tag\.lastModifiedDate/u);
    // MCR points the major.minor tag of an unreleased major at its previews, so a release whose
    // digest is also a preview or rc version must not count as stable (ADR 0125).
    assert.match(transform, /"isStable": \$not\(\$tag\.digest in \$prereleaseDigests\)/u);
  }
});

test("Renovate offers each OSS-Fuzz base image's newest v1 build past the cooldown", () => {
  // OSS-Fuzz rebuilds these images daily, so the digest a tag points to is never seven days
  // old. Each pushed build keeps its digest and push time, and the feed offers the newest one
  // that has served the cooldown. Renovate's docker datasource has no push times for gcr.io.
  const cooldown = /^(\d+) days$/u.exec(RENOVATE_CONFIG.minimumReleaseAge ?? "")?.[1];
  assert.ok(cooldown, "renovate.json must state the cooldown as a whole number of days");
  const ossFuzzPins = [".clusterfuzzlite/", "oss-fuzz/", "scripts/fuzz-findings/"].flatMap((directory) =>
    readdirSync(new URL(`../${directory}`, import.meta.url)).flatMap((name) => {
      const path = `${directory}${name}`;
      if (!name.endsWith("Dockerfile") && name !== "run-clusterfuzzlite") {
        return [];
      }
      const source = readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
      return (source.match(/^(?:FROM |image=)gcr\.io\/oss-fuzz-base\/\S+$/gmu) ?? []).map((line) => ({
        line,
        path,
      }));
    }),
  );

  assert.equal(ossFuzzPins.length, 4);
  const ossFuzzDatasources = new Set<string>();
  for (const {line, path} of ossFuzzPins) {
    const owners = RENOVATE_CONFIG.customManagers.flatMap((manager) =>
      (manager.managerFilePatterns ?? []).some((pattern) =>
        new RegExp(pattern.slice(1, -1), "u").test(path),
      )
        ? (manager.matchStrings ?? []).flatMap((pattern) => {
            const groups = new RegExp(pattern, "u").exec(line)?.groups;
            return groups ? [{groups, manager}] : [];
          })
        : [],
    );
    const [owner, ...otherOwners] = owners;
    assert.ok(owner, `${path}: ${line} needs a custom manager`);
    assert.equal(otherOwners.length, 0, `${path}: ${line} needs exactly one custom manager`);
    const {groups, manager} = owner;
    assert.match(groups.currentDigest ?? "", /^sha256:[a-f0-9]{64}$/u);

    const datasourceName = /^custom\.(.+)$/u.exec(manager.datasourceTemplate ?? "")?.[1] ?? "";
    ossFuzzDatasources.add(`custom.${datasourceName}`);
    const datasource = RENOVATE_CONFIG.customDatasources?.[datasourceName];
    assert.equal(
      datasource?.defaultRegistryUrlTemplate,
      "https://artifactregistry.googleapis.com/v1/projects/oss-fuzz-base/locations/us/repositories/gcr.io/" +
        `packages/${groups.depName?.split("/").at(-1)}/versions?view=FULL&orderBy=create_time+desc&pageSize=1000`,
    );
    const transform = datasource?.transformTemplates?.join("\n") ?? "";
    // The feed decides which build is old enough, so its cutoff must be the configured cooldown.
    assert.ok(
      transform.includes(`$minimumAgeMs := ${cooldown} * 24 * 60 * 60 * 1000;`),
      `${datasourceName} must count ${cooldown} days`,
    );
    assert.ok(transform.includes("$toMillis(createTime) <= $millis() - $minimumAgeMs"));
    // createTime is Artifact Registry's record of the push.
    assert.ok(transform.includes('"releaseTimestamp": $release.createTime'));
    // The pin follows one tag, and the release must carry that tag's name, or Renovate would
    // try to write a version into a FROM line that has none.
    const followedTag = manager.currentValueTemplate ?? groups.currentValue;
    assert.equal(followedTag, "v1");
    assert.ok(transform.includes(`"version": "${followedTag}"`));

    assert.ok(
      RENOVATE_CONFIG.packageRules.some(
        ({enabled, matchManagers, matchPackageNames}) =>
          enabled === false &&
          matchManagers?.length === 1 &&
          matchManagers[0] === "dockerfile" &&
          matchPackageNames?.includes(groups.depName ?? ""),
      ),
      `the dockerfile manager must leave ${groups.depName} to the custom manager`,
    );
  }

  // A new v1 build passes the cooldown every day, so without a window each image would get an
  // automerged pull request every day. Apart from the lockfile refresh, these two feeds are the
  // only updates with a window, and they share the refresh's window.
  assert.equal(RENOVATE_CONFIG.schedule, undefined, "ordinary updates have no schedule");
  const scheduledRules = RENOVATE_CONFIG.packageRules.filter(({schedule}) => schedule);
  assert.equal(
    scheduledRules.length,
    1,
    "exactly one package rule, the OSS-Fuzz one, sets a schedule",
  );
  const [ossFuzzSchedule] = scheduledRules;
  assert.deepEqual(
    [...(ossFuzzSchedule?.matchDatasources ?? [])].sort(),
    [...ossFuzzDatasources].sort(),
  );
  assert.equal(ossFuzzSchedule?.groupName, "OSS-Fuzz images");
  assert.deepEqual(ossFuzzSchedule?.schedule, RENOVATE_CONFIG.lockFileMaintenance?.schedule);
  assert.equal(ossFuzzSchedule?.automerge, undefined, "the digest updates keep automerge");
});

test("BetterLeaks image updates automerge only after a scan with the image they pin", () => {
  // The private-context job scans with the base branch's image. Without this job a new
  // BetterLeaks rule would first run on main, after the update had already automerged.
  const workflow = parse(PRIVATE_CONTEXT_WORKFLOW) as {
    readonly on?: Readonly<Record<string, unknown>>;
    readonly jobs?: Readonly<
      Record<
        string,
        {
          readonly if?: string;
          readonly permissions?: unknown;
          readonly steps?: readonly {
            readonly env?: Readonly<Record<string, string>>;
            readonly name?: string;
            readonly run?: string;
            readonly uses?: string;
            readonly with?: Readonly<Record<string, unknown>>;
          }[];
        }
      >
    >;
  };
  const job = workflow.jobs?.["pinned-betterleaks-image"];
  const steps = job?.steps ?? [];
  const scan = steps.find(({name}) => name === "Scan pull request worktree with its pinned image");
  const trustedScanner = steps.find(({name}) => name === "Check out trusted scanner");
  const compare = steps.find(({name}) => name === "Compare pinned BetterLeaks images");

  // The image comes from the pull request, so the job must never see a secret or a write token.
  assert.deepEqual(Object.keys(workflow.on ?? {}).sort(), ["pull_request", "push"]);
  assert.doesNotMatch(PRIVATE_CONTEXT_WORKFLOW, /secrets\./u);
  assert.match(job?.if ?? "", /github\.event_name == 'pull_request'/u);
  assert.deepEqual(job?.permissions, {contents: "read"});
  for (const step of steps.filter(({uses}) => uses?.startsWith("actions/checkout@"))) {
    assert.equal(step.with?.["persist-credentials"], false);
  }
  assert.equal(trustedScanner?.with?.ref, "${{ github.event.pull_request.base.sha }}");
  // The comparison script comes from the merge commit, the commit the workflow file is read from.
  const comparisonCheckout = steps.find(({name}) => name === "Check out the comparison script from the merge commit");
  assert.equal(comparisonCheckout?.with?.["ref"], undefined);
  assert.equal(comparisonCheckout?.with?.["sparse-checkout"], "scripts/compare-betterleaks-images");
  assert.equal(
    compare?.run,
    "merge/scripts/compare-betterleaks-images scanner/scripts/betterleaks-docker.sh source/scripts/betterleaks-docker.sh",
  );
  const comparison = readFileSync(new URL("compare-betterleaks-images", SCRIPTS), "utf8");
  assert.ok(
    comparison.includes(
      String.raw`'ghcr\.io/betterleaks/betterleaks:v[0-9]+\.[0-9]+\.[0-9]+@sha256:[0-9a-f]{64}'`,
    ),
    "only digest-pinned images from the BetterLeaks repository may be scanned",
  );
  assert.equal(scan?.run, "../scanner/scripts/check-private-context --worktree");
  assert.equal(
    scan?.env?.BETTERLEAKS_COMMAND,
    "${{ github.workspace }}/scanner/scripts/betterleaks-docker.sh",
  );
  assert.equal(
    scan?.env?.SYMPHONY_TRELLO_BETTERLEAKS_IMAGE,
    "${{ steps.images.outputs.head_image }}",
  );
  // The job reads the image the wrapper runs, so the wrapper must keep the form the job parses.
  const wrapper = readFileSync(new URL("betterleaks-docker.sh", SCRIPTS), "utf8");
  const execLine = 'exec "$container_runtime" "${docker_args[@]}" "$image" "$@"';
  assert.match(
    wrapper,
    /^image="\$\{SYMPHONY_TRELLO_BETTERLEAKS_IMAGE:-ghcr\.io\/betterleaks\/betterleaks:v[0-9.]+@sha256:[a-f0-9]{64}\}"$/mu,
  );
  assert.equal(wrapper.match(/(?:^|[^\w])image\+?=/gmu)?.length, 1);
  assert.ok(wrapper.split("\n").includes(execLine));
  assert.ok(comparison.includes(`grep -qxF '${execLine}'`));

  // With the scan in place, a BetterLeaks update follows the ordinary non-major automerge.
  assert.ok(
    RENOVATE_CONFIG.packageRules.every(
      ({automerge, matchPackageNames}) =>
        automerge !== false || !matchPackageNames?.includes("ghcr.io/betterleaks/betterleaks"),
    ),
  );
});

test(".NET SDK image updates automerge only after PowerShell tests through the image they pin", () => {
  // The test job skips the PowerShell tests and windows-powershell runs the runner's own pwsh.
  // Without this job nothing would start the image a .NET SDK update pins before it merges.
  const workflow = parse(CI_WORKFLOW) as {
    readonly jobs?: Readonly<
      Record<
        string,
        {
          readonly if?: string;
          readonly permissions?: unknown;
          readonly "runs-on"?: unknown;
          readonly steps?: readonly {
            readonly env?: Readonly<Record<string, string>>;
            readonly id?: string;
            readonly if?: string;
            readonly name?: string;
            readonly run?: string;
            readonly uses?: string;
            readonly with?: Readonly<Record<string, unknown>>;
          }[];
        }
      >
    >;
  };
  const wrapperPath = "scripts/pwsh-docker.sh";
  const job = workflow.jobs?.["pinned-powershell-image"];
  const steps = job?.steps ?? [];
  const checkout = steps.find(({uses}) => uses?.startsWith("actions/checkout@"));
  const detect = steps.find(({name}) => name === "Detect PowerShell image-check input changes");
  const check = steps.find(({name}) => name === "PowerShell installer checks through the pinned image");

  // The job runs pull request code like the test job does, so it gets no secret and no write token.
  assert.match(job?.if ?? "", /github\.event_name == 'pull_request'/u);
  // A GitHub-hosted Ubuntu runner, where docker is Docker (ADR 0127).
  assert.match(String(job?.["runs-on"]), /^ubuntu-\d+\.\d+$/u);
  assert.deepEqual(job?.permissions, {contents: "read"});
  assert.equal(checkout?.with?.["persist-credentials"], false);
  // HEAD is the merge commit GitHub builds for the pull request; HEAD^1 is the base it merges into.
  assert.equal(checkout?.with?.["fetch-depth"], 2);
  assert.equal(detect?.id, "wrapper");
  assert.equal(
    detect?.run,
    `git diff --quiet HEAD^1 HEAD -- ${POWERSHELL_IMAGE_CHECK_INPUTS.join(" ")} || echo "changed=true" >> "$GITHUB_OUTPUT"`,
  );
  assert.equal(check?.if, "steps.wrapper.outputs.changed == 'true'");
  assert.equal(check?.run, "scripts/check-pwsh-docker");
  for (const step of steps) {
    assert.equal(step.env?.SYMPHONY_TRELLO_PWSH_DOCKER_IMAGE, undefined, "run the pinned image");
  }

  // The job watches the selector and tests too; the image pin stays solely in the wrapper.
  const dotnetManagers = RENOVATE_CONFIG.customManagers.filter(({matchStrings}) =>
    matchStrings?.some((pattern) => pattern.includes("mcr\\.microsoft\\.com/dotnet/sdk")),
  );
  assert.equal(dotnetManagers.length, 1);
  const filePatterns = dotnetManagers[0]?.managerFilePatterns ?? [];
  assert.equal(filePatterns.length, 1);
  assert.match(wrapperPath, new RegExp(filePatterns[0]?.slice(1, -1) ?? "^$", "u"));

  // A PowerShell test skips itself when the wrapper is unusable, so the script rejects skips.
  const script = readFileSync(new URL("check-pwsh-docker", SCRIPTS), "utf8");
  assert.ok(script.includes('wrapper="$repo_root/scripts/pwsh-docker.sh"'));
  assert.ok(script.includes('SYMPHONY_TRELLO_TEST_PWSH="$wrapper" ./mvnw'));
  assert.ok(script.includes(`grep -qE '<testsuite [^>]*skipped="0"' "$report"`));

  // With the tests in place, a .NET SDK digest update follows the ordinary non-major automerge.
  assert.ok(
    RENOVATE_CONFIG.packageRules.every(
      ({automerge, matchPackageNames}) =>
        automerge !== false || !matchPackageNames?.includes("mcr.microsoft.com/dotnet/sdk"),
    ),
  );
});

for (const changedPath of [...POWERSHELL_IMAGE_CHECK_INPUTS, "unrelated.md"]) {
  test(`PowerShell image detection classifies a change to ${changedPath}`, (context) => {
    // given
    const root = mkdtempSync(join(tmpdir(), "powershell-image-detection-"));
    context.after(() => rmSync(root, {recursive: true, force: true}));
    const git = (...args: readonly string[]) => execFileSync("git", [
      "-c", "user.name=Fixture",
      "-c", "user.email=fixture@example.invalid",
      "-c", "commit.gpgsign=false",
      ...args,
    ], {cwd: root, stdio: "pipe"});
    git("init", "--initial-branch=main");
    for (const path of [...POWERSHELL_IMAGE_CHECK_INPUTS, "unrelated.md"]) {
      const file = join(root, path);
      mkdirSync(dirname(file), {recursive: true});
      writeFileSync(file, "base\n");
    }
    git("add", ".");
    git("commit", "-m", "base fixture");
    writeFileSync(join(root, changedPath), "changed\n");
    git("add", changedPath);
    git("commit", "-m", "changed fixture");
    const workflow = parse(CI_WORKFLOW) as WorkflowDocument;
    const detect = workflow.jobs?.["pinned-powershell-image"]?.steps
      ?.find(({name}) => name === "Detect PowerShell image-check input changes");
    assert.equal(typeof detect?.run, "string");
    const output = join(root, "github-output");
    writeFileSync(output, "");

    // when
    const result = spawnSync("bash", ["-c", String(detect?.run)], {
      cwd: root,
      env: {...process.env, GITHUB_OUTPUT: output},
      encoding: "utf8",
      timeout: 10_000,
    });

    // then
    assert.equal(result.status, 0, result.stderr);
    assert.equal(readFileSync(output, "utf8"),
      changedPath === "unrelated.md" ? "" : "changed=true\n");
  });
}

test("Maven snapshot image updates run snapshots in the image they pin", () => {
  const workflow = parse(CI_WORKFLOW) as {
    readonly jobs?: Readonly<Record<string, {
      readonly if?: string;
      readonly permissions?: unknown;
      readonly steps?: readonly {
        readonly if?: string;
        readonly run?: string;
        readonly uses?: string;
        readonly with?: Readonly<Record<string, unknown>>;
      }[];
    }>>;
  };
  const job = workflow.jobs?.["pinned-maven-snapshot-image"];
  const steps = job?.steps ?? [];
  const checkout = steps.find(({uses}) => uses?.startsWith("actions/checkout@"));
  const snapshotRun = steps.find(({run}) => run === "scripts/snapshot-tests-docker.sh");

  assert.match(job?.if ?? "", /github\.event_name == 'pull_request'/u);
  assert.deepEqual(job?.permissions, {contents: "read"});
  assert.equal(checkout?.with?.["persist-credentials"], false);
  assert.ok(snapshotRun, "the required check must execute the pinned-image wrapper");
  assert.equal(snapshotRun.if, undefined, "Renovate updates must not skip the snapshot run");
  const wrapper = readFileSync(new URL("snapshot-tests-docker.sh", SCRIPTS), "utf8");
  assert.match(wrapper, /-Dtest='\*SnapshotTest'/u);
  assert.doesNotMatch(wrapper, /failIfNoSpecifiedTests=false/u);

  assert.match(wrapper, /exec "\$container_runtime".*"\$image"/u);
});

test("Renovate permits unlimited concurrent branches and pull requests", () => {
  assert.equal(RENOVATE_CONFIG.branchConcurrentLimit, 0);
  assert.equal(RENOVATE_CONFIG.prConcurrentLimit, 0);
});

test("Renovate refreshes lockfiles on a schedule so transitive advisories are fixed", () => {
  // vulnerabilityAlerts only reaches packages a manifest declares. A vulnerable transitive
  // package named by no manifest is never proposed as an update, so its advisory stays open
  // until the lockfile is regenerated. Lock file maintenance is the only rule that regenerates
  // it, and it is disabled by default, so its absence is silent rather than loud.
  assert.equal(RENOVATE_CONFIG.vulnerabilityAlerts?.enabled, true);
  assert.equal(RENOVATE_CONFIG.lockFileMaintenance?.enabled, true);

  // Renovate's own default window for this rule is Monday before 04:00. The repository moves it
  // to all of Friday, which is when scheduled dependency work happens here. A window of a few
  // hours is too short, because the hosted Renovate app often does not run inside it.
  assert.deepEqual(RENOVATE_CONFIG.lockFileMaintenance?.schedule, ["* * * * 5"]);

  // A refresh that no one merges leaves the advisories open, which is the state this rule
  // exists to end. Required status checks still gate the merge, so a refresh that breaks a
  // check stays open for review instead of merging itself. Automatic merge is only tolerable
  // here because pnpm applies the seven-day cooldown itself; see the following test.
  assert.equal(RENOVATE_CONFIG.lockFileMaintenance?.automerge, true);
});

test("The lockfile refresh path enforces the same seven-day cooldown", () => {
  // Renovate does not resolve a lock file maintenance branch itself. It runs the package
  // manager and commits whatever that produces, so renovate.json's minimumReleaseAge never
  // reaches this path. Without a gate pnpm would resolve a version published minutes ago, and
  // lockFileMaintenance.automerge would then merge it without a human ever seeing it.
  //
  // pnpm reads minimumReleaseAge from pnpm-workspace.yaml and refuses, at resolution time, any
  // version younger than the cutoff. It is expressed in minutes, so the two settings must be
  // derived from one another rather than maintained side by side.
  const cooldown = /^(\d+) days$/u.exec(RENOVATE_CONFIG.minimumReleaseAge ?? "")?.[1];
  assert.ok(cooldown, "renovate.json must state the cooldown as a whole number of days");
  assert.equal(PNPM_WORKSPACE.minimumReleaseAge, Number(cooldown) * 24 * 60);
  assert.equal(PNPM_WORKSPACE.minimumReleaseAge, 10_080);
});

test("pnpm keeps GitHub's dependency graph readable while every CI job installs its exact pin", () => {
  assert.equal(
    PNPM_WORKSPACE.pmOnFail,
    "ignore",
    "pnpm must not prepend its package-manager environment document to pnpm-lock.yaml",
  );
  assert.doesNotMatch(
    PNPM_LOCK,
    /^---$/mu,
    "pnpm-lock.yaml must remain one YAML document for GitHub's dependency graph parser",
  );
  assert.doesNotMatch(
    PNPM_LOCK,
    /^\s*packageManagerDependencies:/mu,
    "the project lockfile must not contain pnpm's environment-only package graph",
  );
  // pmOnFail: ignore turns off pnpm's own version switch, so packageManager is the only pin and
  // pnpm/action-setup must read it rather than carry a second version (ADR 0077).
  assert.match(
    PACKAGE.packageManager ?? "",
    /^pnpm@\d+\.\d+\.\d+$/u,
    "packageManager must stay a bare pnpm@<version>: CONTRIBUTING.md passes it to npm install --global",
  );

  const pnpmJobs: string[] = [];
  for (const {fileName, text} of readWorkflows()) {
    // Node.js 26 no longer ships Corepack, so a corepack step works only on a runner image that
    // happens to carry an older Node.js.
    assert.doesNotMatch(text, /corepack/iu, `${fileName} must install pnpm with pnpm/action-setup`);
    const pinnedSetup = new RegExp(
      `^ +- uses: ${PNPM_SETUP_ACTION}@[0-9a-f]{40} # v\\d+\\.\\d+\\.\\d+$`,
      "u",
    );
    const setupLines = text.split("\n").filter((line) => line.includes(`${PNPM_SETUP_ACTION}@`));
    for (const line of setupLines) {
      assert.match(
        line,
        pinnedSetup,
        `${fileName} must pin pnpm/action-setup by commit SHA with its version comment`,
      );
    }

    const workflow = parse(text) as WorkflowDocument;
    for (const [jobName, {steps = []}] of Object.entries(workflow.jobs ?? {})) {
      const firstPnpmStep = steps.findIndex(stepRunsPnpm);
      if (firstPnpmStep === -1) {
        continue;
      }
      const job = `${fileName}:${jobName}`;
      pnpmJobs.push(job);
      const setupNode = steps.findIndex((step) => stepUses(step, SETUP_NODE_ACTION));
      const setupPnpm = steps.findIndex((step) => stepUses(step, PNPM_SETUP_ACTION));
      assert.ok(setupPnpm !== -1 && setupPnpm < firstPnpmStep, `${job} must install pnpm before using it`);
      // pnpm/action-setup bootstraps pnpm with the npm on PATH, which is the runner image's own
      // Node.js until setup-node runs.
      assert.ok(setupNode !== -1 && setupNode < setupPnpm, `${job} must set up Node.js before pnpm`);
      assert.equal(
        steps[setupPnpm]?.with?.version,
        undefined,
        `${job} must take the pnpm version from packageManager`,
      );
    }
  }
  assert.deepEqual(
    pnpmJobs.sort(),
    ["ci.yml:renovate", "ci.yml:script-tests", "commitlint.yml:commitlint", "release-please.yml:release-please"],
    "the scan must find every job that runs pnpm",
  );
});

test("Nothing quietly exempts a package from the seven-day cooldown", () => {
  // The test above proves the gate is configured. It does not prove the gate still bites,
  // because three separate settings can leave it present and inert. Each is checked here.
  //
  // Not checked, on purpose: that minimumReleaseAgeExclude in pnpm-workspace.yaml is empty.
  // Renovate writes the fixed version into that list as part of a security pull request, so
  // an emptiness assertion would go red exactly when an advisory needs to land, and being a
  // required check it would block the very path that is meant to be the fastest one in the
  // system. The list is kept short instead by a scheduled job that drops any entry whose
  // version has aged past the cutoff, which cannot change what installs: a version older
  // than the cooldown clears the gate on its own merits, with or without the exemption.
  //
  // Also not checked: a top-level minimumReleaseAgeExclude in renovate.json. Renovate has no
  // such option. Its schema defines only minimumReleaseAge and minimumReleaseAgeBehaviour,
  // so the assertion would guard a key that cannot be set, and renovate-config-validator
  // --strict already rejects unknown keys.

  // 1. A packageRule that lowers or drops the cooldown for a subset of packages. This is the
  //    Renovate-side bypass, and it is easy to miss in review because the top-level setting
  //    still reads "7 days".
  //    The one rule that sets it, for Apache artifacts, lengthens the wait (see the Apache test).
  for (const rule of RENOVATE_CONFIG.packageRules) {
    if (!isApacheReleaseAgeRule(rule)) {
      assert.equal(
        rule.minimumReleaseAge,
        undefined,
        "no packageRule may weaken the global seven-day cooldown",
      );
    }
    assert.equal(
      rule.minimumReleaseAgeBehaviour,
      undefined,
      "no packageRule may relax how the cooldown treats a missing publish timestamp",
    );
  }

  // 2. minimumReleaseAgeStrict: false. pnpm would stop failing when no version satisfies both
  //    the range and the age, and would install the immature version anyway, appending it to
  //    minimumReleaseAgeExclude as it went. The gate would look configured and permit
  //    everything it was meant to stop.
  assert.notEqual(
    PNPM_WORKSPACE.minimumReleaseAgeStrict,
    false,
    "minimumReleaseAgeStrict: false makes pnpm install immature versions instead of refusing",
  );

  // 3. trustLockfile: true. pnpm would skip the pass that re-checks entries already committed
  //    in pnpm-lock.yaml, so a lockfile carrying a package that never served its seven days
  //    would install without complaint.
  assert.notEqual(
    PNPM_WORKSPACE.trustLockfile,
    true,
    "trustLockfile: true skips verification of the committed lockfile",
  );

  // 4. minimumReleaseAgeIgnoreMissingTime: true. A version whose registry metadata carries no
  //    publish timestamp would be accepted instead of refused, so anything able to serve
  //    metadata without a time field would sidestep the cooldown entirely. pnpm already fails
  //    closed when the key is absent, but the value is written out in pnpm-workspace.yaml so
  //    the intent outlives a change to that default, and this asserts it stays false rather
  //    than merely unset.
  assert.equal(
    PNPM_WORKSPACE.minimumReleaseAgeIgnoreMissingTime,
    false,
    "minimumReleaseAgeIgnoreMissingTime must stay false so versions of unprovable age are refused",
  );
});
