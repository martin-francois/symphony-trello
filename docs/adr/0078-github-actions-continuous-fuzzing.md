---
status: accepted
date: 2026-07-05
decision-makers: [François Martin, Codex]
consulted:
  - "[ClusterFuzzLite running modes](https://google.github.io/clusterfuzzlite/running-clusterfuzzlite/)"
  - "[ClusterFuzzLite GitHub Actions](https://google.github.io/clusterfuzzlite/running-clusterfuzzlite/github-actions/)"
  - "[ClusterFuzzLite JVM integration](https://google.github.io/clusterfuzzlite/build-integration/jvm-lang/)"
  - "[ClusterFuzzLite parallel crash-reporting issue](https://github.com/google/clusterfuzzlite/issues/142)"
  - "[ClusterFuzzLite silent batch-failure issue](https://github.com/google/clusterfuzzlite/issues/149)"
  - "[ClusterFuzzLite coverage-output issue](https://github.com/google/clusterfuzzlite/issues/150)"
  - "[ClusterFuzzLite crash saving and minimization](https://github.com/google/oss-fuzz/blob/master/infra/cifuzz/fuzz_target.py)"
  - "[JaCoCo change history](https://www.jacoco.org/jacoco/trunk/doc/changes.html)"
  - "[GitHub Actions billing and usage](https://docs.github.com/en/actions/concepts/billing-and-usage)"
  - "[GitHub Actions schedule event](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#schedule)"
  - "[GitHub Actions token-triggered workflow exceptions](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/trigger-a-workflow#triggering-a-workflow-from-a-workflow)"
  - "[ADR 0061](0061-jazzer-and-oss-fuzz-readiness.md)"
informed: [Future maintainers, Contributors]
---

# Run ClusterFuzzLite in GitHub Actions

## Context and Problem Statement

ADR 0061 adds deterministic Jazzer regression tests and OSS-Fuzz-ready standalone fuzz targets.
Those checks protect pull requests and prepare the project for hosted OSS-Fuzz, but OSS-Fuzz
coverage does not start until the external project is accepted and enabled.

How should the project run coverage-guided fuzzing between public release and hosted OSS-Fuzz
acceptance without slowing required pull request CI, consuming limited Blacksmith capacity, or
creating a second target-packaging implementation?

## Decision Drivers

* Keep required pull request CI near the repository's five-minute target.
* Avoid using limited Blacksmith runner capacity for long-running fuzzing.
* Reuse the standalone JVM fuzz targets and packaging logic prepared for OSS-Fuzz.
* Carry useful corpus inputs into later runs through a dedicated public Git repository.
* Preserve crash reproducers and report findings through GitHub issues.
* Keep a vulnerability private until it is fixed.
* Keep repository-specific fuzz orchestration small, versioned, and independently testable.
* Stay below the GitHub-hosted job execution limit.
* Continue fuzzing when GitHub delays or drops a scheduled workflow event.

## Considered Options

* Scheduled ClusterFuzzLite batch fuzzing.
* One combined batch action for all fuzz targets.
* One ClusterFuzzLite batch matrix job per fuzz target.
* Custom scheduled Jazzer JUnit workflow.
* Required pull request continuous fuzzing.
* Blacksmith-hosted scheduled fuzzing.
* Wait for OSS-Fuzz before running continuous fuzzing.
* Self-hosted runner.
* Derive the pinned ClusterFuzzLite runner with the project's JaCoCo version.
* Bind-mount replacement JaCoCo JARs into the official runner.
* Wait for ClusterFuzzLite to update its runner's JaCoCo version.
* Reimplement JVM coverage publication outside ClusterFuzzLite.
* Depend on cron alone for successive long batches.
* Self-dispatch successful batches and run a self-queued idle-chain watchdog.
* Publish findings as readable artifacts and SARIF results.
* Encrypt findings for the maintainer.
* Store findings in a private repository.
* Choose new targets from dated coverage reviews.
* Give saturated targets more runtime instead of adding targets.

## Decision Outcome

Chosen option: ClusterFuzzLite code-change, continuous-build, batch, prune, and coverage operations.

