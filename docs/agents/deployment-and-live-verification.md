# Deployment & live verification

## Scope

How to deploy and verify Symphony for Trello against real systems: when to run live deployment
verification, how live end-to-end runs must be structured, deployment auth and filesystem access,
shipped-skill installation, and installer/onboarding lifecycle coverage. Unit/integration testing
lives in [Testing](testing.md).

## When to verify a deployed change

- When a change affects runtime behavior and the user is likely to verify it manually afterward, ask
  at the end whether to run live deployment verification next when deployment inputs are
  available. Do not deploy or suggest deployment for docs-only changes.
- When fixing a bug that was observed during live deployed execution, and live verification is
  reasonably possible from the current environment, perform the relevant live deployed verification
  before claiming the fix is complete.

## Live bug-fix reproduction loop

- Before changing product code for a bug, deploy the affected current state locally and attempt to
  reproduce the reported symptom. Use real Trello and real Codex when the scenario involves them and
  they are reasonably available. A fake-Codex or mocked phase may help isolate the mechanism, but it
  does not count as real-Codex reproduction.
- Prefer running the reproduction in an isolated Docker or Podman container instead of directly on
  the host whenever the container can faithfully represent the failing environment and interaction.
  Use the host only when the bug depends on host behavior, required integrations cannot be exposed
  safely to the container, or no working container runtime is available; record that reason with the
  reproduction evidence.
- Use only disposable, run-scoped Trello boards, cards, repositories, branches, and workspaces. Never
  reproduce by mutating a production board, a normal working repository, or unrelated external
  state. Record cleanup responsibility and archive or remove the disposable resources after the
  before-and-after loop is complete.
- Record a repeatable, sanitized reproduction procedure and the observable failure criteria before
  implementing the fix. Include the deployed revision, relevant non-secret configuration, inputs,
  and externally visible Trello/Codex outcomes without recording credentials, private links,
  account names, or private host paths.
- If the symptom cannot be reproduced through the live path or the closest safe equivalent, stop the
  bug fix. Report what was attempted, why a required real integration was unavailable when
  applicable, and what happened as expected, then ask for the missing details. Do not substitute a
  speculative code change for a confirmed reproduction.
- After the regression test fails for the bug-specific reason and the fix makes it pass, deploy the
  fixed state and replay the same procedure in the same host or container environment, with the same
  observations and success criteria. Prefer fresh disposable resources when prior state could affect
  the result. Do not claim success if the symptom remains reproducible or the post-fix live replay
  could not be completed; report the exact remaining failure or verification blocker instead.

## Debugging auto-posted setup-failure issues

- When the user provides a GitHub issue that was automatically posted from a local setup failure,
  first debug from the issue as an outside maintainer would. Decide whether the sanitized issue body
  has enough information to identify the root cause. If it does not, improve the diagnostics or
  issue-posting data while keeping secrets, private paths, Trello identifiers, account names, and
  host-specific details redacted. Reproduce locally when feasible, fix the underlying issue once
  enough information is available, add regression coverage, and update expected-vs-unexpected setup
  failure classification when the failure was misclassified.

## Live end-to-end verification

- When reporting live E2E results, state which external systems were real and which parts used test
  doubles. Do not imply that real Codex completed a path when only deterministic fake Codex completed
  it against real Trello.
- For live PR-author verification, inspect every commit in the resulting pull request through GitHub,
  not only the new commit Codex just created. A card is not proven fixed when an existing PR still
  contains earlier commits authored by a generic Codex identity.
- Do not call a live deployment healthy just because the managed process is active. When a real
  workflow has active work, verify that Codex can authenticate, the work finishes or reaches an
  expected terminal state, Trello handoff happens when required, and `/api/v1/state` has no
  unexpected running or retrying entries.
- Live deployment verification loops must poll Trello comments and the card's current list on every
  pass, not only the local state endpoint. Use a fresh timestamp cutoff after each restart so old
  blocker comments do not fail a fixed run, but fail immediately on any new blocker, auth, or sandbox
  comment.
- Do not manually move a Trello card to prove an automatic workflow transition works. For transition
  bugs, fix the code or workflow, reproduce with a fresh card or freshly queued card, and verify that
  Symphony performs the move itself.
- For Trello in-progress routing, verify `max_concurrent_agents` against visible board state, not
  only `/api/v1/state`. When an in-progress list is configured, cards waiting for retry/backoff or
  blocked by concurrency should not remain in `In Progress`; that list should show cards currently
  worked by active Codex workers.