The repository adds `.clusterfuzzlite/` build integration and
`.github/workflows/continuous-fuzzing.yml`. ClusterFuzzLite uses Jazzer for JVM projects and reuses
the OSS-Fuzz build model. The ClusterFuzzLite build script delegates to `oss-fuzz/build.sh`, so
scheduled and future hosted fuzzing package the same standalone `fuzzerTestOneInput` targets.
Each target starts with a small checked-in seed corpus covering valid and malformed forms from its
input grammar. ClusterFuzzLite then persists newly discovered corpus inputs between runs.

Every fuzzing job uses `ubuntu-latest`, not a Blacksmith runner. Batch fuzzing runs on `main` as a
matrix with one job per target, and each job has a 100-minute timeout. A normal cycle has a
19,800-second aggregate budget of four full shares of 4,950 seconds. Every fourth continuous cycle
uses 4,500-second shares, for an 18,000-second aggregate budget, so prune and coverage jobs can
follow before the next batch. `scripts/select-clusterfuzzlite-target` divides that automatic aggregate
by target weights. Four targets have weight 2 and the two reference-parsing targets have weight 1,
so normal full/half allocations are 3,960/1,980 seconds, and maintenance allocations are 3,600/1,800.
Manual `fuzz_seconds` remains one full target share. [ADR 0116](0116-fuzz-trello-card-payload-mapping.md)
records the weighted allocation that follows the earlier even split from
[ADR 0118](0118-fuzz-trello-handoff-tool-write-scope.md). Each target's corpus is stored in the dedicated Git storage repository for
later runs.

Each successful continuous batch dispatches its successor through the workflow-dispatch API. GitHub
allows `workflow_dispatch` events created with `GITHUB_TOKEN` to start another workflow, so the
continuation job needs only repository-scoped `actions: write` permission. A zero-based cycle index
travels with the dispatch and wraps after cycle 3. Cycle 3 runs the shorter batch plus prune and
coverage; cycles 0 through 2 run the normal budget. The continuation script retries a failed
dispatch three times before failing visibly.

A failed batch does not dispatch its own successor. This prevents a checkout, build, or credential
failure from creating an immediate loop of identical failing runs. Completion of any marked long
run starts or refreshes the watchdog, which restarts the chain at cycle 0 after a failed run leaves
the workflow idle.

The watchdog queues its successor before checking the workflow-run API every 15 minutes for 18
iterations. Its 17 waits total 255 minutes. Each successor-queue and batch-state operation has a
two-minute timeout. If both operations reach that limit in every iteration, the monitor consumes at
most 327 minutes. This leaves 23 minutes for checkout and shell overhead before the 350-minute job
timeout. Job-level
concurrency allows one watchdog to run and one successor to wait without cancellation. The queued
successor starts when the current watchdog finishes or is cancelled. A later trusted trigger can
replace the pending job, but it leaves a successor pending behind the active watchdog. Default-branch
changes to either workflow or its orchestration scripts and completion of any marked long run are
additional bootstrap and recovery triggers.

The monitor does not exit after a transient successor-dispatch or batch-state API failure. It
retries the missing successor and the batch check after the next 15-minute wait. The run fails after
its bounded monitoring window only when it never queued a successor or never completed a batch-state
check.

Each check dispatches cycle 0 only when no queued or active run has the `Continuous batch cycle`
run-name prefix. The prefix distinguishes the long batch chain from pull-request, push, and manual
maintenance runs in the same workflow. The completion trigger accepts only `workflow_dispatch` runs
on `main` with that prefix, so a pull-request fuzz failure cannot start the trusted batch chain.

GitHub documents that scheduled events can be delayed or dropped. The first two natural six-hour
schedule slots after rollout created no workflow run despite an active default-branch workflow. On
2026-08-31, the first post-repair watchdog slots at 14:22 and 14:37 UTC also created no run by 14:46
UTC. After a second repair bootstrapped the chain by push at 15:19 UTC, the separate watchdog still
created no scheduled run for its 15:33, 15:48, or 16:03 UTC slots by 16:10 UTC. Moving the schedule
into the established `Continuous Fuzzing` workflow did not fix delivery: its 17:03, 17:18, 17:33,
and 17:48 UTC slots created no workflow runs. The workflow files were active and valid on the
default branch, and the repository had created an earlier scheduled run. Because the GitHub API
contained no run object for any missed slot, workflow conditions and concurrency did not suppress
those runs. The project therefore removed scheduled events from the continuity path and replaced
them with the self-queued watchdog.

Manually dispatched batch runs share a
workflow-level concurrency group, so duplicate recovery dispatches cannot run a second corpus
writer beside the active chain. Manual pruning uses the same concurrency group because it writes the
same corpus branch. Manual smoke batches leave continuation disabled by default; maintainers should
not dispatch a one-off batch while the continuous chain is active.

Each matrix runner removes the other standalone fuzzer wrappers before starting batch mode, so every
target has its own job result, encrypted finding, and issue. A tested repository script performs only
the wrapper selection; ClusterFuzzLite still owns execution, minimization, and corpus persistence.

Parallel fuzzing is disabled. ClusterFuzzLite issue 142 documents that libFuzzer workers can find
crashes and then time out before ClusterFuzzLite reports them. Reliable failure reporting is more
valuable here than using every available core.

Code-change mode runs for five minutes on pull requests. A continuous build is retained after every
push to `main`, allowing code-change mode to suppress crashes that reproduce against the baseline.
Coverage mode runs daily, publishes HTML coverage to the storage repository, and provides the data ClusterFuzzLite
uses to select fuzzers affected by a change. These extra jobs are advisory fuzzing checks and do not
replace the repository's short required verification gate.

The ClusterFuzzLite `v1` runner image bundles JaCoCo 0.8.7. That version rejects the project's Java
25 class files, while ClusterFuzzLite ignores the internal coverage command's nonzero exit and
uploads the partial directory. Coverage therefore runs in a digest-pinned derivative of the same
ClusterFuzzLite runner image. The derivative replaces only the JaCoCo agent and CLI with the version
declared by `jacoco.version` in `pom.xml`; Maven resolves both artifacts before the image is built.
The coverage job installs the project's Java 25 toolchain before this host-side Maven step, so
Maven accepts the Java 25 options in `.mvn/jvm.config`. ClusterFuzzLite continues to own corpus
retrieval, coverage execution, and storage publication. The repository verifier requires the JVM
HTML report, JaCoCo XML, aggregate summary, and every target's summary. It downloads every published
artifact, rejects empty files or malformed JaCoCo XML, confirms that the aggregate contains covered
source files, and confirms that each target covers lines in its intended production resolver,
parser, classifier, or loader. The wrapper preserves
the useful part of ClusterFuzzLite's low-disk cleanup without mounting the host's privileged
container-runtime socket. Coverage mode bypasses ClusterFuzzLite's per-target cleanup, and the
host-launched runner cannot delete host images. On GitHub Actions, the wrapper therefore enumerates
images by repository, digest, and ID. It removes only the digest-pinned JVM builder used by this
checkout and ClusterFuzzLite's per-build `external-cfl-project-*` image. It does not prune the generic
builder cache or remove other language images. Local Docker and Podman runs still build and tag the
derivative coverage image, but they do not delete existing images or prune cache. The wrapper honors
the repository-wide Docker or Podman runtime selection, so maintainers can run the same coverage
path locally.

ClusterFuzzLite requires corpus pruning when batch fuzzing is enabled. A separate job therefore runs
after cycle 3 in `prune` mode with a ten-minute budget. Coverage runs in parallel after the same
cycle. Batch, prune, coverage, and baseline-build jobs can be dispatched manually. Manual batch runs
default to five minutes so maintainers can verify the hosted integration without waiting for a long
batch.

A crash can be a vulnerability that nobody has fixed yet, and everyone can read the logs and artifacts
of a public repository. On 2026-12-29 François Martin decided to encrypt findings, in the same way in
each of his public repositories that fuzz. Until then, the log showed the stack trace and the input,
and the crash was a readable artifact.