- For PR handoff behavior, do not treat every non-green CI state as blocked. If CI fails because of
  the card's changes or current branch, the card should stay active while Codex reruns the failing
  check or closest local equivalent and fixes regressions. A passing rerun alone does not clear an
  intermittent regression. Handoff with a flaky-check caveat requires target-branch evidence that
  the failure is pre-existing and not worsened. Otherwise keep it within the current card until
  fixed or record an explicit verification blocker. If CI is pending or stale, Codex waits,
  refreshes, or reruns checks. If CI is unavailable because of external quota/infrastructure limits,
  Codex must run equivalent local CI checks before handoff. If CI fails for a clearly unrelated
  reason, first establish that it exists on the actual target branch and record the revision and
  evidence. Apply the follow-up policy in SPEC section 11.7 to actionable pre-existing findings.
  Handoff is acceptable when card-specific validation and related checks are clean and the Trello
  comment records the evidence. Problems introduced or worsened by the change stay in the current
  card until the regression is fixed. `CodexSkillStructureTest` and `TrelloBoardSetupTest` check
  the shipped policy. Handoff review must check the workpad and follow-up cards for target-revision
  evidence, regression repairs, and reproduction and verification steps that work on another machine.
- For repeatable live bug-bash coverage, use `scripts/live-bugbash/run.sh` and its manifest (see
  [Live bug bash harness](../live-bugbash.md)). Report rows that ran against its local fake Trello
  API, tagged `trello:fake`, as rehearsals, not live Trello coverage. When a live run finds a
  repeatable scenario that the manifest lacks, add it as a manifest row.
- For live E2E, run the deterministic fake-Codex phase before real Codex. Then run strict real-Codex
  checks against real Trello with fresh cards and wait for both Trello handoff completion and
  `/api/v1/state` returning to zero running/retrying before claiming real-Codex coverage.
- Live import-board coverage must include at least one genuinely non-default existing board
  structure, not only a Symphony-generated board imported back again. Use explicit non-default active
  and terminal list names, then verify fake-Codex first and strict real-Codex after.