`scripts/fuzz-findings/run-clusterfuzzlite` runs the image behind Google's `run_fuzzers` action, pinned
by digest, and writes the output to a file. The log of a clean run shows how many inputs ran, how fast,
and how many were new. It omits the counters for memory and time, because they can point to a slow or
large input. A failed run shows no counters. The container gets no token for uploading artifacts, so
ClusterFuzzLite cannot publish a readable crash either. On a failure, `scripts/fuzz-findings/encrypt`
packs the output and the crash files and encrypts them with AES-256-GCM for a certificate in the
repository, so no workflow holds a secret for this. François Martin has the only private key. This
applies to batch, prune and coverage runs and to pull requests, because a crash in a pull request can
exist on `main` too.

Two more places would show a finding. ClusterFuzzLite's build runs each fuzzer briefly and prints the
result into the public log, so every build sets `bad-build-check: false`; a fuzzer that cannot start fails
its fuzzing step instead. Coverage mode publishes the fuzzers' logs with the HTML report, so the derived
coverage image writes them next to the crash files, which are encrypted when a job fails.

ClusterFuzzLite ends successfully when pruning saves a crash or when it cannot store the corpus. With the
output hidden nobody would see that, so the script fails in both cases.

The crash files are taken from the runner's disk, where ClusterFuzzLite saves them before it minimizes
the input. Before, a minimization that ran out of time lost the crash, because ClusterFuzzLite uploads
only afterwards. In batch runs the script also reports inputs that time out, which ClusterFuzzLite ignores
by default (issue 149) and Google's action cannot change, and crashes that do not happen again when
ClusterFuzzLite repeats the input. Such a finding can come from a slow runner, but a crash that depends on
timing or memory is a real bug too, and dropping it would count the run as clean.

The `report-findings` job is the only one that can write issues, and it runs no fuzzed code. It opens a
`bug` + `fuzzed` issue for the target, assigned to martinfrancois, unless one is open. The issue names
the target, the commit and the run, and nothing about the bug. It has no fingerprint of the stack trace,
because the code is public and a reader could use one to confirm a guess about where the bug is. A second
bug in the same target therefore gets its issue only after the first one is closed. SARIF results no
longer go to code scanning. ClusterFuzzLite found no source location for any Java crash, so code scanning
never showed one.

The build actions are pinned to the commit behind the upstream `v1` tag. Their container image remains
selected by its upstream `v1` image tag; that indirection is part of the upstream action implementation
and cannot be pinned by callers.

The JVM builder copies Java 25 from a versioned, digest-pinned Eclipse Temurin image instead of
downloading the moving `latest/25/ga` archive. Dockerfile's built-in Renovate manager owns the image
tag and digest, so Java updates follow the repository's dependency cooldown and review rules.

ClusterFuzzLite persists corpora on `main` and coverage on `gh-pages` in the dedicated public
`martin-francois/symphony-trello-fuzzing-storage` repository. Pull-request jobs read that public data
without receiving its write credential. Trusted batch, prune, and coverage jobs receive the
`CLUSTERFUZZLITE_STORAGE_TOKEN` repository secret only in storage-write and storage-verification
steps. The batch matrix runs one writer at a time because ClusterFuzzLite pushes every target corpus
to one branch. Repository-owned verification steps check the expected corpus or report path after
each successful storage operation so an upload error cannot leave the workflow green. Baseline builds
and encrypted findings use GitHub Actions artifacts.

This workflow does not replace hosted OSS-Fuzz. Hosted OSS-Fuzz remains the long-term service because
it provides dedicated infrastructure, triage, and broader continuous operation. ClusterFuzzLite is
the repository-owned bridge and continues to use the same fuzz targets.

For the target set, the chosen option is "Choose new targets from dated coverage reviews". Every
change to the target set follows a dated coverage review in `docs/fuzzing-reviews/`. A review ranks
production input boundaries by three things: the uncovered JaCoCo branches a target could reach,
what a defect there would cost, and how much harness the target needs. It prefers extending a
target whose corpus already produces the input grammar over adding a matrix job, and it does not add
a target for code an existing fuzzer already reaches. Each review records its own results, and this
ADR keeps only the rule.

### Consequences

* Good, because long fuzzing runs do not slow required pull request CI.
* Good, because Blacksmith minutes remain reserved for short verification jobs.
* Good, because corpora persist across runs and improve later fuzzing coverage.
* Good, because daily pruning prevents redundant corpus inputs from growing without bound.
* Good, because pull requests receive code-change fuzzing backed by baseline builds and coverage
  data.
* Good, because daily HTML coverage makes fuzz target reach visible without a separate service.
* Good, because nobody but the maintainer can read a finding before it is fixed.
* Good, because a crash survives a minimization that runs out of time.
* Good, because a target that times out or runs out of memory fails its batch job.
* Bad, because everyone can still see that a target failed, and the corpus of the target is public.
* Bad, because the author of a pull request cannot read why fuzzing failed and has to fuzz locally or ask.
* Bad, because the log of a failed run shows no details, so an infrastructure failure needs the
  private key too.
* Bad, because old findings become unreadable if the private key is lost.
* Good, because successful batches start their successors without depending on scheduled-event
  delivery.
* Good, because the four-cycle state keeps pruning and coverage active when GitHub drops scheduled
  events.
* Good, because repository-owned shell logic is limited to tested watchdog and batch orchestration,
  target selection, private runner execution, Java-compatible coverage runner preparation, storage
  verification, and the encryption and reporting of findings.
* Good, because changes to the continuous-workflow implementation bootstrap the chain without
  depending on scheduled-event delivery.
* Good, because completion of a marked long run starts or refreshes recovery without waiting for a
  scheduled event.
* Good, because the watchdog queues its successor before monitoring, so hard cancellation releases
  a pending replacement.
* Bad, because continuous recovery consumes one lightweight GitHub-hosted runner while it waits
  between checks.
* Good, because each target with a finding gets one GitHub issue.
* Good, because the separate storage repository retains corpus history and serves the latest
  coverage report through GitHub Pages.
* Bad, because the external storage write depends on a long-lived cross-repository token. The token
  should be replaced with a repository-scoped credential when GitHub provides one that the upstream
  Docker action can use non-interactively.
* Neutral, because the build action's upstream container image uses the mutable `v1` tag internally.
* Bad, because the matrix builds the JVM fuzzers once per target in every batch instead of once.
* Bad, because serializing storage writers increases batch wall time. It prevents lost corpora until
  ClusterFuzzLite provides atomic concurrent corpus updates or the workflow gains an aggregation job.
* Good, because a hard-cancelled batch is recovered by the independently queued watchdog.
* Neutral, because failed batches restart at cycle 0 through the watchdog instead of immediately
  dispatching their next cycle. This limits setup-failure loops but resets the maintenance index.
* Bad, because ClusterFuzzLite issue 150 reports regressions where coverage mode does not retain the
  generated HTML. Post-merge checks must confirm that `gh-pages` contains the expected report and
  that GitHub Pages serves it.
* Bad, because coverage builds a small derivative runner image before each run. Resolving two JARs
  and adding one image layer costs time but keeps the runtime contents explicit and reproducible.

### Confirmation

Run the repository checks:

```bash
scripts/check-shell-scripts syntax
scripts/check-shell-scripts shellcheck
pnpm run verify:scripts
./mvnw -q -Dtest=ContinuousFuzzingWorkflowTest test
./mvnw -q spotless:check verify
```

After the workflow reaches `main`, dispatch a short hosted batch run and confirm that every
standalone fuzz target builds and runs:

```bash
gh workflow run continuous-fuzzing.yml --ref main \
  -f operation=batch \
  -f fuzz_seconds=60
```

Do not run that one-off smoke test while the continuous chain is active. Bootstrap or restart the
continuous chain with a normal cycle:

```bash
gh workflow run continuous-fuzzing.yml --ref main \
  -f operation=batch \
  -f fuzz_seconds=4950 \
  -f automatic_budget=true \
  -f continue_fuzzing=true \
  -f cycle_index=0
```

Confirm that successful completion of this run creates a queued or in-progress successor with cycle
index 1. Observe at least one cycle-3 completion and verify that prune and coverage finish before the
cycle-0 successor starts.

Then dispatch coverage and inspect the published report. The initial acceptance criterion is that
every fuzzer report exists and each reaches the production parser, classifier, resolver, loader,
or card mapping or tool handler it targets. Record the first report as the baseline. A target that has zero or visibly
shallow reach into its intended entry point needs better seeds or another target before the hosted
setup counts as healthy. Whole-application line coverage is not the target because these fuzzers
deliberately cover untrusted parsing boundaries, not network and orchestration code.