- When a live run uncovers a broken scenario after an earlier health claim, record the reproducible
  scenario in `docs/live-e2e.md` and create or update GitHub issues, through the
  [issue forms](github-issue-triage.md#issue-forms), before fixing behavior. Capture
  both the user-visible symptoms and the underlying cause when they are distinct. Keep the broken
  live state available when the user asks to reproduce it before a fix.

## Hosted continuous-workflow verification

- When the user requests a hosted workflow to run continuously, derive its intended duty cycle from
  every job budget, setup and persistence step, timeout, concurrency rule, and handoff trigger. Do
  not equate the presence of recurring cron entries with continuous execution.
- Use deterministic repository events for initial bootstrap and failed-run recovery when the host
  provides them. A continuity mechanism must recover from hard cancellation and missed event
  delivery without assuming that the host will deliver a later scheduled event. Do not leave
  continuous work idle while waiting to prove that a scheduled event eventually arrives.
- Start a soak window only after the first unattended long run begins. Monitoring repository state,
  published artifacts, or old successful runs while no intended job is active does not count toward
  that window. Observe run creation, the active workload, every inter-job handoff, external state
  persistence, failure reporting, and the next workflow-run handoff.
- Keep the soak open long enough to exercise every distinct daily path. Restart or extend the
  relevant evidence window after a repair. For ClusterFuzzLite, live review must cover a successor
  dispatch, all four target jobs, a maintenance cycle, corpus persistence, pruning, coverage Pages,
  encrypted findings, and fuzz-created issues. `ContinuousFuzzingWorkflowTest` enforces the static handoff
  and maintenance contract; the pull-request validation record must identify the hosted runs that
  provide live evidence.

## Deployment auth and filesystem access

- For deployment auth, prefer reusing the existing Codex CLI auth file from `codex login`. Do not
  steer users toward configuring raw OpenAI API keys unless they explicitly ask for that mode.
- For deployment filesystem access, describe the concept as "allowed host paths". The allowed entries
  can be multiple files or folders; do not imply they must be repository or project roots. Explain
  that undeclared host paths are blocked by default for security reasons so Trello cards cannot make
  Codex read or edit unrelated files. Trello-visible blocker comments and workpad updates for
  filesystem access must not copy absolute host paths, per-card workspace locations, account names, or
  deployment-specific paths. Refer to them as "the requested path" or "the per-card workspace",
  explain the security default, and point to the exact setup option or workflow setting that relaxes
  access.
- Do not assume the person using the Trello board has shell access to the machine where Symphony runs.
  For cards that wait, block, or do not move, make the actionable reason visible on the Trello card
  itself through the workpad, a managed status comment, or the configured handoff/blocker comment.
  Local logs and diagnostics can carry operator detail, but they are not enough as the only user-facing
  explanation.

## Generated workflows, PR publishing, and shipped skills

- For repository-changing work, generated workflows and PR publishing instructions should create
  ready-for-review, non-draft pull requests by default. Use a draft PR only when the Trello card
  explicitly asks for a draft PR.
- For PR-bound commits, generated workflows and commit instructions should reuse a checkout-local Git
  author only when the author is complete and marked as verified for this workflow. Only call GitHub
  APIs again when that verified author config is missing or incomplete.
- When generated workflows reference Symphony's `.codex/skills`, make sure deployed per-card
  workspaces receive the namespaced shipped skills after workspace sync hooks and before Codex
  starts. Do not rely on the target repository containing Symphony-specific skill files, and do not
  dirty checkout-root Git status with shipped skill files.
- Install workspace-local shipped skills only when the rendered prompt references the namespaced
  Symphony skill paths, so workflows whose prompts do not use the shipped skills, such as
  hand-authored workflows that clone into an empty workspace root, keep their expected workspace
  shape.
- `.codex/skills/symphony-trello-board-cards` is a user-level skill for the `card` commands
  ([ADR 0134](../adr/0134-manage-board-cards-through-cli-commands-and-a-codex-skill.md)). The
  installers copy it into the user's Codex skills directory and the release archive must contain it.
  Keep it out of `CodexSkillCatalog.SKILL_NAMES`, because worker runs use their own Trello tools.
  Installer test source repositories include it only when a test calls `addCodexSkill`, so other
  tests can create their own files and links under `.codex`.
- The generated workflow body must depend only on `GeneratedWorkflowBodyInputs`, because workflow
  body migration re-renders it from recorded inputs
  ([ADR 0095](../adr/0095-generated-workflow-body-migration.md)). When a body change needs a new
  setup input, add a field to that record whose missing-value default renders the previous body,
  and never remove or rename a recorded field. Body text changes themselves need no migration
  code.

## Local credentials

- For local Trello credentials, use ignored project-root `.env` files created from `.env.example`.
  Real environment variables still take precedence over `.env`. Do not print secret values in command
  output.

## PostHog infrastructure is code-first

- PostHog setup is owned by `infra/posthog` (OpenTofu) and the named API supplements in
  `scripts/posthog-infra.ts`. For an authorized configuration change: inspect the scope, update the
  canonical definition first, review `scripts/posthog-infra plan` and `gaps diff`, apply, read back
  with `verify`, and update [docs/posthog-infrastructure.md](../posthog-infrastructure.md) or the
  ADR in the same task. Do not finish with a UI-only or API-only configuration change; reconcile an
  emergency manual change into the definition immediately. Enforcement: CI validates formatting and
  the configuration without credentials; the credentialed plan, apply, and report run only from a
  maintainer's machine, and pull-request review checks that the report or plan output is cited.
- Operational data actions are not configuration resources: synthetic fixture events, the erasure
  of one installation's data, and the per-installation reset procedure stay in the maintainer
  runbook and its harness, never in the OpenTofu definition. Enforcement: pull-request review of
  any change under `infra/posthog`.
- The permission to discard pre-release Symphony project data that ADR 0080 records was specific to
  that rebuild. Deleting a released project's real data or rotating its capture token needs an
  explicit maintainer decision recorded in an ADR; do not treat a routine `apply` or `destroy` as
  that decision. Enforcement: pull-request review of the handoff that names the `destroy` or the
  token change; no workflow or script runs either on its own.

## Installer and onboarding lifecycle coverage

- For installer/onboarding changes, do not rely on syntax checks or dry runs alone. Add or update
  deterministic lifecycle coverage that drives prompts through a real pseudo-terminal when prompts
  exist, uses test doubles for external tools and services, verifies install/update/start/status
  behavior, and proves uninstall removes installer-managed files and state without external side
  effects.

## References

- [Testing](testing.md)
- [Documentation & README](documentation-and-readme.md)
- [Private-context redaction](private-context-redaction.md)
- [GitHub issue triage](github-issue-triage.md)