Confirm that the storage repository's `gh-pages` branch contains
`coverage/latest/report/linux/index.html` and that GitHub Pages serves that file.

When a pull request adds or extends a fuzz target, confirm that it links the review in
`docs/fuzzing-reviews/` that selected the target's input boundary, and that the target does not
cover code an existing fuzzer already reaches.

## Pros and Cons of the Options

### Scheduled ClusterFuzzLite Batch Fuzzing

Use the official ClusterFuzzLite actions and the repository's standalone OSS-Fuzz targets for
code-change, continuous-build, batch, prune, and coverage operations.

* Good, because the implementation includes corpus persistence, pruning, and crash minimization.
* Good, because it exercises the same standalone target boundary intended for hosted OSS-Fuzz.
* Good, because the separate storage repository retains corpora and makes coverage browsable.
* Bad, because cross-repository writes require a separately managed credential.
* Bad, because the repository depends on ClusterFuzzLite's action containers and artifact protocol.

### Cron-Only Batch Succession

Start one long batch at each six-hour cron slot and depend on GitHub to deliver every scheduled
event.

* Good, because the workflow has no self-dispatch state.
* Bad, because GitHub documents delayed and dropped scheduled events.
* Bad, because a dropped event leaves the fuzzing pipeline idle until a later schedule arrives.

### Successor Dispatch With a Self-Queued Watchdog

Let every successful batch dispatch the next indexed cycle. Let a separate watchdog queue its
successor before checking the chain every 15 minutes. Also start or refresh the watchdog after
changes to the chain and after a marked long run completes. Dispatch cycle 0 only when the long
workflow has no queued or active run. Failed batches leave recovery to the watchdog so setup
failures cannot create an immediate retry loop.

* Good, because ordinary handoff does not depend on scheduled-event delivery.
* Good, because cycle state carries daily prune and coverage work through the same chain.
* Good, because the repository token can create workflow-dispatch events without a broader token.
* Good, because deterministic events cover bootstrap and marked-run recovery.
* Good, because a pending successor survives cancellation of the active watchdog.
* Bad, because workflow concurrency and cycle state add repository-owned orchestration.
* Bad, because the public repository records consecutive long-lived watchdog runs.

### One Combined Batch Action for All Fuzz Targets

Build every target once and let one ClusterFuzzLite batch invocation divide the budget among
them.

* Good, because one build leaves more runner time for fuzzing.
* Bad, because one job result covers all targets, so an issue cannot name the target that crashed.

### One ClusterFuzzLite Batch Matrix Job per Fuzz Target

Build the same output in one GitHub-hosted job per target, keep one target wrapper in each job, and
run batch mode once per target.

* Good, because every target produces an independent status, encrypted finding, and issue.
* Good, because the jobs can run concurrently without enabling libFuzzer worker parallelism.
* Bad, because repeated image and Maven builds consume more runner minutes.

### Custom Scheduled Jazzer JUnit Workflow

Invoke each JUnit fuzz method from repository-owned shell code and create deduplicated issues.

* Good, because Maven commands are easy to reproduce without the OSS-Fuzz container toolchain.
* Good, because repository-owned code can choose a custom issue format.
* Bad, because it duplicates target discovery, scheduling, failure capture, minimization, corpus
  storage, and reporting behavior already implemented by ClusterFuzzLite.
* Bad, because its JUnit targets differ from the standalone targets prepared for hosted OSS-Fuzz.
* Bad, because without persistent corpora each scheduled run discards useful discovered inputs.

### Required Pull Request Continuous Fuzzing

Run coverage-guided fuzzing as part of every pull request.

* Good, because pull requests receive fuzzing feedback before merge.
* Bad, because long fuzzing contradicts the five-minute required CI target.
* Bad, because it makes ordinary contributions slower and more expensive to review.

### Blacksmith-Hosted Scheduled Fuzzing

Use the same Blacksmith runner class as ordinary CI for scheduled fuzzing.

* Good, because runner behavior stays close to normal CI.
* Bad, because Blacksmith capacity is limited and reserved for short verification jobs.

### Wait for OSS-Fuzz

Do not add a scheduled workflow and rely on hosted OSS-Fuzz after acceptance.

* Good, because OSS-Fuzz is the preferred long-term platform.
* Bad, because active coverage remains absent until the external project is accepted and running.

### Self-Hosted Runner

Run fuzzing continuously on a maintainer-owned host.

* Good, because it can run beyond GitHub-hosted job limits.
* Bad, because it adds host security, credentials, patching, and operational ownership.

### Derive the Pinned ClusterFuzzLite Runner With the Project's JaCoCo Version

Build a local image from the pinned official runner digest and replace only `/opt/jacoco-agent.jar`
and `/opt/jacoco-cli.jar` with Maven-resolved artifacts at the version declared in `pom.xml`.

* Good, because ClusterFuzzLite still owns corpus retrieval, coverage execution, and publication.
* Good, because the image build validates the JaCoCo version before coverage starts.
* Good, because the project and fuzzing coverage use one JaCoCo version selected by Renovate.
* Good, because GitHub-hosted cleanup frees this JVM build's images without exposing the privileged
  runtime socket or changing a local developer's image cache.
* Bad, because the workflow must reproduce the official action's container environment.
* Bad, because each coverage run spends time resolving the artifacts and building one image layer.

### Bind-Mount Replacement JaCoCo JARs Into the Official Runner

Run the pinned official image directly and mount the current JaCoCo agent and CLI over its bundled
files.

* Good, because it avoids building a derivative image.
* Bad, because individual file mounts add host-path and Podman labeling differences to the coverage
  runtime.
* Bad, because the effective image contents are less obvious from an image inspection or build log.

### Publish Findings as Readable Artifacts and SARIF Results

Keep Google's `run_fuzzers` action, which prints the finding and uploads the crash.

* Good, because contributors can diagnose a finding, and the repository owns no wrapper.
* Bad, because an attacker learns about a vulnerability before its fix.

### Encrypt Findings for the Maintainer

Run the same image with its output in a file, and encrypt the output and the crash files.

* Good, because only a public certificate is in the repository and no workflow needs a secret.
* Bad, because the workflow must reproduce the official action's container environment.

### Store Findings in a Private Repository

Push the output and the crash files to a private repository.

* Good, because GitHub's own access control protects them.
* Bad, because each repository that fuzzes needs another long-lived write token.

### Wait for ClusterFuzzLite to Update Its Runner's JaCoCo Version

Keep the official action unchanged and accept missing Java coverage until upstream publishes a
runner that supports Java 25.

* Good, because the repository would not own a coverage wrapper.
* Bad, because the current workflow remains green while publishing an unusable partial report.
* Bad, because the project has no release date or compatibility commitment from upstream.

### Reimplement JVM Coverage Publication Outside ClusterFuzzLite

Run Jazzer and JaCoCo directly in repository scripts, generate the report, and push it to the storage
repository without the ClusterFuzzLite runner.

* Good, because the repository controls every coverage command and failure status.
* Bad, because it duplicates ClusterFuzzLite's corpus download, target execution, report generation,
  and storage protocol.
* Bad, because a second coverage path can drift from code-change target selection and hosted
  OSS-Fuzz packaging.

### Choose New Targets From Dated Coverage Reviews

Measure throughput, corpus growth, coverage, and findings per target, then rank the uncovered input
boundaries and file one implementation issue per selected target.

* Good, because runner time goes to code that no fuzzer reaches yet.
* Good, because a dated record lets the next review compare numbers instead of impressions.
* Bad, because each review needs a maintainer or agent to collect the data before GitHub's 90-day
  log retention removes the batch statistics.

### Give Saturated Targets More Runtime Instead of Adding Targets

Keep the four targets and raise their budgets or batch frequency.

* Good, because it needs no new harness code.
* Bad, because the [first-week review](../fuzzing-reviews/2026-09-07-first-week.md) found that no
  entry point gained more than one branch after the first day, so extra time buys almost no new
  coverage.

## More Information

Keep required CI deterministic and short. If hosted OSS-Fuzz becomes active and provides equivalent
coverage, reassess whether the ClusterFuzzLite chain still justifies its runner use. Prefer reducing
or removing duplicate hosted work over adding continuous fuzzing to pull request CI.
