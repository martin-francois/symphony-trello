# Symphony Service Specification

Status: Final Trello-compatible, language-agnostic

Purpose: Define a service that orchestrates coding agents to get project work done from Trello cards.

This specification is the normative contract for Symphony for Trello. It adapts the upstream
Symphony specification from Linear to Trello while keeping shared Symphony concepts as close as
practical to the upstream spec. The upstream reference implementation is useful context for intent
and edge cases. A difference from it is acceptable when the Java behavior still follows this
specification, fits Trello, and is covered by project ADRs.

## Normative Language

The key words `MUST`, `MUST NOT`, `REQUIRED`, `SHOULD`, `SHOULD NOT`, `RECOMMENDED`, `MAY`, and
`OPTIONAL` in this document are to be interpreted as described in RFC 2119.

`Implementation-defined` means the behavior is part of the implementation contract, but this
specification does not prescribe one universal policy. Implementations MUST document the selected
behavior.

## 1. Problem Statement

Symphony is a long-running automation service that continuously reads work from Trello, creates an
isolated workspace for each Trello card, and runs a coding agent session for that card inside the
workspace.

The service solves four operational problems:

- It turns card execution into a repeatable daemon workflow instead of manual scripts.
- It isolates agent execution in per-card workspaces so agent commands run only inside per-card
  workspace directories.
- It keeps the workflow policy in-repo (`WORKFLOW.md`) so teams version the agent prompt and runtime
  settings with their code.
- It provides enough observability to operate and debug multiple concurrent agent runs.

Implementations are expected to document their trust and safety posture explicitly. This
specification does not require a single approval, sandbox, or operator-confirmation policy; some
implementations target trusted environments with a high-trust configuration, while others require
stricter approvals or sandboxing.

Important boundary:

- Symphony is a scheduler/runner and Trello reader.
- This means the orchestrator does not hard-code business-specific card mutation policy. It does
  not mean every Symphony workflow is read-only.
- Card writes, such as list moves, comments, checklist updates, labels, attachments, and PR links,
  are typically performed by the coding agent using tools available in the workflow/runtime
  environment.
- A successful run can end at a workflow-defined handoff list or state, for example `Human Review`,
  not necessarily `Done`.
- Trello Automation/Butler is not required for this workflow.
- The service uses the Trello REST API.
- All Trello requirements in this specification MUST be implementable on a Trello Free Workspace.

## 2. Goals and Non-Goals

### 2.1 Goals

- Poll Trello on a fixed cadence and dispatch work with bounded concurrency.
- Maintain a single authoritative orchestrator state for dispatch, retries, and reconciliation.
- Create deterministic per-card workspaces and preserve them across runs.
- Stop active runs when Trello card state changes make them ineligible.
- Recover from transient failures with exponential backoff.
- Load runtime behavior from a repository-owned `WORKFLOW.md` contract.
- Expose operator-visible observability, at minimum structured logs.
- Support Trello/filesystem-driven restart recovery without requiring a persistent database; exact
  in-memory scheduler state is not restored.
- Remain compatible with Trello Free plan constraints by relying only on boards, lists, cards,
  labels, comments, normal card checklists, card due dates, and normal card attachments within
  Free-plan limits.

Note: this specification uses Trello's term "list" for the visible board lane that contains cards.

### 2.2 Non-Goals

- Rich web UI or multi-tenant control plane.
- Prescribing a specific status page or terminal UI implementation.
- General-purpose workflow engine or distributed job scheduler.
- Built-in business logic for how to edit cards, PRs, or comments. That logic lives in the workflow
  prompt and agent tooling.
- Requiring workflow handoff to be manual. Read-only operation is a valid deployment mode, but
  write-capable workflows may provide scoped Trello tools for agent-driven handoff.
- Mandating strong sandbox controls beyond what the coding agent and host OS provide.
- Mandating a single default approval, sandbox, or operator-confirmation posture for all
  implementations.
- Requiring Trello Automation/Butler rules.
- Requiring paid-plan-only Trello features.
- Requiring a Trello Power-Up to be enabled on the configured board. Trello credentials are managed
  through Trello's developer API key/token flow, but this service does not depend on board-level
  Power-Up behavior.

## 3. System Overview

### 3.1 Main Components

1. `Workflow Loader`
   - Reads `WORKFLOW.md`.
   - Parses YAML front matter and prompt body.
   - Returns `{config, prompt_template}`.

2. `Config Layer`
   - Exposes typed getters for workflow config values.
   - Applies defaults and environment variable indirection.
   - Performs validation used by the orchestrator before dispatch.

3. `Trello Tracker Client`
   - Fetches candidate cards in active Trello lists/states.
   - Fetches current states for specific card IDs for reconciliation.
   - Fetches terminal-state cards during startup cleanup.
   - Normalizes Trello payloads into a stable card model.

4. `Orchestrator`
   - Owns the poll tick.
   - Owns the in-memory runtime state.
   - Decides which cards to dispatch, retry, stop, or release.
   - Tracks session metrics and retry queue state.

5. `Workspace Manager`
   - Maps card identifiers to workspace paths.
   - Ensures per-card workspace directories exist.
   - Runs workspace lifecycle hooks.
   - Cleans workspaces for terminal cards.

6. `Agent Runner`
   - Creates workspace.
   - Builds prompt from card + workflow template.
   - Launches the coding agent app-server client.
   - Streams agent updates back to the orchestrator.

7. `Status Surface` (OPTIONAL)
   - Presents human-readable runtime status, for example terminal output, status page, or another
     operator-facing view.

8. `Logging`
   - Emits structured runtime logs to one or more configured sinks.

### 3.2 Abstraction Levels

Symphony is easiest to port when kept in these layers:

1. `Policy Layer` (repo-defined)
   - `WORKFLOW.md` prompt body.
   - Team-specific rules for card handling, validation, and handoff.

2. `Configuration Layer` (typed getters)
   - Parses front matter into typed runtime settings.
   - Handles defaults, environment tokens, and path normalization.

3. `Coordination Layer` (orchestrator)
   - Polling loop, card eligibility, concurrency, retries, reconciliation.

4. `Execution Layer` (workspace + agent subprocess)
   - Filesystem lifecycle, workspace preparation, coding-agent protocol.

5. `Integration Layer` (Trello adapter)
   - API calls and normalization for Trello board/list/card data.

6. `Observability Layer` (logs + OPTIONAL status surface)
   - Operator visibility into orchestrator and agent behavior.

### 3.3 External Dependencies

- Trello REST API for `tracker.kind: trello`.
- Local filesystem for workspaces and logs.
- OPTIONAL workspace population tooling, for example Git CLI, if used.
- Coding-agent executable that supports the targeted Codex app-server mode.
- Host environment authentication for Trello and the coding agent.

## 4. Core Domain Model

### 4.1 Entities

#### 4.1.1 Card

Normalized Trello card record used by orchestration, prompt rendering, and observability output.

Fields:

- `id` (string)
  - Stable Trello card ID.
- `identifier` (string)
  - Human-readable card key.
  - Default derivation:
    - `<card_identifier_prefix>-<shortLink>` when Trello `shortLink` is available.
    - `<card_identifier_prefix>-<id>` when `shortLink` is unavailable.
    - Trello card `id` otherwise.
  - Do not include Trello `idShort` in the default workspace identifier because it is board-scoped
    and can change when a card moves between boards.
- `title` (string)
  - Trello card `name`.
- `description` (string or null)
  - Trello card `desc`.
- `priority` (integer or null)
  - Lower numbers are higher priority in dispatch sorting.
  - Trello has no native core priority field; priority is derived from configured priority labels or
    is null.
- `state` (string)
  - Normalized Trello card state used by orchestration.
  - For open cards in open lists on an open board, this is the current Trello list name.
  - For archived cards, this SHOULD be `Archived`.
  - For cards inside archived lists, this SHOULD be `ArchivedList`.
  - For cards inside archived boards, this SHOULD be `ArchivedBoard`.
  - For deleted cards discovered by a per-card lookup, this MAY be `Deleted`.
- `state_source` (string)
  - One of:
    - `list`
    - `card_closed`
    - `list_closed`
    - `board_closed`
    - `deleted`
    - `unknown`
- `list_id` (string or null)
  - Current Trello list ID.
- `list_name` (string or null)
  - Current Trello list name when available.
- `list_closed` (boolean or null)
  - Whether the containing Trello list is archived when known.
  - Trello's REST API exposes this archived-list state as `closed`.
- `board_id` (string or null)
  - Trello board ID for the card.
  - For Trello candidate cards and per-card refresh results, this MUST be populated from `idBoard`.
- `board_closed` (boolean or null)
  - Whether the containing Trello board is archived when known.
  - Trello's REST API exposes this archived-board state as `closed`.
- `closed` (boolean)
  - Trello card archived flag.
  - Trello's REST API field name is `closed`.
- `id_short` (integer or null)
  - Trello `idShort`, when available.
- `short_link` (string or null)
  - Trello `shortLink`, when available.
- `short_url` (string or null)
  - Trello `shortUrl`, when available.
- `branch_name` (string or null)
  - Null by default because Trello has no native branch metadata.
  - Implementations MAY derive this from a documented convention, for example a checklist item,
    label, card description marker, or attachment.
- `url` (string or null)
  - Trello card URL.
- `labels` (list of strings)
  - Normalized to lowercase.
- `label_ids` (list of strings)
  - Trello label IDs, if available.
- `members` (list of strings)
  - Member usernames or IDs if the implementation fetches them; otherwise empty.
- `checklists` (list of checklist records)
  - Normal Trello card checklists fetched for active candidate prerequisite parsing and for selected
    card prompt context.
  - Default: empty list.
  - Each checklist record contains:
    - `id` (string or null)
    - `name` (string or null)
    - `items` (list of checklist item records)
  - Each checklist item record contains:
    - `id` (string or null)
    - `text` (string or null)
    - `complete` (boolean)
- `attachments` (list of attachment records)
  - Normal Trello card attachments fetched for selected card prompt context.
  - Attachments are relationship context only; they do not populate `blocked_by`.
  - Default: empty list.
  - Each attachment record contains:
    - `id` (string or null)
    - `name` (string or null)
    - `url` (string or null)
- `trello_references` (list of reference records)
  - Structured Trello card references found on the selected Trello card for agent safety-net
    context.
  - References from title, description, checklist items, attachments, and rendered Trello comments
    are deduplicated before lookup.
  - These references are context only unless they came from a scheduler-enforced prerequisite
    checklist convention.
  - Default: empty list.
  - Each reference record contains:
    - `source` (string)
    - `text` (string or null)
      - The source line containing the reference, without its line separator. Whitespace within
        that line is preserved. When a reference occurs more than once, its first source line wins.
    - `lookup_id` (string)
    - `identifier` (string or null)
    - `title` (string or null)
    - `state` (string or null)
    - `url` (string or null)
    - `status` (string)
    - `terminal` (boolean or null)
- `prerequisite_problems` (list of prerequisite problem records)
  - Structured issues discovered while parsing or synchronizing Trello prerequisite checklists.
  - Default: empty list.
  - Each problem record contains:
    - `code` (string)
    - `message` (string)
    - `checklist` (string or null)
- `blocked_by` (list of blocker refs)
  - Trello has no native blocker relation.
  - Default: empty list.
  - The Java Trello implementation derives blockers only from the documented Trello prerequisite
    checklist convention below. Arbitrary title, description, Trello comment, attachment, or Markdown
    checklist links are agent safety-net context and MUST NOT populate scheduler `blocked_by`.
  - Each blocker ref contains:
    - `id` (string or null)
    - `identifier` (string or null)
    - `state` (string or null)
    - `url` (string or null)
- `comments` (list of comment records)
  - Recent Trello card comments rendered for the coding agent.
  - Default: empty list.
  - Implementations SHOULD include enough recent comments for rework and review context when
    fetching a card for prompt rendering.
  - Implementations MAY include an older durable workpad comment even when it falls outside the
    normal recent-comment window.
  - Each comment record contains:
    - `id` (string or null)
    - `text` (string)
    - `author` (string or null)
    - `created_at` (timestamp or null)
- `created_at` (timestamp or null)
  - Trello does not expose a simple first-class creation timestamp on all card payloads.
  - Implementations MAY derive this from the Trello card ObjectId timestamp when available.
- `updated_at` (timestamp or null)
  - Trello `dateLastActivity`, if available.
- `due_at` (timestamp or null)
  - Trello `due`, if available.
- `due_complete` (boolean or null)
  - Trello `dueComplete`, if available.
- `position` (number or null)
  - Trello `pos`, if available.

#### 4.1.2 Workflow Definition

Parsed `WORKFLOW.md` payload:

- `config` (map)
  - YAML front matter root object.
- `prompt_template` (string)
  - Markdown body after front matter, trimmed.

#### 4.1.3 Service Config (Typed View)

Typed runtime values derived from `WorkflowDefinition.config` plus environment resolution.

Examples:

- poll interval
- workspace root
- active and terminal Trello states/lists
- concurrency limits
- coding-agent executable/args/timeouts
- workspace hooks

#### 4.1.4 Workspace

Filesystem workspace assigned to one card identifier.

Fields (logical):

- `path` (absolute workspace path)
- `workspace_key` (sanitized card identifier)
- `created_now` (boolean, used to gate `after_create` hook)

#### 4.1.5 Run Attempt

One execution attempt for one card.

Fields (logical):

- `card_id`
- `card_identifier`
- `attempt` (integer or null, `null` for first run, `>=1` for retries/continuation)
- `workspace_path`
- `started_at`
- `status`
- `error` (OPTIONAL)

#### 4.1.6 Live Session (Agent Session Metadata)

State tracked while a coding-agent subprocess is running.

Fields:

- `session_id` (string, `<thread_id>-<turn_id>`)
- `thread_id` (string)
- `turn_id` (string)
- `codex_app_server_pid` (string or null)
- `last_codex_event` (string/enum or null)
- `last_codex_timestamp` (timestamp or null)
- `last_codex_message` (summarized payload)
- `codex_input_tokens` (integer)
- `codex_output_tokens` (integer)
- `codex_total_tokens` (integer)
- `last_reported_input_tokens` (integer)
- `last_reported_output_tokens` (integer)
- `last_reported_total_tokens` (integer)
- `turn_count` (integer)
  - Number of coding-agent turns started within the current worker lifetime.

#### 4.1.7 Retry Entry

Scheduled retry state for a card.

Fields:

- `card_id`
- `identifier` (best-effort human ID for status surfaces/logs)
- `attempt` (integer, 1-based for retry queue)
- `due_at_ms` (monotonic clock timestamp)
- `timer_handle` (runtime-specific timer reference)
- `error` (string or null)

#### 4.1.8 Orchestrator Runtime State

Single authoritative in-memory state owned by the orchestrator.

Fields:

- `poll_interval_ms` (current effective poll interval)
- `max_concurrent_agents` (current effective global concurrency limit)
- `running` (map `card_id -> running entry`)
- `claimed` (set of card IDs reserved/running/retrying)
- `retry_attempts` (map `card_id -> RetryEntry`)
- `ignored_worker_identities` (bounded set of worker identities whose late events are ignored)
- `completed` (set of card IDs; bookkeeping only, not dispatch gating)
- `codex_totals` (aggregate tokens + runtime seconds)
- `codex_rate_limits` (latest rate-limit snapshot from agent events)

### 4.2 Stable Identifiers and Normalization Rules

- `Card ID`
  - Use for Trello lookups and internal map keys.
- `Card Identifier`
  - Use for human-readable logs and workspace naming.
- `Workspace Key`
  - Derive from `card.identifier` by replacing any character not in `[A-Za-z0-9._-]` with `_`.
  - Use the sanitized value for the workspace directory name.
- `Normalized Card State`
  - `normalize_state_name(value)` means trim leading/trailing whitespace, collapse internal
    whitespace to a single space, and lowercase using locale-independent case folding.
  - Compare configured state names and Trello list-derived state names only after
    `normalize_state_name`.
  - For non-archived cards in open lists on open boards, the state is the current list name.
  - For archived cards, cards in archived lists, cards in archived boards, and deleted cards, use
    the special states defined in Section 4.1.1.
- `Session ID`
  - Compose from coding-agent `thread_id` and `turn_id` as `<thread_id>-<turn_id>`.

## 5. Workflow Specification (Repository Contract)

### 5.1 File Discovery and Path Resolution

Workflow file path precedence:

1. Explicit application/runtime setting, set by CLI startup path.
2. Java implementation extension: `SYMPHONY_WORKFLOW_PATH`, when set.
3. Default: `WORKFLOW.md` in the current process working directory.

Loader behavior:

- If the file cannot be read, return `missing_workflow_file` error.
- The workflow file is expected to be repository-owned and version-controlled.

### 5.2 File Format

`WORKFLOW.md` is a Markdown file with OPTIONAL YAML front matter.

Design note:

- `WORKFLOW.md` SHOULD be self-contained enough to describe and run different workflows, including
  prompt, runtime settings, hooks, and Trello selection/config, without requiring out-of-band
  service-specific configuration.

Parsing rules:

- If file starts with `---`, parse lines until the next `---` as YAML front matter.
- Remaining lines become the prompt body.
- If front matter is absent, treat the entire file as prompt body and use an empty config map.
- YAML front matter MUST decode to a map/object; non-map YAML is an error.
- Front matter MUST contain a single YAML document. A second document, including an empty one,
  or content after an explicit `...` document end MUST fail with `workflow_parse_error` naming
  the front matter line where the second document or trailing content starts. A final `...`
  followed only by whitespace and comments remains valid. Remove inner document markers and
  combine the settings into one document to migrate an affected workflow.
  An invalid first document retains its existing error, including `workflow_front_matter_not_a_map`
  for a sequence, before the reader inspects later documents.
- YAML directives without a following document MUST fail with `workflow_parse_error`.
- Front matter that is empty, or whose lines hold only spaces and comments, decodes to an empty
  config map, the same as front matter that is the YAML value `null`. A tab that starts a line,
  alone or before a comment, is a YAML syntax error and so a `workflow_parse_error`.
- Prompt body is trimmed before use.

YAML rules for front matter:

These rules go beyond the upstream Symphony specification, which leaves them open. They apply in
block and flow style, at every nesting level, and inside sequences.

- Plain settings retain YAML scalar types such as `yes` as a boolean, `~` as null and `1_000` as
  an integer. Quoted versions of those values remain strings. Use ordinary line endings between
  entries. Unicode next-line (U+0085), line and paragraph separators are scalar content.
- An alias (`*name`) resolves to the value of the node whose anchor `&name` is the last one before
  the alias, whether that value is a scalar, a sequence, or a map. An alias with no earlier anchor
  of that name, or an alias inside the node that this last anchor marks, is a
  `workflow_parse_error`.
- Alias expansion is bounded. All aliases in one front matter MUST NOT copy more than 10,000 YAML
  nodes in total (each scalar, sequence, and map counts as one node), and MUST NOT copy more than
  1,000,000 characters of scalars in total (every character of every copied scalar, keys
  included); beyond either limit, loading fails with `workflow_parse_error`. Copies MUST NOT nest the
  front matter deeper than the 1,000 levels the YAML reader allows; deeper copies fail with
  `workflow_parse_error` naming the alias. A copy keeps the value an inner alias had where the
  anchor was defined, even if an anchor of the same name is defined again later.
- A setup write that rewrites the front matter stores each alias as a written-out copy of its
  value and drops the anchors. It reads a key without a value as `null`, as the loader does, and
  writes it back as `null`.
- A YAML merge key is a `workflow_parse_error` whose message names the key's path. A merge key is
  the plain scalar `<<` or a key tagged `!!merge`; YAML 1.2 has no merge keys. A quoted `"<<"` or
  `'<<'`, or `! <<` with the non-specific tag, is an ordinary string key.
- A map that contains the same key twice is a `workflow_parse_error` whose message names the key's
  path. Keys compare by their text, so `a`, `"a"`, and `'a'` are the same key, and so are `1` and
  `"1"`. A key that an alias supplies counts the same way, and the message names it by the alias,
  such as `*name`, so that it never shows a value.
- A malformed tag on a key, a scalar, a sequence, or a map is a `workflow_parse_error`. A tag is
  malformed when it contains a `%` that is not followed by two hexadecimal digits, or when it is a
  verbatim tag `!<...>` whose content is neither a local tag (`!` followed by at least one character)
  nor a URI with a scheme. Only the scheme of the URI is checked. The rule for `%` also applies to the prefix that a `%TAG` directive
  defines. A valid escape such as `%20` still loads, and a well-formed tag that YAML does not define is
  still ignored.

Returned workflow object:

- `config`: front matter root object, not nested under a `config` key.
- `prompt_template`: trimmed Markdown body.

### 5.3 Front Matter Schema

Core top-level keys:

- `tracker`
- `polling`
- `workspace`
- `hooks`
- `agent`
- `codex`

Extension top-level keys defined in this specification:

- `server`
- `trello_tools`
- `worker`
- `github` (Java implementation extension, see Section 19.6)

Unknown keys SHOULD be ignored for forward compatibility.

Note:

- The workflow front matter is extensible. Extensions MAY define additional top-level keys without
  changing the core schema above.
- Extensions SHOULD document their field schema, defaults, validation rules, and whether changes
  apply dynamically or require restart.

Generated workflow output follows the current documented contract. Runtime and setup code MUST parse
the supplied workflow as current input. They MUST NOT carry product migration code, historical
generated-template detection, or automatic upgrades unless an explicit issue, specification change,
or ADR defines the supported compatibility contract. Temporary migration behavior MUST also define
the condition that removes it.

The Java implementation defines one such permanent compatibility contract: generated workflow body
migration in Section 19.4.1. It compares bodies only with recorded generated text and never detects
historical templates by fingerprint.

Generated workflows explicitly configure Codex with `workspaceWrite` and `networkAccess: true` so
selected repository URLs can be cloned while keeping filesystem writes limited to the workspace and
configured roots. Hand-authored workflows keep their configured Codex sandbox policy and are
validated through the current schema.

#### 5.3.1 `tracker` (object)

Fields:

- `kind` (string)
  - REQUIRED for dispatch.
  - Current supported value: `trello`
- `endpoint` (string)
  - Default for `tracker.kind == "trello"`: `https://api.trello.com/1`
- `api_key` (string)
  - MAY be a literal token, `$VAR_NAME`, or an implementation-defined file reference.
  - This Java implementation supports `file:/path` for file-backed secrets, resolves relative file
    paths relative to the directory containing `WORKFLOW.md`, strips trailing line breaks, and
    rejects files larger than 64 KiB.
  - Default environment variable for `tracker.kind == "trello"`: `TRELLO_API_KEY`.
  - If `$VAR_NAME` resolves to an empty string, treat the key as missing.
- `api_token` (string)
  - MAY be a literal token, `$VAR_NAME`, or an implementation-defined file reference.
  - This Java implementation supports `file:/path` for file-backed secrets, resolves relative file
    paths relative to the directory containing `WORKFLOW.md`, strips trailing line breaks, and
    rejects files larger than 64 KiB.
  - Default environment variable for `tracker.kind == "trello"`: `TRELLO_API_TOKEN`.
  - If `$VAR_NAME` resolves to an empty string, treat the token as missing.
- `board_id` (string)
  - REQUIRED for dispatch when `tracker.kind == "trello"`.
  - May be a Trello board ID, shortLink, or another board identifier accepted by the implementation's
    Trello API client.
  - Implementations MUST resolve this value to the board ID returned by Trello during validation/startup
    and use that resolved ID for all runtime board-scope checks.
- `active_states` (list of strings)
  - Trello list names or normalized special states considered dispatch-active.
  - Default: `Todo`, `In Progress`
  - Production deployments SHOULD explicitly configure `active_states` or `active_list_ids` for the
    intended Trello workflow; the default preserves the original Symphony starter behavior.
  - Production startup SHOULD emit an operator-visible warning when neither `active_states` nor
    `active_list_ids` is explicitly configured.
- `active_list_ids` (list of strings)
  - OPTIONAL Trello list IDs considered dispatch-active.
  - When non-empty, implementations MUST use list ID matching for list-backed open cards instead of
    list-name matching. When empty, active list-name matching uses `active_states`.
- `required_labels` (list of strings)
  - OPTIONAL Trello label names required before a card can dispatch.
  - Default: `[]`
  - Matching ignores case and surrounding whitespace.
  - A blank configured label matches no Trello card.
- `in_progress_state` (string)
  - OPTIONAL Trello list name used as the visible pickup state.
  - When configured, implementations MAY move a dispatch-eligible card from an earlier active
    list/state into this list after revalidation and before starting the coding agent.
  - A card in this visible pickup state SHOULD represent work that is currently running. If the
    orchestrator has to wait for retry/backoff or cannot run the card because concurrency slots are
    full, it SHOULD move the card back to the previous configured active list when that target can be
    resolved.
  - When `active_list_ids` is empty, this value MUST also appear in `active_states`.
  - When resolving the pickup move destination, only open lists whose normalized names match this
    value are considered. If several open lists match and the card has to move, exactly one matching
    list ID in `active_list_ids` MUST identify the destination. Otherwise, dispatch preparation MUST
    fail with an operator-visible ambiguity error naming the configured list, without moving the
    card. Duplicate names MUST NOT stop a card that needs no pickup move.
  - The move is workflow-configured tracker behavior for Trello's visible board state; it does not
    change the coding agent's responsibility for later handoff comments and state transitions.
- `blocked_state` (string)
  - OPTIONAL Trello list name used as the blocked handoff list.
  - The orchestrator does not move cards to this list itself. Blocked handoff stays an
    agent/workflow responsibility through the scoped Trello tools from Section 5.3.7.
  - Setup commands and generated workflows use this value for the blocked handoff list, the
    Trello move allowlist, and generated prompt instructions.
  - The value participates in the tracker list-role validation in Section 6.3.
- `blocker_enforced_states` (list of strings)
  - Trello list names or normalized states where non-terminal blockers prevent dispatch.
  - Default: `Todo`, `Ready for Codex`
  - State names are normalized with `normalize_state_name` from Section 4.2.
- `terminal_states` (list of strings)
  - Trello list names or normalized special states considered terminal.
  - Default: `Done`, `Archived`, `ArchivedList`, `ArchivedBoard`, `Deleted`
- `terminal_list_ids` (list of strings)
  - OPTIONAL Trello list IDs considered terminal.
  - When non-empty, implementations MUST use list ID matching for list-backed open cards instead of
    list-name matching. When empty, terminal list-name matching uses `terminal_states`.
    `terminal_states` still applies to normalized special states such as
    `Archived`, `ArchivedList`, `ArchivedBoard`, and `Deleted`.
- `priority_labels` (map `label_name -> integer`)
  - Label names are normalized to lowercase for lookup.
  - Lower numbers are higher priority.
  - Default:
    - `p1: 1`
    - `p2: 2`
    - `p3: 3`
    - `p4: 4`
    - `priority: critical: 1`
    - `priority: high: 2`
    - `priority: medium: 3`
    - `priority: low: 4`
- `card_identifier_prefix` (string)
  - Used for default human card identifiers.
  - Default: `TRELLO`
- `request_timeout_ms` (integer)
  - Default: `30000`
  - Applies to Trello API requests.
- `max_api_retries` (integer)
  - Default: `3`
  - Applies to retryable Trello API transport errors and `429` rate-limit responses on read
    requests. Write requests are not retried automatically.
- `api_retry_base_delay_ms` (integer)
  - Default: `1000`
  - Base delay for retryable Trello API errors.

For both file-backed tracker secrets, this Java implementation MAY reject a reported size over
65,536 bytes before opening the file. It MUST read at most 65,537 bytes regardless of reported
size and return `secret_file_too_large` when the content exceeds 65,536 bytes, before stripping
trailing CR/LF characters. Accepted content MUST be decoded as strict UTF-8; malformed input or
an I/O failure returns `secret_file_read_error`. Both errors name the setting and path without
printing secret content. Opened streams MUST be closed on success and failure. Devices and pipes
are permitted under the same byte limit. This is a byte bound, not a read deadline: opening a
pipe with no writer or reading a stalled producer can still block. Operators SHOULD use regular
files or producers that supply the secret and reach EOF.

#### 5.3.2 `polling` (object)

Fields:

- `interval_ms` (integer)
  - Default: `30000` when a workflow omits the field, matching the upstream Symphony config-schema
    default.
  - Generated workflows (`new-board`, `import-board`) write `5000`, matching the upstream reference
    implementation's generated workflow, so default Trello card pickup stays responsive.
  - MUST be positive; configuration resolution rejects zero or negative values.
  - Changes SHOULD be re-applied at runtime and affect future tick scheduling without restart.
  - Is the shortest effective poll interval. Trello rate-limit pressure can lengthen the effective
    interval as described in Section 8.1.

#### 5.3.3 `workspace` (object)

Fields:

- `root` (path string, `$VAR`, or `${VAR}`)
  - Default: `<system-temp>/symphony_workspaces`
  - `~` is expanded.
  - A leading `$VAR` or `${VAR}` whose variable is unset or blank fails configuration, as described
    in Section 6.1.
  - Relative paths are resolved relative to the directory containing `WORKFLOW.md`.
  - The effective workspace root is normalized to an absolute path before use.

#### 5.3.4 `hooks` (object)

Fields:

- `after_create` (multiline shell script string, OPTIONAL)
  - Runs only when a workspace directory is newly created.
  - Failure aborts workspace creation.
- `before_run` (multiline shell script string, OPTIONAL)
  - Runs before each agent attempt after workspace preparation and before launching the coding
    agent.
  - Failure aborts the current attempt.
- `after_run` (multiline shell script string, OPTIONAL)
  - Runs after each agent attempt, success, failure, timeout, or cancellation, once the workspace
    exists.
  - Failure is logged but ignored.
- `before_remove` (multiline shell script string, OPTIONAL)
  - Runs before workspace deletion if the directory exists.
  - Failure is logged but ignored; cleanup still proceeds.
- `timeout_ms` (integer, OPTIONAL)
  - Default: `60000`
  - Applies to all workspace hooks.
  - Invalid values fail configuration validation.
  - Changes SHOULD be re-applied at runtime for future hook executions.

#### 5.3.5 `agent` (object)

Fields:

- `max_concurrent_agents` (integer)
  - Default: `1`
  - Changes SHOULD be re-applied at runtime and affect subsequent dispatch decisions.
- `max_turns` (positive integer)
  - Default: `20`
  - Limits the number of coding-agent turns within one worker session.
  - Invalid values fail configuration validation.
- `max_retry_backoff_ms` (integer)
  - Default: `300000` (5 minutes)
  - Changes SHOULD be re-applied at runtime and affect future retry scheduling.
- `max_concurrent_agents_by_state` (map `state_name -> positive integer`)
  - Default: empty map.
  - State keys are normalized with `normalize_state_name` from Section 4.2 for lookup.
  - Invalid entries, non-positive or non-numeric, are ignored.

#### 5.3.6 `codex` (object)

Fields:

For Codex-owned config values such as `approval_policy`, `thread_sandbox`, and
`turn_sandbox_policy`, supported values are defined by the targeted Codex app-server version.
Implementors SHOULD use the installed Codex schema when interpreting these values. The Java
implementation translates supported sandbox settings into the protected named profile described
below and refuses unsupported restricted policies. It does not pass legacy sandbox overrides
alongside that profile. The Java implementation maps `codex.model` to the app-server
`model` field and `codex.reasoning_effort` to the app-server turn `effort` field. To inspect the
installed Codex schema, run
`codex app-server generate-json-schema --out <dir>` and inspect the generated definitions. The
generated schema is version-specific to the installed Codex binary. Implementations MAY validate
other pass-through Codex fields locally if they want stricter startup checks.

The Java setup flow additionally uses `model/list` as the capability source for reasoning-effort
selection. For the selected catalog model, it reads the exact ordered non-blank
`supportedReasoningEfforts[].reasoningEffort` values and their non-blank `description` values. When
that list is non-empty, guided setup MUST display every value in catalog order, MUST display each
advertised description, MUST identify the model's `defaultReasoningEffort` when it is non-blank, and
MUST identify the effective current setup or workflow value when it is advertised. Every newly typed
or option-provided effort MUST match the advertised values; a rejection MUST identify the accepted
values. Setup MUST NOT replace or supplement the catalog with a hand-maintained effort list or label
table. When no effort list is advertised for the selected model, guided setup MUST say so and setup
MUST accept a non-blank pass-through value rather than guess what that Codex version supports.
Discovery MUST retain capability metadata for hidden model entries so an explicitly selected or
preserved model uses its own catalog choices, but default-model selection MUST ignore hidden entries.
`setup-local --dry-run` MUST NOT launch Codex solely to discover this catalog. When no catalog is
already available without side effects, dry-run MAY defer catalog-dependent validation; the real
setup run MUST complete that validation before changing Trello or writing workflow files.

For a new workflow without an explicit or preserved model, catalog-derived model selection MUST use
this precedence: the exact non-hidden `gpt-5.6-terra` entry when it has a usable model id, the first
non-hidden usable entry marked `isDefault`, then the first non-hidden usable entry in catalog order.
The Java setup flow MUST NOT treat `gpt-5.6-sol` as a special fallback when Terra is unavailable.
An explicit setup model, a model newly chosen or typed during guided setup, or a preserved existing
workflow model MUST take precedence over this catalog-derived recommendation. When no such model takes
precedence and supported discovery returns an empty catalog or no visible usable model id, model
selection MUST use the deterministic compatibility fallback `gpt-5.5`.

Reasoning-effort selection MUST apply this precedence: an explicit setup effort; a preserved existing
workflow effort or intentionally preserved workflow omission; `medium` when model selection used the
deterministic supported-empty or unusable catalog fallback; the exact selected model's non-blank
`defaultReasoningEffort`; then omission when supported discovery has no exact recommendation.
Unsupported discovery follows its separate compatibility rules below. Except when the deterministic
supported-empty or unusable catalog fallback model was selected, a successful catalog response MUST
NOT reuse another model's recommendation when the selected model is absent or its
`defaultReasoningEffort` is blank. In that case, guided setup MUST use an unbracketed
`Reasoning effort:` prompt and accepting the prompt MUST omit `reasoning_effort` from the generated
workflow. An explicit effort replaces the fallback model's `medium` effort without replacing its
`gpt-5.5` model.

The Java setup flow writes the selected `model` into generated workflows and writes
`reasoning_effort` only when the precedence above resolves a value. It queries the installed Codex
CLI with the app-server `model/list` method and uses the exact selected model's recommendation when
one is present. Guided setup prompts for the model and reasoning effort and accepts a recommendation
when the operator presses Enter.

When `--codex-model` is omitted and supported discovery lists at least one non-hidden entry with a
usable model id, guided setup MUST offer a numbered model picker. The picker MUST list every such
entry once, in catalog order, keeping the first usable entry when a model id repeats across the
response or its pages. Setup MUST read the display name, default marker, and reasoning metadata of a
repeated model id from that same first usable entry. An entry whose model id or reasoning metadata
contains control characters is not usable: setup MUST skip that entry and keep using the rest of the
catalog. A model id containing a Unicode line or paragraph separator is also unusable, including
before trimming. A display name that contains control characters or either Unicode separator MUST
be dropped while its entry stays usable. The picker MUST identify the catalog-derived recommendation,
MUST preselect the effective current model so that Enter keeps it, and MUST identify a preserved
workflow model that is not the recommendation as current. A preserved workflow model that the picker does not list MUST appear as
its own choice, and a workflow that omits the model MUST offer a choice that keeps the omission. The
picker MUST end with an explicit other-model choice that accepts any non-blank single-line model id,
and the prompt MUST also accept such a model id typed directly. Choosing the current model MUST
count as keeping it. Choosing a different model MUST resolve reasoning effort as a newly selected
model under the precedence above. The picker MAY shorten Codex display names to keep lines short but
MUST show model ids in full. When discovery is unsupported or lists no non-hidden usable entry,
guided setup MUST keep the free-text model prompt instead of showing an empty picker. Non-interactive
setup and `--codex-model` MUST NOT show the picker. Non-interactive setup follows the same
resolution unless explicit setup options provide different values. Existing workflow values remain the source of truth for a
Trello board and take precedence over discovered defaults during workflow regeneration. The selected
catalog model MAY omit `defaultReasoningEffort`; setup MUST NOT supply a model-specific effort from a
hard-coded Terra or Sol default. As the explicit supported-empty or unusable catalog exception, an
empty list or a list without a visible usable model id MUST produce the deterministic compatibility
fallback model `gpt-5.5` when catalog-derived model selection applies, and MUST pair it with `medium`
when no explicit or preserved reasoning effort or omission takes precedence. If the installed
app-server cannot answer the model-list request, setup omits the first-class fields when neither a
model nor a reasoning effort was explicitly requested so the generated workflow remains compatible
with Codex versions that do not expose them. An explicit model request on that unsupported-discovery
path uses `medium` as a compatibility fallback unless an explicit or preserved effort has higher
precedence.

- `command` (string shell command)
  - Default: `codex app-server`
  - The runtime launches this command in the workspace directory.
  - On POSIX systems, `bash -c <codex.command>` is a conforming default. A login shell is not,
    because profile files could export credential variables removed from the child environment.
  - Non-POSIX process launch behavior is implementation-defined.
  - The launched process MUST speak a compatible app-server protocol.
- `model` (string, OPTIONAL)
  - Default: implementation-defined.
  - When configured and supported by the targeted app-server schema, pass it through as the app-server
    `model` field.
- `reasoning_effort` (string, OPTIONAL)
  - Default: implementation-defined.
  - When configured and supported by the targeted app-server schema, pass it through as the app-server
    reasoning effort field. The Java implementation uses the turn `effort` request field.
  - The Java runtime treats configured workflow values as pass-through settings. Catalog validation
    applies only while setup selects a new value.
- `approval_policy` (Codex `AskForApproval` value)
  - Default: implementation-defined.
- `thread_sandbox` (Codex `SandboxMode` value)
  - Default: implementation-defined.
- `turn_sandbox_policy` (Codex `SandboxPolicy` value)
  - Default: implementation-defined.
- `additional_writable_roots` (list of path strings, OPTIONAL Java implementation extension)
  - Additional files or folders to merge into a Codex `workspaceWrite` turn sandbox policy.
  - Relative paths resolve relative to the source workflow directory for managed imports.
  - When no `turn_sandbox_policy` is configured, the Java implementation builds a `workspaceWrite`
    policy containing these roots. When a `workspaceWrite` policy is configured, the roots are
    merged into its writable roots. When `dangerFullAccess` is configured or forced, the roots are
    ignored. Any other configured policy type fails configuration with a sandbox policy conflict
    error.
  - Additional writable roots can grant source-file access to a selected local checkout, but they do
    not by themselves guarantee direct Git commits. Direct checkout commits require deployment
    filesystem policy that also permits Git metadata writes for that checkout.
  - The Java implementation also supports the `SYMPHONY_CODEX_ADDITIONAL_WRITABLE_ROOTS`
    environment value for deployment-managed allowed host paths.
- `turn_timeout_ms` (integer)
  - Default: `3600000` (1 hour)
  - The longest time a running turn may go without app-server output. Every line the app-server
    writes while the turn runs, on stdout or stderr, resets the interval, so it is not a cap on the
    total turn runtime. A turn that keeps streaming updates runs until it completes, fails, or the
    orchestrator stops it. This matches upstream Symphony.
  - A cap on the total turn runtime is not defined. A later version MAY add one as a separate
    optional key that is off by default, which would not change the behavior of existing workflows.
- `read_timeout_ms` (integer)
  - Default: `5000`
- `stall_timeout_ms` (integer)
  - Default: `300000` (5 minutes)
  - If `<= 0`, stall detection is disabled.

#### 5.3.7 `trello_tools` (object, OPTIONAL extension)

This top-level key configures scoped Trello client-side tools such as `trello_rest` when an
implementation ships them.

Fields:

- `enabled` (boolean)
  - Default: `false`
  - Enables the scoped Trello tool surface when implemented.
- `allow_writes` (boolean)
  - Default: `false`
  - When false, all write-capable Trello tool operations MUST fail with a structured tool error.
- `allowed_move_list_ids` (list of strings)
  - Default: empty list.
  - When non-empty, the tool MAY move the current card only to these Trello list IDs.
- `allowed_move_list_names` (list of strings)
  - Default: empty list.
  - Used only when `allowed_move_list_ids` is empty.
  - Implementations SHOULD prefer IDs over names because list names are mutable.
  - Name-based moves MUST fail closed when the requested destination name matches multiple open
    board lists. Implementations MUST NOT choose one of the duplicate lists implicitly.
- `allow_comments` (boolean)
  - Default: true when `allow_writes == true`, otherwise false.
- `allow_checklists` (boolean)
  - Default: true when `allow_writes == true`, otherwise false.
- `allow_url_attachments` (boolean)
  - Default: true when `allow_writes == true`, otherwise false.
- `allow_destructive_operations` (boolean)
  - Default: `false`
  - Destructive operations include deleting cards, deleting comments, deleting checklists, deleting
    attachments, deleting labels, deleting tokens, and equivalent operations.
- `assume_write_scope` (boolean)
  - Default: `false`
  - Lets an operator assert that the configured Trello token has write permission when startup cannot
    verify write capability without side effects.
- `follow_up_cards` (object, OPTIONAL Java implementation extension)
  - Configures `trello_create_follow_up_card` from Section 11.7. All fields are optional.
  - `enabled` (boolean): default `false`. When false, the tool MUST NOT be advertised and a direct
    invocation MUST fail with a structured disabled-tool error.
  - `list_name` (string): default `Inbox`. Destination list for new follow-up cards. MUST NOT be
    blank.
  - `list_id` (string): default unset. When set, it selects the destination list instead of
    `list_name`.
  - `label` (string): default `follow-up`. Label added to every follow-up card. An empty string
    disables it.
  - `relationship_labels` (map `relationship -> label name`): default `{}`. Keys MUST be one of
    `related`, `follow_up_waits_for_current`, or `current_waits_for_follow_up`; other keys are a
    configuration error. A blank value adds no label.
  - `move_current_card_to_blocked` (boolean): default `false`. Moves the current card to
    `tracker.blocked_state` when it must wait for the new follow-up card.
  - `max_cards_per_source_card` (positive integer): default `3`.
  - `max_cards_per_hour` (positive integer): default `10`.

Move operations MUST be disabled unless at least one move allowlist is configured or the
implementation documents an equivalent local policy with the same board-local restriction.

### 5.4 Prompt Template Contract

The Markdown body of `WORKFLOW.md` is the per-card prompt template.

Rendering requirements:

- Use a strict template engine. Liquid-compatible semantics are sufficient.
- Unknown variables MUST fail rendering.
- Unknown filters MUST fail rendering.

Template input variables:

- `card` (object)
  - Includes all normalized card fields, including labels and blockers.
- `issue` (object)
  - REQUIRED compatibility alias for `card`.
  - It MUST point to the same normalized card data as `card`.
  - This preserves compatibility with prompts originally written for issue trackers.
- `attempt` (integer or null)
  - `null`/absent on first attempt.
  - Integer on retry or continuation run.
- `pull_request_handoff` (object, Java implementation extension)
  - The pull request handoff mode resolved for this run from the `github` workflow settings and the
    card labels. Section 19.6 defines its fields.

Fallback prompt behavior:

- If the workflow prompt body is empty, the runtime MAY use a minimal default prompt
  (`You are working on a Trello card.`).
- Workflow file read/parse failures are configuration/validation errors and SHOULD NOT silently fall
  back to a prompt.

### 5.5 Workflow Validation and Error Surface

Error classes:

- `missing_workflow_file`
- `workflow_parse_error`
- `workflow_front_matter_not_a_map`
- `template_parse_error` (during prompt rendering)
- `template_render_error` (unknown variable/filter, invalid interpolation)

Dispatch gating behavior:

- Workflow file read/YAML errors block new dispatches until fixed.
- Template errors fail only the affected run attempt.

### 5.6 Trello Board Setup Command Extension (OPTIONAL)

Implementations MAY provide setup commands that create Trello boards, inspect existing Trello boards,
and write starter `WORKFLOW.md` files. These commands are onboarding helpers, not a runtime
conformance requirement.

If implemented, setup commands SHOULD:

- use the same Trello credential resolution contract as runtime config, including `.env` when the
  implementation supports it
- avoid printing Trello API keys or tokens
- reject an empty or whitespace-only `--key` or `--token` with `setup_invalid_arguments` before any
  prompt, file change, or Trello request, name the empty option, and never fall back to another
  credential source for it
- create or import only Trello Free-plan-compatible boards and lists
- write workflow files that satisfy this specification's runtime schema
- refuse to overwrite an existing workflow file unless the operator explicitly asks for overwrite,
  or select a predictable alternate workflow file when that behavior is documented
- keep `agent.max_concurrent_agents` at `1` unless the operator explicitly configures a higher
  per-board value, and explain that higher values run multiple Codex agents and their commands for
  the same board concurrently
- preserve an existing workflow's `agent.max_concurrent_agents` value when regenerating the
  workflow unless the operator explicitly changes it
- keep every front-matter comment and every line that holds no changed setting when editing an
  existing workflow, including the comments inside a `trello_tools` section kept on regeneration;
  read the edited front matter again and write it only when it holds exactly the intended settings;
  otherwise fail with `setup_workflow_invalid` and leave the file unchanged
- emit enough output for the operator to know which board and workflow file were created or imported
- escape names, URLs, identifiers, and error text that come from Trello in output and failure
  messages, so they cannot add lines or terminal control sequences, and show names in quotes

This Java implementation provides:

- `setup-local`: guided local onboarding
- `setup-local check`: local prerequisite, credential, workflow, manifest, and worker health checks
- `setup-local repair-port --board NAME`: board-specific local HTTP port repair
- `setup-local configure-github`: in-place GitHub workflow upgrade for connected boards
- `list-workspaces`: prints Workspaces accessible to the configured Trello token
- `new-board`: creates the recommended Trello board and starter workflow
- `import-board`: writes a starter workflow for an existing board
- `start [--board NAME | --workflow PATH]`: starts managed local workers; without a selector, starts
  all connected workers. `--env PATH` requires `--board` or `--workflow` because one dotenv file
  cannot safely imply every connected Trello board's credentials. After the selected workers are
  started, it starts the card helper. When only the helper fails, `start` MUST leave the workers
  running, MUST say that they run, MUST name `card-helper start` as the next step, and MUST exit with
  status 3 and `setup_card_helper_start_failed`. A worker failure exits with status 2.
- `card-helper start|stop|status|profile`: trusted administration of the independent card helper.
  `profile [--agent-workspace PATH]` prints the external agent's named Codex permission profile for
  the selected installation. The workspace defaults to the trusted terminal's current directory.
  The profile MUST grant writes only to that fixed workspace and the selected helper's request
  queue, preserving read-only workspace metadata. Runtime workspace additions MUST NOT widen
  those grants. Profile generation MUST reject overlap between the chosen workspace and the shared
  request-storage parent, including canonical aliases, so another manifest's queue remains unwritable.
- `disconnect [--board NAME | --workflow PATH]`: stops the selected worker and removes its connection.
  A stop failure MUST preserve the connection. Existing credentials, workflows and Trello data remain.
- `stop [--board NAME | --workflow PATH]`: stops one managed local worker, or all connected workers
  when no selector is provided
- `status [--board NAME | --workflow PATH]`: reports the current runtime state of every selected
  workflow through the existing loopback `/api/v1/local-status` identity probe and managed PID
  ownership checks. A responding endpoint counts as the expected worker only when its workflow and
  board identity match. Each selected workflow MUST be evaluated and printed independently, and the
  command MUST remain read-only. An unexpected failure while collecting one workflow's local status
  evidence MUST produce the sanitized row `invalid "<board>" local status evidence
  (setup_status_evidence_unavailable)` without suppressing later selected workflows. It MUST NOT
  query systemd, launchd, Windows Task Scheduler, or any other platform service manager, and MUST
  NOT report whether autostart is installed, enabled, active, or expected after login or reboot. A
  responding local worker does not prove that every downstream Trello, GitHub, Codex, or network
  operation is succeeding. Installer-managed autostart remains a setup and deployment concern.
- `logs [--board NAME | --workflow PATH] [--follow]`: prints or follows managed local worker logs.
  When the state home holds no log file for the selected workflow, the command MUST fail with
  `setup_logs_missing`, name the state home it searched, and print the shell-correct `start` command
  for that workflow with the same config directory and state home
- `migrate-workflows [--board NAME | --workflow PATH] [--dry-run] [--non-interactive]
  [--from-version VERSION] [--mark-migrated]`: checks generated workflow bodies after an update or
  a supported downgrade as defined in Section 19.4.1
- `diagnostics [--board NAME | --workflow PATH] [--output PATH] [--json] [--deep]
  [--show-private-context [--lookup TOKEN]]`:
  prints sanitized issue-report diagnostics from local setup, connected-board metadata, workflow
  summaries, loopback health probes, and recent managed-worker logs. `--deep` adds deeper
  public-safe troubleshooting checks, including Codex and GitHub auth-status probes, and may include
  more public-safe probes later. `--board` and `--workflow` are
  mutually exclusive. If more than one connected board has the same name, use a board id or short
  link with `--board` to avoid ambiguity. `--show-private-context` prints private diagnostics
  context, including Trello board identifiers, board URLs, and local paths. It exists so operators
  can map public-safe diagnostics rows back to local boards, workflows, env files, workspace roots,
  state directories, worker logs, managed PID/state files, and file-backed secret paths when a
  maintainer asks for clarification. It MUST NOT print the secret values stored in those files.
  `--lookup TOKEN` filters private context to one public diagnostics token, such as a 12-hex value
  shown in a `board_hash` or `key_hash` row, or a `<path:...>` token. It also accepts the escaped
  `\<path:...>` form that the Markdown report text contains. It is valid only with
  `--show-private-context`. That output is for local troubleshooting only and MUST NOT be pasted into
  public issue reports.
- `tutorial [--offer] [--github | --no-github] [--no-cleanup] [--workspace-id ID]`: optional guided tutorial on
  a temporary Trello board, as defined in Section 19.4
- `telemetry status|preview|privacy|enable|disable [--yes]|debug|erase|erase-status`: shows,
  previews, or changes the optional installation usage reporting defined in Section 19.9.
  `preview`, `status`, and `privacy` are read-only; `disable` reviews the exact report body in an
  interactive terminal before changing the stored preference. `erase` persistently disables
  reporting and requests deletion of the installation's analytics; `erase-status` checks or retries
  a pending deletion. Section 19.9 defines both.

`start --workflow PATH` MUST validate and copy an external workflow into the active config directory,
register its canonical board, and then start the managed copy. The first import of a source MUST print
the path of the managed copy and say that later edits of the source need another start. Relative credential and workspace
paths retain their source-directory meaning. The original path remains a selector alias. Starting
that original path again imports a fresh snapshot; starting the managed path does not reread the
original. Starting a workflow file that already lies in the config directory, such as a managed
snapshot whose connection was removed, registers that file in place without creating another
numbered snapshot; its relative credential and workspace paths then resolve against the config
directory because the registration has no external source. A worker launch failure leaves the connection available for repair. Replacement MUST
stop the previous worker before publishing its replacement. Connection and policy changes MUST
serialize with accepted card operations and worker startup. A concurrent start MUST NOT launch the
stopped connection before its replacement is published. Retargeting an external source to an
unconnected board MUST stop and remove the source's previous registration. When a start imports a
different workflow file for a connected board, it MUST keep a copy of the replaced workflow with
different content in the config directory and MUST print the path of that copy.

For worker lifecycle, card operations and selected diagnostics, workflow selection MUST resolve
registered metadata except for this explicit start import. Trusted `migrate-workflows --workflow`
retains its documented ability to repair an unconnected file before it is imported. Unconnected
selectors fail with `setup_worker_board_not_found` and a trusted-start instruction. `stop`, `status`,
`logs`, `disconnect` and selected diagnostics MUST remain usable when the registered workflow or
credentials are missing or malformed. Relative workflow selectors resolve from the current working
directory. Workers MUST execute the managed path and reject a changed `tracker.board_id` that no
longer identifies their registered board, including on reload.

Restricted workers MUST select the same protected named Codex permission profile on thread and turn
requests and MUST NOT combine it with legacy sandbox overrides. The profile MUST deny the config
directory, runtime state, and the source workflow, dotenv sources and resolved credential files of
every board in the manifest, including canonical aliases, so one board's session cannot read another
board's secrets. It MUST keep the installation read-only and refuse workspace grants nested in
protected paths. A link on the way to a protected path MUST NOT prevent a session from starting on a
supported platform and MUST NOT make the protected file readable. When that link is in a directory the
agent can write, or has no usable target, the session MUST fail with `codex_permissions_unavailable`
before Codex starts a thread. Child environments MUST remove every connected board's credential source variables,
every variable whose value contains a connected board's resolved key or token, and shell startup
injection variables. A key or token shorter than 8 characters or blank MUST NOT remove a variable by
its value, because such text occurs in unrelated variables. A worker MUST use another board's key and
token only to find those variables and MUST NOT keep, log or persist the values. The Codex launch
MUST use a non-login shell so profile files cannot export removed variables again. A worker MUST resolve every connected board's credential sources at start and again before
it starts agent sessions, so a board connected after the worker started is denied to later sessions
without a restart, and a rotated key or token of the worker's own board is recognized before a workflow
reload. When only the worker's own credential sources cannot be resolved again, the worker MUST log it
and keep the sources of its last valid configuration. The sessions one poll tick starts share one resolution; a retry or usage-limit
probe that starts a session between ticks resolves the sources itself. When another connected board
cannot be resolved, the worker MUST fail at start and MUST NOT start new sessions until a later tick,
retry or probe resolves it; sessions already running keep the profile they started with, and an
ordinary workflow reload failure keeps the last valid configuration. A blocked retry MUST stay queued
with its attempt number and that attempt's backoff. Each hook run MUST remove the credential source
variables and value copies of every board connected when the hook runs, `before_remove` included. A
board or manifest that cannot be resolved at that point MUST be logged and MUST NOT stop the hook or
workspace cleanup; the variables known from the hook's configuration are still removed. The failure MUST name the unresolvable board and
its workflow path, and the worker MUST log it at most once per poll tick; the operator repairs or
disconnects that board from a trusted terminal. Explicit `danger-full-access` remains
supported and permits credential reads and configuration writes. Hooks and custom launcher programs
remain operator-trusted code; a custom launcher's dependencies outside the installation require
operator protection. Named-profile support and acknowledgement are required before a restricted turn.

During guided `setup-local` board creation or import, when `--max-agents` is omitted, the Java
implementation prompts for the per-board concurrency value before writing the workflow. A blank
answer MUST keep the current value. The prompt MUST explain local resource and parallel command risk,
and MUST mention prerequisite checklist items for dependent Trello cards before those cards are moved
into an active list.

During guided `setup-local` board creation or import, setup MUST ask exactly one optional repository
clone URL question, `If this board is for one Git repository, enter its clone URL; press Enter for a general-purpose board:`. A blank answer MUST
keep both generated repository defaults null and retain the
repository-general behavior. A supplied answer MUST populate `repository.default_url`. The regular
`setup-local`, direct `new-board`, and direct `import-board` paths MUST also accept
`--repository-url URL`; lifecycle-only `check`, `repair-port`, and `configure-github` paths MUST
reject that option. Accepted values use this section's `repository.default_url` transport and
credential rules. Validation MUST be local-only and MUST happen before Codex login or model-catalog
resolution, GitHub auth or installation, Trello reads or writes, credential persistence, and workflow
writes. `setup-local --dry-run` MUST NOT prompt for the value. Setup output MUST NOT echo the URL and
MUST point to the normalized generated workflow path where `repository.default_url` can be edited
later.

The installed Bash and PowerShell wrappers dispatch `--help`, `-h`, `--version`, `setup-local`,
`new-board`, `import-board`, `list-workspaces`, `start`, `stop`, `status`, `logs`, `diagnostics`,
`migrate-workflows`, `tutorial`, `telemetry`, and unknown commands to this Java command boundary. The wrappers bootstrap paths, classpath, managed
Codex/npm paths, dotenv defaults, config/workspace/state locations, and caller directory context;
Java owns managed worker process selection, PID/log files, health checks, start/stop/status/logs,
diagnostics behavior, and usage errors. Unknown commands MUST fail through Java command usage
handling instead of being treated as workflow paths.

The diagnostics report and the setup-failure report are GitHub-flavored Markdown. Outside code
spans and fenced code blocks, they MUST write each `<` as `\<`, so a Markdown renderer such as a
GitHub issue shows redaction markers like `<redacted>` and `<path:...>` instead of dropping them as
HTML tags or autolinks. Runs of backslashes immediately before a marker MUST remain visible in
full. Code-span recognition MUST respect escaped opening backticks and matching backtick-run
lengths. Code spans and fenced blocks keep their bytes.

The diagnostics command MUST be safe for public issue reports by default. It MUST redact Trello API
keys and tokens, Codex auth files or session data, GitHub tokens, private Trello board/card URLs,
Trello board names, the list and label names that its own messages contain, account names, private
host paths, deployment-specific paths, and environment values that look like secrets. It SHOULD
include setup/onboarding choices when available, such as new or existing Trello board path, GitHub
integration, additional writable path count, `dangerFullAccess`, install/run context, workflow and
state summaries, local loopback health, and recent sanitized logs. It MUST NOT call Trello, GitHub,
or Codex network APIs by default. `--deep` is explicit because it may run Codex and GitHub
auth-status commands. `--deep` output MUST remain public-safe unless combined with
`--show-private-context`.

`diagnostics --show-private-context` is an explicit exception to the public-safe diagnostics contract.
It MUST NOT print credential values or log contents, but it MAY print private Trello board
identifiers and local paths because its purpose is to help the local operator translate public-safe
tokens into the real local board, workflow, env file, workspace, state directory, worker log names,
and file-backed secret paths. It MUST NOT print the secret values stored in those files.
`--lookup TOKEN` MUST resolve only recognized public diagnostics tokens in that private context.
The private context SHOULD also map path tokens from the tool version lines of the public report, so
`--lookup TOKEN` resolves them, without running auth-status probes.
When a path under a known local directory, such as the home, config, state, or workspace directory,
is followed by a structured `key=value` log field, its `<path:...>` token SHOULD stop before that
field. Without an explicit boundary, the whole match MUST stay in one token so no fragment of a
private path is shown. Filesystem existence does not establish a boundary.
Paths outside those directories, including UNC paths and file URLs, MUST keep ambiguous unquoted trailing text hidden. Filesystem
existence and the presence of separators in later words MUST NOT decide which path fragments are
public. A quote character directly before an absolute path, whether it is `"`, `'`, or a backtick,
delimits the path up to the next occurrence of the same character. Any other quote character inside
MUST stay in the token. Without such an opening quote, a quote character MUST NOT end an outside-root
path, and one between two letters or digits, as in `O'Neil`, MUST NOT end a known-root path.
Structured log-field boundaries apply only to known-root paths. The complete Podman shim notice,
`Emulate Docker CLI using podman. Create PATH to quiet msg.`, provides a recognized boundary:
its token MUST map to PATH alone and its fixed trailing text MUST stay visible. Other unquoted
formats retain ambiguous surrounding text inside the token rather than guessing a path boundary.
When the path behind a token is no longer in the current private context, for example because the
file was moved or deleted after the report, `--lookup TOKEN` MUST report `not_found` and MUST NOT map
the token to a different path.
Malformed lookup tokens MUST be rejected without searching arbitrary private strings. Ambiguous token
collisions MUST be reported instead of choosing a value silently. The command output MUST warn that
it is local-only and not for public issue reports.

Setup and lifecycle commands that hide a local object such as a workflow file, worker log, managed
PID/state file, or file-backed secret path SHOULD include the same public-safe token and a
`diagnostics --show-private-context --lookup` hint so operators can resolve only that object locally.
The printed hint MUST resolve as printed, without a `--board` or `--workflow` selector, in a
`diagnostics` run with the same config directory and state home as the failed command. `start`
therefore records the workflow file it was asked to start in the state home, next to the managed
PID and log files, under the per-workflow process lock, once the path checks have passed and before
it resolves the workflow configuration. The record keeps the effective workflow path used for configuration
resolution, preserving symbolic links in that spelling, because the printed tokens use it too. A `diagnostics` run without a selector
maps the recorded workflow files that still exist, and their file-backed secret paths, in its
private context; a state home it cannot list contributes nothing. A start that imports a workflow
from outside the config directory MUST write the record for that workflow before the import, also
when `--board` selected it, and MUST release the process lock before it waits for the
connected-board manifest lock. A stop that this import causes MUST keep that record. The record also
names the env file that the start read. Diagnostics MUST expand a `file:$NAME/...` secret path with the rules of startup:
the process environment first, then the env file. It MUST use the env file of the connected board and
the recorded one, or the default env file when the workflow has neither, so a token that a start with
`--env` printed resolves too. To map these paths, it MUST read each env file once, as
startup does. A path variable that is unset, or an expanded path that contains a
Trello credential value from the environment, an env file, or the workflow itself, MUST NOT produce a
mapping, also when another source overrides that credential. Diagnostics MUST ignore a record that is
malformed or that names a workflow its file name does not belong to. It MUST map secret paths for any
`tracker.kind`, because startup reads secret files before it checks the kind. A run with a selector maps only
the selected workflows. Private mappings preserve distinct symlink spellings even when the public
report already includes the real path. Stored path whitespace is part of the filename. `stop`
removes the record together with the PID file, and for a managed copy also the record of the source
it was imported from. Without connected boards, selector-less `stop` also
cleans up record-only attempts under their process locks. Failed stops and unresolved worker
ownership preserve the record.
[ADR 0154](docs/adr/0154-record-start-attempts-in-the-state-home.md) records the decision.

When a Java setup or lifecycle command turns an I/O or transport failure into a setup failure or a
warning, the message SHOULD keep its actionable text and append a cause summary in the form
`(<ExceptionType>: <detail>)`, or `(<ExceptionType>)` when no detail remains, followed by
`, caused by <RootType>` and its detail inside the parentheses when the failure wraps a different
root cause. The summary MUST NOT repeat the file paths that a file-system exception message embeds,
and MUST NOT include parser messages, which can quote file content. When an I/O failure reaches the
command boundary without a wrapping setup failure, the printed failure message SHOULD be that cause
summary. Setup failure troubleshooting reports MUST apply the public-safe redaction rules above to
the whole message, cause summary included.

When an unexpected setup or lifecycle failure writes a sanitized troubleshooting report in an
interactive terminal, the Java implementation MAY offer follow-up steps (Java implementation
extension). Expected user-correctable failures MUST NOT offer them. Commands run with
`--non-interactive`, without an attached console, or inside a Codex investigation (the
`SYMPHONY_TRELLO_CODEX_INVESTIGATION` environment variable is set) MUST NOT start Codex. When Codex
CLI is on `PATH` and `codex login status` succeeds, the command MAY ask whether Codex should
investigate the failure locally before offering a GitHub issue. The question MUST default to no and
MUST say what Codex receives. Codex MUST NOT start without an explicit yes. The prompt Symphony
sends MUST contain only fixed instructions, the version, the command name, how the command was
started, the error code, the sanitized report, and the report location with the state directory
replaced by its diagnostics token; it MUST NOT contain raw local paths, Trello names or identifiers,
account names, or credential values. Codex runs locally and sees its own working directory and
writable roots, which are the Symphony config directory and, for a source install, the source
checkout. After consent, Symphony MUST create a missing config directory before starting Codex.
If creation fails, it MUST keep the existing issue offer without substituting another writable
directory. Symphony MUST NOT commit, push, open pull requests, or post issues on Codex's behalf.
Every text Codex returns MUST pass through the troubleshooting-report sanitizer before it is printed
or added to an issue draft. When Codex reports a local configuration problem, the command MUST show
the next step and MUST still name an action when Codex gives no next step. When GitHub CLI is
signed in, the command MUST then ask `Post a GitHub issue anyway? [y/N]`, defaulting to no; an
accepted draft MUST include the sanitized finding. The Codex investigation offer MUST NOT depend
on GitHub CLI authentication. When Codex classifies the cause as a Symphony for Trello bug, reports changed files, and every
reported validation passed, the command MAY offer an issue that describes the failure and the local
fix. When Codex is unavailable, is declined, times out, exits non-zero, or returns no usable answer,
the command MUST fall back to the existing GitHub issue offer. Posting an issue MUST always need a
separate confirmation after the full draft is shown.

Public-safe diagnostics tokens SHOULD be stable for a local installation and SHOULD be generated from
private values with a local random diagnostics key using a keyed hash such as `HmacSHA3-256`. The
local diagnostics key MUST NOT be printed in diagnostics output, private-context output, logs, issue
reports, or generated workflow files. When persisted on a POSIX file system, the key file SHOULD be
created with owner-only permissions.

The Java command-line boundary uses a typed parser. Command classes parse arguments, validate command
shape, map inputs to request objects, delegate to setup services, and return exit codes. Trello,
Codex, GitHub, workflow generation, health-check, port-repair, and onboarding decisions remain in
the setup services instead of command parser classes.

When a setup command accepts `--server-port`, the value MUST be a concrete TCP port from 1024
through 65535. Omit the option to let setup choose the first available managed status port.

When `new-board` is used without an explicit Workspace and the token can access exactly one Trello
Workspace, the Java implementation uses that Workspace automatically. If the token can access
multiple Workspaces, setup fails with an operator-visible message that lists the available choices
and asks for `--workspace-id`.

The recommended board created by `new-board` uses these lists, in order:

1. `Inbox`
2. `Ready for Codex`
3. `In Progress`
4. `Blocked`
5. `Human Review`
6. `Merging`
7. `Done`

The generated workflow treats `Ready for Codex`, `In Progress`, and `Merging` as active lists,
`Done` as terminal, `In Progress` as the visible pickup list, `Blocked` as the blocked handoff list,
`Human Review` as the review handoff list, and `Merging` as the human approval list for merging.
When guided `setup-local` creates a local board with `--no-in-progress`, it MUST omit the `In
Progress` list, omit `tracker.in_progress_state`, and leave picked-up cards in the active list until
the agent moves them to review or blocked. Direct `new-board` keeps the recommended list set above.
Before applying repository-source blockers, the generated workflow tells Codex to classify whether
the card needs no repository context, only repository identity, or a repository checkout.
At the agent boundary, Symphony MUST append a final runtime repository-source context after the
persisted workflow prompt. That context MUST be authoritative for repository-source selection, task
classification, and source blocker decisions, and MUST explicitly supersede conflicting earlier
workflow guidance. When runtime selection reports no source, the context MUST tell Codex to ignore
any earlier unconditional missing-source blocker and classify the current task before deciding
whether the missing source is a blocker. This preserves upgrade behavior for workflow files created
before repository-need classification without requiring regeneration or migration.
Repository-independent work without repository-relative references MUST be allowed to run without a
selected source. A fully qualified GitHub issue or pull request URL MUST remain its own direct
external action target and MUST NOT require a clone when the card asks only for an API action. A
repository-relative reference requires repository identity. One unambiguous identity in ordinary
card context—such as a full repository, issue, pull-request, or file URL; `owner/repository`; or
equivalent clear context—MUST be sufficient without a special source label. When repository files
are required, the agent MUST derive the normal credential-free clone URL from that identity and
prepare a writable per-card checkout. A selected remote URL also supplies identity without requiring
a checkout. A selected local path or `file://` source MAY supply identity
only when read-only inspection finds exactly one explicit, unambiguous compatible remote. Otherwise,
the agent MUST block and request a fully qualified repository URL together with the issue or pull
request number. It MUST NOT derive identity from the local path, directory name, or branch.
Repository-changing work requires an unambiguous usable repository identity and checkout. The
generated workflow tells Codex to select repository context in this order: an explicit Trello card
repository URL or local checkout path, one unambiguous repository identity in ordinary card task
context, workflow `repository.default_url`, workflow `repository.default_path`, and finally no
repository.
Explicit Trello card sources use a labelled line such as `Repository URL: <url>`,
`Repository path: <path>`, `Local checkout: <path>`, or `Repository: <url-or-path>` in the title,
description, or a Trello comment. Ordinary unlabelled web links are not explicit source declarations,
but clear task context can still supply repository identity.
Each source declaration is read from one logical line. If multiple declarations are present, they
MUST all name the same source. URL labels and `repository.default_url` accept credential-free
HTTP(S), username-only `ssh://`, SCP-style SSH, and `file://` URLs. Path and checkout labels accept
local checkout paths. Generic `Repository:` labels accept either form. HTTP(S) source URLs MUST NOT
include user info, query strings, or fragments. URI paths MAY keep safe percent-encoding, but encoded
or literal control characters are invalid. A valid selected source suppresses lower-priority
fallbacks. An invalid explicit Trello card source blocks instead of falling back to workflow
defaults. The generated workflow tells Codex not to infer a repository from previous Trello cards,
unrelated host checkouts, branch names, or leftover workspace contents.

Existing workflow `repository.default_url` values preserve compatibility by normalizing outer token
wrapping and trailing prose punctuation before validation. The runtime repository-source selection
is authoritative for this validation. A normalized `repository.default_url` reported as selected is
not malformed; in the fail-closed rule below, malformed means the value remains invalid after
compatibility normalization.

When a workflow `repository.default_url` remains malformed after compatibility normalization, the
agent MUST apply exhaustive card-context branches. Exactly one unambiguous card repository identity
MUST override the unused malformed fallback. A full issue or pull-request URL MUST remain a direct,
checkout-free target for API-only work. For repository-changing work, a full repository, issue,
pull-request, or file URL, `owner/repository`, or equivalent single identity MUST select the card
repository and the checkout MUST be prepared only because files are needed. If card context supplies
no repository identity, the malformed workflow URL MUST block unconditionally, including when the
task would otherwise be repository-independent. Conflicting card identities MUST block. A
lower-priority `repository.default_path` MUST NOT establish repository identity or replace the invalid
selected URL; it MAY be considered only after exactly one card identity overrides that URL and
read-only Git remote inspection confirms that the path matches the selected card identity. An invalid
lower-priority path MUST NOT affect a higher-priority valid URL.

An explicit Trello card source that wins selection MUST be validated with a read-only probe even when
the card is repository-independent. A workflow default MUST be treated as a fallback: before it is
validated or prepared, the agent MUST inspect ordinary card context for one unambiguous repository
identity, which takes precedence. Source validation does not make a task
repository-changing. It MUST NOT create a checkout or write to the selected source during validation,
and it MUST NOT create or reuse a task checkout unless the classified task needs repository files. A
malformed, unavailable, unreadable, or uncheckoutable selected source MUST block and MUST NOT be
treated as if no source were configured. A valid selected source does not turn repository-independent
work into repository-changing work. A fully qualified GitHub issue or pull request URL remains its
own direct target even when it names a repository other than the selected source.

Repository preparation remains workflow-owned in this phase and happens only when the classified
task needs repository files. Repository identity MUST be selected before local discovery. The
generated and runtime workflow policy MUST apply this order:

1. When the selected repository source is remote, including an explicit card remote, a configured
   `repository.default_path` remains a non-authoritative checkout candidate. Codex MUST inspect its
   remotes and use it before searching for another checkout only when those remotes match the already
   selected identity. The path MUST NOT establish or replace identity, and it MUST NOT be assumed to
   match merely because it was configured with a workflow URL. An explicitly selected local path MUST
   NOT receive a second configured path candidate.
2. Otherwise, Codex MUST search accessible local checkouts and match them by configured Git remote
   identity. It MUST reuse one matching repository without cloning. It MUST NOT match by directory
   name, current branch, proximity, prior cards, or workspace residue, and ambiguous matches MUST
   block rather than guess.
3. Codex MUST clone from the normal credential-free source only when no matching local repository
   exists.
4. From either a reused or newly cloned repository, Codex MUST determine and fetch the remote default
   branch before creating a separate per-card task worktree from that freshly fetched branch. It MUST
   NOT implement the task in an arbitrary existing worktree.
5. An explicit card branch, ref, base, or checkout arrangement MUST override the default behavior;
   Codex MUST fetch the requested remote ref first when needed.

The generated workflow tells Codex not to edit a shared checkout worktree directly unless the Trello
card explicitly requests direct work, the checkout is writable, and deployment filesystem policy
permits it, including Git metadata writes when direct commits are required. `--add-path <checkout>` is
not a direct-checkout commit guarantee. A selected local repository that cannot be read, fetched, or
used to create the required worktree MUST block with path-safe guidance instead of causing a silent
second clone or edits in an arbitrary checkout. If a classified task needs repository identity or a
checkout but no usable identity is available, or if the selected source is invalid or unusable, the
generated workflow tells Codex to use the configured blocker or review fallback with path-safe
guidance, or to record a path-safe blocker when no move destination is configured.
The generated workflow treats unavailable push credentials as blocking only when a card, repository
policy, or human requires a push or pull request. For repository-changing work in the recommended
workflow, `Human Review` means a pull request is available for review unless the card explicitly asks
for local-only or no-push work, or the branch-only handoff extension in Section 19.6 selects a pushed
branch without a pull request. Generated workflows create ready-for-review, non-draft pull requests
by default and create draft pull requests only when the Trello card explicitly asks for a draft PR.
They also allow handoff with documented, clearly unrelated broad validation failures when
card-specific validation passed.

For GitHub-backed pull requests, generated workflows treat GitHub review threads as part of the PR
feedback set. Addressed review threads SHOULD be resolved through the GitHub API when the
authenticated GitHub user is allowed to resolve them. If a thread cannot be resolved because of
permissions, API support, or ambiguity, the workflow MUST record that clearly and MUST NOT claim the
thread was resolved.

When a review reply reports a code, test, documentation, configuration, or PR-metadata change,
generated workflows MUST require the reply to name the short commit hash containing the change and
show the final relevant code, text, or configuration in fenced code blocks with enough context for
review without opening the diff. A prose summary or link MUST NOT replace the final snippet. When no
file content changed, the reply MUST say so explicitly and provide rationale or validation evidence.

Before `Human Review`, the generated workflow tells Codex to classify PR check state rather than
blocking on any non-green check:

- If a failing check is introduced or worsened by the card's changes, Codex keeps the card active,
  fixes the regression, pushes again, and repeats the review sweep. A follow-up does not replace
  that repair.
- If a related CI check fails, Codex reruns that check or the closest local equivalent. A passing
  rerun alone does not clear an intermittent regression. Handoff with local evidence and a
  flaky-check caveat requires target-branch evidence that the failure is pre-existing and not
  worsened. Otherwise the problem stays within the current card until fixed or becomes an explicit
  verification blocker.
- If checks are pending or stale, Codex waits, refreshes, or reruns them while the card remains
  active unless a true external blocker appears.
- If CI cannot run because of external quota or infrastructure limits, Codex runs equivalent local CI
  checks and can move the card to `Human Review` only when those checks pass or only have failures
  clearly unrelated to the card.
- Before classifying a CI failure as pre-existing, Codex establishes it on the actual target branch
  and records the revision and evidence. Actionable findings follow Section 11.7. Codex can move
  the card to `Human Review` when card-specific validation and related checks are clean.
- The workpad and visible Trello handoff comment MUST record the check state, local commands used
  when local validation was required, and any unavailable, flaky, or unrelated check caveat.

Generated workflow prompts MUST render the card's current Trello list from `card.state` so the agent
can route from that list.

`Merging` exists for pull requests. Work with nothing to merge MAY move from `Human Review` straight
to `Done` when a human accepts it, and generated workflows tell the agent to say so in the review
handoff comment for such work.

When a human moves the Trello card to `Merging`, generated workflows use this deterministic merge
policy:

- a card has nothing to merge when the latest workpad entry or handoff comment for its current
  work, after any reopening, shows completed work handed off for review, no PR for that work is linked from the card description,
  Trello comments, or workpad, no open PR exists for the card's branch, and the work did not need
  one, such as question-only, repository-independent, or explicitly local-only or no-push work; the
  agent MUST reply to any human comment newer than that latest handoff and return the card to
  `Human Review`; with no newer human feedback, it records that no merge was needed and moves the
  card to `Done`, and MUST NOT move accepted work to `Blocked`
- a card with no PR and no workpad or handoff comment showing completed work handed off for review
  in the current work after any reopening is not ready to close; the agent moves it to `Blocked` and MUST NOT move it to `Done`
- for work that needs a PR, merge and move to `Done` only after the PR merged successfully
- `Human Review` -> `Merging` with no new feedback and a clean PR is approval to merge
- exact, unambiguous feedback added before the card entered `Merging` that Codex addressed with
  current validation and clean checks can merge without another human review
- material fixups, broad interpretation, or unverifiable changes return the card to `Human Review`
  with the reason and a request for renewed approval
- for work that needs a PR, a missing PR or unresolved actionable feedback, required reviews,
  mergeability, checks, auth, or repository policy move the card to `Blocked` with the blocker class
  and next human action
- the workflow SHOULD NOT leave the card parked in `Merging` after a failed merge attempt
- a branch-only card without a pull request follows the branch merge rules in Section 19.6 instead

When `new-board` would otherwise write `WORKFLOW.md` and that path is taken, the Java implementation
writes a board-specific file named `WORKFLOW.<slugified-board-name>.md`. If that path is also taken,
it appends a numeric suffix. A path is taken when a file exists there or when another connected board
uses it, even while that board's workflow file is missing. A symbolic link names its target for this
comparison, also while the target is missing. Every setup command that picks a generated workflow
file name MUST apply this rule. Very long board-name slugs are shortened with a stable hash
so generated workflow file names stay filesystem-safe.

Without `--workflow`:

- `import-board` always writes `WORKFLOW.md`. Unless `--force` is set, it MUST refuse before
  contacting Trello when that path is taken, also when only the missing file of another connected
  board takes it. The refusal names that board and the `--workflow PATH` option.
- guided setup MUST reuse the workflow path of a board that is already connected, unless that would
  overwrite its file without `--force`
- guided setup with `--force` MAY overwrite an existing file with the board's unnumbered name, but
  MUST NOT overwrite the workflow or replace the connection of another connected board; it uses the
  next free name instead

An explicit `--workflow`, or `--force` with `new-board` and `import-board`, intentionally selects the
workflow path. When this replaces the connection of another board, setup MUST name that board in its
output. Passing `--force` overwrites the selected workflow file.

Generated workflows configure Codex for unattended runs. They write
`codex.approval_policy: never` and rely on the documented approval and user-input handling posture
in Section 10.5 plus the configured Codex sandbox policy, which keeps Codex's workspace sandbox
enabled unless the operator explicitly opts into `dangerFullAccess` during setup. Generated
workflows use a `workspaceWrite` turn sandbox policy so Codex can create and edit per-card
workspace files without disabling the filesystem sandbox. GitHub workflows enable network access so
Codex can clone repositories and publish pull requests. Generated write-capable workflows enable
`trello_tools` with `allow_writes` and `allow_comments`, restrict
`allowed_move_list_names` to the configured handoff lists, such as the visible pickup, review,
blocked, and done lists, and leave checklist and URL attachment writes disabled. When no handoff
lists are configured, generated workflows disable `trello_tools` entirely.

Generated workflows include `server.port` for the optional HTTP status server. Unless the operator
passes an explicit setup port option, the Java setup commands choose the first unused workflow port
starting at `18080` by inspecting other workflow files in the same folder and the ports of all
connected boards. The port of a connected board stays reserved while its workflow file is missing or
its worker is stopped, unless the new connection replaces that board's connection.

Guided setup MUST refuse an explicit port that another connected board reserves. A board that is
connected again MAY keep its own port. Setup MUST refuse before it contacts Trello or saves
credentials when it creates a board, also while the board name is still unknown, and when `--board`
or `--workflow` is given. When the operator chooses an existing board at the prompt without these
options, setup asks for the board only after it validated the credentials. The port can be that
board's own, so setup checks it after the board lookup and MAY have saved the credentials by then.
`setup-local --dry-run` MUST apply the same early check, except in an interactive dry run without
`--board-name`, `--board`, or `--workflow`, which does not ask whether to create a board.

Existing Trello workflow files without `server.port` reserve `18080`, matching the Java runtime
default. Hand-authored workflow files MAY use `server.port: 0` for temporary local runs that should
use an ephemeral port.

When `import-board` reads an existing board, the Java implementation detects common list names:
`Ready for Codex` for queued work, `In Progress` for visible pickup, `Blocked` for blocked handoff,
`Human Review` for review handoff (falling back to the common list name `Review` when no
`Human Review` list exists), `Merging` for merge approval when a terminal list exists, and `Done`
for terminal work. Explicit list-name options MUST match an open Trello list name exactly, including
punctuation and whitespace. Repeating `--active` or `--terminal` selects multiple lists.

## 6. Configuration Specification

### 6.1 Configuration Resolution Pipeline

Configuration is resolved in this order:

1. Select the workflow file path, explicit runtime setting, otherwise cwd default.
2. Parse YAML front matter into a raw config map.
3. Apply built-in defaults for missing OPTIONAL fields.
4. Resolve `$VAR_NAME` indirection only for config values that explicitly contain `$VAR_NAME`.
5. Coerce and validate typed values.

Environment variables do not globally override YAML values. They are used only when a config value
explicitly references them.

This Java implementation also loads an ignored project-root `.env` file as a local development
convenience. Real environment variables take precedence over `.env` entries. The
`SYMPHONY_TRELLO_DOTENV` environment variable selects a different ignored dotenv file instead of the
project-root `.env`; managed local runs use it when credentials live in a non-default dotenv file,
and real environment variables still take precedence. `.env` loading is not a
portable core Symphony requirement, and production deployments SHOULD use the host secret mechanism
documented for that deployment rather than relying on project-local files.

A Trello key and token read from the shell environment or from a dotenv file belong to one
endpoint: the one that the same source names in `TRELLO_API_ENDPOINT`, or `https://api.trello.com/1`
when it names none. Only that source binds its own credentials; a workflow file, another dotenv
file, or a command-line option never supplies or overrides the binding for credentials it did not
supply. A key or token given as a literal or `file:` value in the workflow belongs to the
workflow's own `tracker.endpoint`. Before any command sends the key and token, it MUST compare the
endpoint it would send them to with the endpoint they belong to, after normalizing scheme and host
case, a trailing dot in the host, the scheme's default port, and trailing slashes, and MUST refuse
a mismatch before any request. Encoded path separators MUST remain encoded during comparison.
Each resolution MUST read a dotenv source's values and endpoint binding from one snapshot and
refresh that snapshot on the next resolution. Requests MUST use the canonical endpoint checked
by the binding rule, including the `/1` default for an empty or root path.
The refusal names both endpoints, the source, and the
`TRELLO_API_ENDPOINT=...` line to add to that source. This holds for `start`, the worker it
launches, including every reload, the setup commands, and the board card commands, for connected
and unconnected workflows alike. It is the one mechanism for this concern: no command has its own
variant of it. The worker fails such a configuration with `credentials_endpoint_mismatch`; the CLI
commands fail with `setup_credentials_endpoint_mismatch`.
Refusal messages MUST hide malformed endpoint values and endpoint values containing user
information, a query, or a fragment. Setup MUST NOT change a dotenv file's binding while any
non-empty variable other than `TRELLO_API_ENDPOINT` remains unreplaced by the checked credentials.
Arbitrary variable names are valid credential references, so setup cannot infer that an unchanged
variable is unrelated. Operators can use a separate dotenv file or explicitly set its binding
after checking its consumers.
[ADR 0151](docs/adr/0151-bind-trello-credentials-to-an-endpoint.md) records the decision.

Value coercion semantics:

- Path/command fields support:
  - `~` home expansion
  - `$VAR` and `${VAR}` expansion for env-backed path values. The reference is the whole value or
    its first segment up to the first `/`, so `$VAR`, `${VAR}`, `$VAR/suffix`, and `${VAR}/suffix`
    all expand, and the suffix is appended to the variable's value. The variable name starts with a
    Unicode letter or `_` and continues with Unicode letters, Unicode digits, or `_`. Other shapes,
    such as `${VAR:-default}/suffix`, `$VAR-suffix`, or a reference after the first segment, stay
    literal.
  - Apply expansion only to values intended to be local filesystem paths; do not rewrite URIs or
    arbitrary shell command strings.
  - When a path value starts with `$VAR` or `${VAR}` and the variable is unset or blank, the value
    MUST NOT be kept as literal text.
  - If fail-fast path variables are implemented, `workspace.root`,
    `codex.additional_writable_roots` entries, `SYMPHONY_CODEX_ADDITIONAL_WRITABLE_ROOTS` entries,
    and `file:` secret paths fail configuration with a `missing_path_environment_variable` error
    that names the setting and the variable. `repository.default_path` is optional with no default,
    so it resolves to absent instead, like `repository.default_url`. This implementation fails fast.
- Relative `workspace.root` values resolve relative to the directory containing the selected
  `WORKFLOW.md`.

### 6.2 Dynamic Reload Semantics

Dynamic reload is REQUIRED:

- The software MUST detect `WORKFLOW.md` changes.
- On change, it MUST re-read and re-apply workflow config and prompt template without restart.
- The software MUST attempt to adjust live behavior to the new config, for example polling cadence,
  concurrency limits, active/terminal states, Codex settings, workspace paths/hooks, and prompt
  content for future runs.
- Reloaded config applies to future dispatch, retry scheduling, and agent launches. In-flight agent
  sessions are not restarted: their tracker reconciliation, stall policy, card release, hooks, and
  workspace cleanup continue under the immutable config captured at launch until that session exits.
- Extensions that manage their own listeners/resources, for example an HTTP server port change, MAY
  require restart unless the implementation explicitly supports live rebind.
- Implementations SHOULD also re-validate/reload defensively during runtime operations, for example
  before dispatch, in case filesystem watch events are missed.
- Invalid reloads MUST NOT crash the service; keep operating with the last known good effective
  configuration and emit an operator-visible error.

### 6.3 Dispatch Preflight Validation

This validation is a scheduler preflight run before attempting to dispatch new work. It validates
the workflow/config needed to poll and launch workers, not a full audit of all possible workflow
behavior.

Startup validation:

- Validate configuration before starting the scheduling loop.
- If startup validation fails, fail startup and emit an operator-visible error.

Per-tick dispatch validation:

- Re-validate before each dispatch cycle.
- If validation fails, skip dispatch for that tick, keep reconciliation active, and emit an
  operator-visible error.

Validation checks:

- Workflow file can be loaded and parsed.
- `tracker.kind` is present and supported.
- `tracker.api_key` is present after `$` resolution.
- `tracker.api_token` is present after `$` resolution.
- A key or token that the shell environment or a dotenv file supplied belongs to
  `tracker.endpoint` (Section 6.1).
- Path values whose leading `$VAR` or `${VAR}` is unset or blank follow Section 6.1 and are never
  used as literal paths.
- `tracker.board_id` is present when REQUIRED by the selected tracker kind.
- For Trello, `tracker.board_id` resolves to a Trello board ID and that board is not closed.
- `codex.command` is present and non-empty.
- Configured tracker list roles refer to distinct Trello lists. The blocked list MUST differ from
  the active, terminal, and in-progress values, and the in-progress list MUST differ from the
  terminal values. The in-progress pickup list is the only allowed overlap with the active lists,
  and it MUST appear in `active_states` when `active_list_ids` is empty. When `active_list_ids` or
  `terminal_list_ids` is non-empty, those ID lists are the authoritative values for this check;
  list names are compared after `normalize_state_name`. Violations fail configuration validation
  with an overlapping-list-roles error.

### 6.4 Config Fields Summary (Cheat Sheet)

This section is intentionally redundant so a coding agent can implement the config layer quickly.
Extension fields are documented in the section that defines them. Core conformance does not require
recognizing or validating extension fields unless that extension or conformance profile is
implemented.

In this Java implementation, a `tracker` or `trello_tools` list field that contains an empty item,
such as a YAML `-` entry with no value, fails with `config_type_error`. A path field whose resolved
value the platform rejects as a path, for example because it contains a NUL character, fails with
`config_value_error` and names the field. This covers `workspace.root`,
`codex.additional_writable_roots`, `SYMPHONY_CODEX_ADDITIONAL_WRITABLE_ROOTS`, `file:` secret paths,
and `repository.default_path` when no `repository.default_url` is set. When `repository.default_url`
is set, the URL stays the selected source, and resolution drops an unusable `repository.default_path`
as a checkout candidate instead of failing.

- `tracker.kind`: string, REQUIRED, currently `trello`
- `tracker.endpoint`: string, must be an absolute `http(s)` URL with a host, default
  `https://api.trello.com/1` when `tracker.kind=trello`
- `tracker.api_key`: string, `$VAR` or `${VAR}`, or implementation-defined file reference, default
  environment variable `TRELLO_API_KEY` when `tracker.kind=trello`
- `tracker.api_token`: string, `$VAR` or `${VAR}`, or implementation-defined file reference, default
  environment variable `TRELLO_API_TOKEN` when `tracker.kind=trello`
- `tracker.board_id`: string, REQUIRED when `tracker.kind=trello`
- `tracker.active_states`: list of Trello list/state names, default
  `["Todo", "In Progress"]`
- `tracker.active_list_ids`: list of Trello list IDs, default `[]`
- `tracker.required_labels`: list of Trello label names required for dispatch, default `[]`
- `tracker.in_progress_state`: OPTIONAL Trello list name for the visible pickup list, default unset
- `tracker.blocked_state`: OPTIONAL Trello list name for the blocked handoff list, default unset
- `tracker.blocker_enforced_states`: list of Trello list/state names, default
  `["Todo", "Ready for Codex"]`
- `tracker.terminal_states`: list of Trello list/state names, default
  `["Done", "Archived", "ArchivedList", "ArchivedBoard", "Deleted"]`
- `tracker.terminal_list_ids`: list of Trello list IDs, default `[]`
- `tracker.priority_labels`: map of lowercase label names to positive integers, default includes
  `p1` through `p4` and `priority: critical` through `priority: low`
- `tracker.card_identifier_prefix`: string, default `TRELLO`
- `tracker.request_timeout_ms`: integer, default `30000`
- `tracker.max_api_retries`: integer, default `3`
- `tracker.api_retry_base_delay_ms`: integer, default `1000`
- `polling.interval_ms`: integer, must be positive, runtime fallback default `30000`; generated
  workflows write `5000`
- `workspace.root`: path resolved to absolute, default `<system-temp>/symphony_workspaces`; an
  unset or blank leading `$VAR` or `${VAR}` fails configuration
- `repository.default_url`: optional repository URL string or null, default null
- `repository.default_path`: optional local repository path or null, resolved like other workflow
  paths relative to the workflow file, default null; an unset or blank leading `$VAR` or `${VAR}`
  resolves to absent; when both repository defaults are present, the URL remains the selected
  fallback identity and the path remains available as its first checkout candidate, subject to
  Git-remote identity matching. A resolved path that the platform rejects or that contains a
  control character or a Unicode line or paragraph separator is a `config_value_error`. When
  `repository.default_url` is also set, such a path is ignored instead
- `repository.codex_review_max_rounds`: non-negative integer, default `3`, `0` turns the review loop
  off; Java extension defined in Section 19.7
- `repository.codex_review_extended_max_rounds`: non-negative integer not below
  `repository.codex_review_max_rounds`, default `5` or the round limit when that is higher; Java
  extension defined in Section 19.7
- `repository.codex_review_timeout_ms`: positive integer, default `3600000`, the time budget for the
  whole review loop; Java extension defined in Section 19.7
- `repository.codex_review_model` and `repository.codex_review_reasoning_effort`: optional strings,
  default unset, which uses `codex.model` and `codex.reasoning_effort`; Java extension defined in
  Section 19.7
- `hooks.after_create`: shell script or null
- `hooks.before_run`: shell script or null
- `hooks.after_run`: shell script or null
- `hooks.before_remove`: shell script or null
- `hooks.timeout_ms`: integer, default `60000`
- `agent.max_concurrent_agents`: integer, default `1`
- `agent.max_turns`: integer, default `20`
- `agent.max_retry_backoff_ms`: integer, default `300000` (5m)
- `agent.max_concurrent_agents_by_state`: map of positive integers, default `{}`
- `codex.command`: shell command string, default `codex app-server`
- `codex.model`: string, default implementation-defined
- `codex.reasoning_effort`: string, default implementation-defined
- `codex.approval_policy`: Codex `AskForApproval` value, default implementation-defined
- `codex.thread_sandbox`: Codex `SandboxMode` value, default implementation-defined
- `codex.turn_sandbox_policy`: Codex `SandboxPolicy` value, default implementation-defined
- `codex.additional_writable_roots`: list of path strings, default `[]`; an entry whose leading
  `$VAR` or `${VAR}` is unset or blank fails configuration
- `SYMPHONY_CODEX_ADDITIONAL_WRITABLE_ROOTS`: implementation environment extension that appends
  host-managed allowed roots to `codex.additional_writable_roots`
- `SYMPHONY_CODEX_DANGER_FULL_ACCESS`: implementation environment extension that forces the Codex
  turn sandbox policy to `dangerFullAccess`
- `SYMPHONY_TRELLO_DOTENV`: implementation environment extension that selects the ignored dotenv
  file loaded for local runs instead of the project-root `.env`
- `TRELLO_API_ENDPOINT`: implementation environment extension that names the endpoint the Trello
  key and token of the same source belong to, default `https://api.trello.com/1` (Section 6.1)
- `SYMPHONY_TRELLO_TELEMETRY_DISABLED`: implementation environment extension that turns off
  installation usage reporting and its counters for the inheriting process (Section 19.9)
- `SYMPHONY_TRELLO_TELEMETRY_DEBUG`: implementation environment extension that switches the
  inheriting process to local-only reporting; it cannot override a stored disable (Section 19.9)
- `SYMPHONY_TRELLO_TELEMETRY_LOG`: implementation environment extension that logs actual report
  requests and outcomes; it affects output only (Section 19.9)
- `codex.turn_timeout_ms`: integer, default `3600000`; maximum silence interval while a turn runs,
  not a total runtime cap (Section 5.3.6)
- `codex.read_timeout_ms`: integer, default `5000`
- `codex.stall_timeout_ms`: integer, default `300000`
- `trello_tools.enabled`: boolean, default `false`
- `trello_tools.allow_writes`: boolean, default `false`
- `trello_tools.allowed_move_list_ids`: list of Trello list IDs, default `[]`
- `trello_tools.allowed_move_list_names`: list of Trello list names, default `[]`
- `trello_tools.allow_comments`: boolean, default true when writes are enabled
- `trello_tools.allow_checklists`: boolean, default true when writes are enabled
- `trello_tools.allow_url_attachments`: boolean, default true when writes are enabled
- `trello_tools.allow_destructive_operations`: boolean, default `false`
- `trello_tools.assume_write_scope`: boolean, default `false`
- `trello_tools.follow_up_cards.enabled`: boolean, default `false`
- `trello_tools.follow_up_cards.list_name`: Trello list name, default `Inbox`
- `trello_tools.follow_up_cards.list_id`: Trello list ID, default unset
- `trello_tools.follow_up_cards.label`: label name, default `follow-up`; empty disables it
- `trello_tools.follow_up_cards.relationship_labels`: map, default `{}`
- `trello_tools.follow_up_cards.move_current_card_to_blocked`: boolean, default `false`
- `trello_tools.follow_up_cards.max_cards_per_source_card`: positive integer, default `3`
- `trello_tools.follow_up_cards.max_cards_per_hour`: positive integer, default `10`

- `github.pull_request_mode`: Java extension, `create` or `branch_only`, default `create`
- `github.no_pr_label`: Java extension, Trello label name, default `No PR`; `""` or null disables it

## 7. Orchestration State Machine

The orchestrator is the only component that mutates scheduling state. All worker outcomes are
reported back to it and converted into explicit state transitions.

### 7.1 Card Orchestration States

This is not the same as Trello states/lists (`Todo`, `In Progress`, etc.). This is the service's
internal claim state.

1. `Unclaimed`
   - Card is not running and has no retry scheduled.

2. `Claimed`
   - Orchestrator has reserved the card to prevent duplicate dispatch.
   - In practice, claimed cards are either `Running` or `RetryQueued`.

3. `Running`
   - Worker task exists and the card is tracked in `running` map.

4. `RetryQueued`
   - Worker is not running, but a retry timer exists in `retry_attempts`.

5. `Released`
   - Claim removed because card is terminal, non-active, missing/deleted, or retry path completed
     without re-dispatch.

Important nuance:

- A successful worker exit does not mean the card is done forever.
- The worker MAY continue through multiple back-to-back coding-agent turns before it exits.
- After each normal turn completion, the worker re-checks the Trello card state.
- If the card is still in an active state, the worker SHOULD start another turn on the same live
  coding-agent thread in the same workspace, up to `agent.max_turns`.
- The first turn SHOULD use the full rendered task prompt.
- Continuation turns SHOULD send only continuation guidance to the existing thread, not resend the
  original task prompt that is already present in thread history.
- Once the worker exits normally, the orchestrator still schedules a short continuation retry,
  about 1 second, so it can re-check whether the card remains active and needs another worker
  session.

### 7.2 Run Attempt Lifecycle

A run attempt transitions through these phases:

1. `PreparingWorkspace`
2. `BuildingPrompt`
3. `LaunchingAgentProcess`
4. `InitializingSession`
5. `StreamingTurn`
6. `Finishing`
7. `Succeeded`
8. `Failed`
9. `TimedOut`
10. `Stalled`
11. `CanceledByReconciliation`

Distinct terminal reasons are important because retry logic and logs differ.

### 7.3 Transition Triggers

- `Poll Tick`
  - Reconcile active runs.
  - Validate config.
  - Fetch candidate cards.
  - Dispatch until slots are exhausted.

- `Worker Exit (normal)`
  - Remove running entry.
  - Update aggregate runtime totals.
  - Schedule continuation retry, attempt `1`, after the worker exhausts or finishes its in-process
    turn loop.

- `Worker Exit (abnormal)`
  - Remove running entry.
  - Update aggregate runtime totals.
  - Schedule exponential-backoff retry.

- `Codex Update Event`
  - After worker identity validation, update live session fields, token counters, and rate limits.

- `Retry Timer Fired`
  - Re-fetch the current card and attempt re-dispatch, clean terminal/deleted workspaces, or release
    claim if no longer eligible.

- `Reconciliation State Refresh`
  - Stop runs whose card states are terminal, deleted, or no longer active.

- `Stall Timeout`
  - Kill worker and schedule retry.

### 7.4 Idempotency and Recovery Rules

- The orchestrator serializes state mutations through one authority to avoid duplicate dispatch.
- A service process MUST hold an OS-released runtime lock for the resolved workflow file before it
  resolves the Trello board or starts polling. The lock location MUST be derived from the resolved
  workflow file so packaged and source-checkout processes contend for the same workflow namespace. If
  the workflow-local lock cannot be acquired, startup MUST fail. A second local process for the same
  workflow MUST fail startup instead of relying on Trello list state as a cross-process lease.
- `claimed` and `running` checks are REQUIRED before launching any worker.
- A card MUST be claimed before worker spawn begins.
- A pending `running` entry with an orchestrator-generated per-spawn worker identity MUST be
  recorded before worker spawn can emit lifecycle events; worker handles MAY be filled in after
  successful spawn.
- Worker exit events MUST include that orchestrator-generated worker identity. The identity MUST be
  unique per worker spawn for at least the lifetime of the orchestrator process and MUST NOT be
  derived only from card ID, attempt number, or other values that can repeat for the same card.
- All worker-originated events sent to the orchestrator MUST include that worker identity, including
  Codex update events, worker lifecycle events, and worker exit events.
- The orchestrator MUST ignore worker-originated events when the worker identity is marked ignored,
  when no current running entry exists for the card, or when the current running entry's worker
  identity differs from the event's worker identity.
- A stale worker event MUST NOT update session metadata, token counters, stall timestamps, retry
  state, or running card snapshots for a newer running entry for the same card.
- Ignored worker identities MUST be bounded by size, TTL, or both. Expired entries MAY be removed
  after the implementation's maximum expected worker shutdown grace period.
- If worker spawn fails, the card MUST either remain claimed with a retry entry or be explicitly
  released.
- Reconciliation runs before dispatch on every tick.
- Restart recovery is Trello-driven and filesystem-driven, without a durable orchestrator DB.
- Startup terminal cleanup removes stale workspaces for cards already discoverable in terminal
  states.
- Deleted-card cleanup can only happen when the implementation can associate a deleted card with a
  stored or running card identifier.
- Core conformance assumes one active orchestrator process per configured Trello board. If multiple
  orchestrators may target the same board, the implementation MUST add an external claim mechanism
  such as a dedicated running list, claim label/comment, or durable lock store.

## 8. Polling, Scheduling, and Reconciliation

### 8.1 Poll Loop

At startup, the service validates config, performs startup cleanup, schedules an immediate tick, and
then repeats every `polling.interval_ms`.

The effective poll interval SHOULD be updated when workflow config changes are re-applied.

Adaptive poll scheduling (Trello adaptation):

- `polling.interval_ms` is the shortest effective poll interval.
- The implementation SHOULD add random jitter to each scheduled tick delay so workers that share a
  Trello token do not poll in step. Jitter MUST NOT shorten the delay. This Java implementation adds
  between 0 and 10 percent of the delay.
- When a tick observes Trello `429` responses, the implementation SHOULD lengthen the effective poll
  interval for that worker. This includes responses that a read retried successfully and responses
  to writes or agent tool calls in the same process. This Java implementation doubles the effective
  interval for each tick that observed at least one `429`.
- The slowed effective interval MUST stay bounded. This Java implementation caps it at `30000 ms`, so
  a configured interval of `30000 ms` or more is not slowed. Jitter comes on top of the cap, so a
  scheduled delay at the cap can reach `33000 ms`.
- After a quiet period without `429` responses, the effective interval SHOULD recover gradually
  toward `polling.interval_ms`. This Java implementation checks at the end of each tick and halves
  the interval once 60 seconds passed since the last tick that observed a `429` or since the last
  halving.
- Except for a manual refresh request, the next tick MUST NOT start while a `Retry-After` wait is
  still ahead when a tick finishes. A wait that a request already sat out MUST NOT delay the next
  tick again.
- A manual refresh request (Section 13.7.2) still schedules an immediate tick.
- If a runtime snapshot is implemented, it exposes the configured and the effective interval
  (Section 13.3).

Tick sequence:

1. Reconcile running cards.
2. Run dispatch preflight validation.
3. Fetch candidate cards from Trello using active states/list IDs.
4. Sort cards by dispatch priority.
5. Revalidate a selected card before dispatch. If `tracker.in_progress_state` is configured and the
   card is in an earlier active state/list, move it to that in-progress list and use the refreshed
   card snapshot for the prompt.
6. If a configured visible pickup list contains cards that cannot be dispatched now because no slot is
   planned for them, release those cards back to the previous configured active list when possible.
7. Dispatch eligible cards while slots remain.
8. Notify observability/status consumers of state changes.

If per-tick validation fails, dispatch is skipped for that tick, but reconciliation still happens
first.

### 8.2 Candidate Selection Rules

A card is dispatch-eligible only if all are true:

- It has `id`, `identifier`, `title`, and `state`.
- Its `board_id`, when known, matches the resolved configured Trello board ID.
- It matches active selection:
  - If it is a list-backed open card and `active_list_ids` is non-empty, `list_id` MUST be in
    `active_list_ids`.
  - Otherwise, its normalized state MUST be in `active_states`.
- It does not match terminal selection:
  - If it is a list-backed open card and `terminal_list_ids` is non-empty, `list_id` MUST NOT be in
    `terminal_list_ids`.
  - If `terminal_list_ids` is empty, list-backed open cards MUST NOT have a normalized state in
    `terminal_states`.
  - Non-list-backed special states such as `Archived`, `ArchivedList`, `ArchivedBoard`, and `Deleted`
    MUST NOT be in `terminal_states`.
- It has every configured `tracker.required_labels` label.
  - Label matching ignores case and surrounding whitespace.
  - A blank configured required label matches no Trello card, so no card is dispatch-eligible while
    that blank value remains configured.
- It is not archived.
- It is not in an archived list.
- It is not in an archived board.
- It is not deleted or missing.
- It is not already in `running`.
- It is not already in `claimed`.
- Global concurrency slots are available.
- Per-state concurrency slots are available.
- Blocker rule passes:
  - If the card state is in `tracker.blocker_enforced_states`, do not dispatch when any blocker is
    non-terminal.
  - If the implementation does not support blocker derivation, `blocked_by` defaults to empty and
    this rule always passes.

`is_out_of_configured_board_scope(card)` means the card is normalized from Trello, `board_id` is known,
and `board_id` differs from the resolved configured board ID. Trello candidate and state-refresh
fetches MUST include `idBoard`; if a Trello result omits it, the implementation SHOULD treat that card
as a refresh/normalization failure instead of dispatching it.

Sorting order (stable intent):

1. active-state/list order, with later configured entries preferred first. For the default active
   flow this means `Merging`, then `In Progress`, then `Ready for Codex`.
2. `priority` ascending within the same active state/list, where lower values are preferred and
   null/unknown sorts last
3. Trello `position` ascending, if available
4. `created_at` oldest first, if available
5. `identifier` lexicographic tie-breaker

### 8.3 Concurrency Control

Global limit:

- `available_slots = max(max_concurrent_agents - running_count, 0)`

Per-state limit:

- `max_concurrent_agents_by_state[state]` if present, state key normalized
- otherwise fallback to global limit

The runtime counts cards by their current tracked state in the `running` map.

### 8.4 Retry and Backoff

Retry entry creation:

- Cancel any existing retry timer for the same card.
- Store card ID and URL, `attempt`, `identifier`, `error`, scheduled and natural due times, owning
  Codex command and physical tracker target, usage-limit classification, callback generation, and
  the new timer handle.
- Ensure the card ID remains in `claimed` while a retry is queued.

Backoff formula:

- Normal continuation retries after a clean worker exit use a short fixed delay of `1000` ms.
- Failure-driven retries use `delay = min(10000 * 2^(attempt - 1), agent.max_retry_backoff_ms)`.
- Power is capped by the configured max retry backoff, default `300000` / 5m.

Structured Codex usage-limit handling:

- A failure classified from the exact Codex app-server `codexErrorInfo` value
  `usageLimitExceeded` MUST install a workflow-wide, process-local dispatch pause before subsequent
  tracker I/O for that worker exit.
- Message text alone MUST NOT activate the pause. Other structured errors, including invalid-model
  and bad-request errors, continue through normal failure backoff.
- The pause deadline SHOULD use the latest future `resetsAt` value among rate-limit windows whose
  integral `usedPercent` is at least `100`. Missing, malformed, non-exhausted, or past reset data
  MUST be ignored. If no valid reset remains, use `agent.max_retry_backoff_ms` from detection time.
  A non-positive configured fallback MUST use a bounded nonzero safety floor rather than schedule a
  hot loop.
- Sparse rolling `account/rateLimits/updated` notifications MUST merge across all concurrent
  app-server sessions launched by the same configured `codex.command` in the workflow process.
  Different configured commands MUST use independent snapshot scopes so a workflow reload cannot
  combine potentially different Codex accounts. Available primary and secondary window fields MUST
  merge with the most recent window values. Every available non-null top-level metadata field,
  including fields unknown to this implementation, MUST overlay the previous snapshot. Absent or
  nullable unavailable values MUST NOT clear previously observed values. The merge MUST be atomic,
  MUST occur only after the orchestrator accepts the event's worker identity as current, and the
  resulting snapshot MUST be the value published to runtime state and exposed as `rate_limits`. A
  notification whose entire `rateLimits` value is null, omitted, or not an object
  MUST publish the retained canonical snapshot instead of its raw parameters. Before the first valid
  snapshot, such a notification MAY remain observable with a canonical null payload, but it MUST NOT
  fabricate runtime rate-limit state.
- After a valid reload changes `codex.command`, the prior command's pause and deadline callback MUST
  cease gating the new command. A usage-limit retry owned by the prior command MAY become an
  immediately eligible ordinary retry under the new command only when its physical tracker target
  is unchanged; unrelated retries MUST recover their original unpaused deadlines. Rate-limit
  events, worker results, and deadline callbacks MUST remain attributed to their launch command and
  MUST NOT install, extend, clear, or overwrite the new command's pause or snapshot. Invalid reloads
  preserve the current command scope.
- A physical tracker-target change—tracker kind, canonical endpoint, or resolved board—MUST NOT
  transplant retries, attempts, claims, workpad ownership, card reconciliation, releases, or
  workspace cleanup into the new target. Endpoint equivalence follows the transport boundary:
  scheme and host case, a trailing DNS root dot, a default HTTP(S) port, percent-escape hex case,
  and slashes removed only from the end of the whole raw configured endpoint before URI parsing,
  exactly as the Trello client does, are equivalent. Slashes before a query or fragment are not
  removed. Raw dot segments, different paths/ports/query/fragment/user-info, and absent
  versus explicitly empty URI components remain distinct. Credential rotation and a selector change
  that resolves to the same board remain the same physical target. In-flight workers retain their
  launch config. Old-target retries are retired, while cards discovered on the new
  target dispatch as fresh work. When `codex.command` is unchanged, its account-scoped pause remains,
  but the old card, probe, and workpad ownership detach so the deadline selects a fresh candidate on
  the new target. Managed-section cleanup MUST retain its canonical endpoint namespace, resolved
  board, card, and owning config; a replacement section supersedes stale cleanup only for that same
  physical target.
- While paused, new candidate dispatch and retry checks MUST stop before tracker candidate or card
  state I/O. Already-running workers MUST NOT be cancelled.
- Existing retry entries MUST be deferred to at least the pause deadline without incrementing their
  attempt. A later usage-limit result MAY extend, but MUST NOT shorten, the current deadline or
  replace its original detection time.
- At the deadline, exactly one card SHOULD be used as the availability recheck while other work
  remains deferred. Prefer an affected usage-limit retry whose own deadline has arrived, then an
  existing deferred retry whose own deadline has arrived, and then one eligible candidate fetched
  as a controlled probe. The pause MUST NOT shorten an unrelated retry's later backoff deadline. A
  repeated typed usage limit extends the pause; a completed or non-usage agent result from that
  card-and-worker-bound probe clears it and releases deferred retries.
- If the selected probe cannot start or is cancelled before producing a result, the pause MUST be
  re-armed with an authoritative usage-limit retry instead of being cleared. If that card becomes
  missing, terminal, inactive, or out of scope, retire it and transfer probe selection without
  clearing the pause. When no eligible card exists, re-arm the pause for another bounded fallback
  interval rather than polling in a hot loop.
- Stale worker identities MUST NOT install, extend, or clear the pause.
- Dispatch pause state and timers are in-memory runtime state and are not restored after restart.

Retry handling behavior:

1. Fetch the current normalized card by `card_id`, including enough fields to evaluate board ID, state,
   list ID, labels, and blockers when supported.
2. If the card lookup returns not found/deleted:
   - Remove the retry entry.
   - Remove the claim.
   - Clean the workspace using the retry entry's stored identifier when available.
3. If the card's board ID no longer matches the resolved configured Trello board ID:
   - Remove the retry entry.
   - Remove the claim.
   - Do not clean the workspace.
4. If the card is terminal:
   - Remove the retry entry.
   - Remove the claim.
   - Clean the workspace.
5. If the card is no longer active:
   - Remove the retry entry.
   - Remove the claim.
   - Do not clean the workspace.
6. If the card is active but not otherwise candidate-eligible, for example blocked:
   - Requeue with an explicit error reason, unless the implementation documents a release policy.
   - If the card is in a configured visible pickup list, move it back to the previous configured
     active list when possible before waiting for the next retry.
7. If the card is active and candidate-eligible:
   - Dispatch if slots are available.
   - Otherwise move it back from the configured visible pickup list when possible, then requeue with
     error `no available orchestrator slots`.

Note:

- Terminal-state workspace cleanup is handled by startup cleanup, active-run reconciliation, and
  retry-time state checks.
- Deleted cards cannot always be discovered at startup through board-level Trello fetches; deleted
  card cleanup is best-effort unless a persisted card/workspace index is implemented.

### 8.5 Active Run Reconciliation

Reconciliation runs every tick and has two parts.

Part A: Stall detection

- For each running card, compute `elapsed_ms` since:
  - `last_codex_timestamp` if any event has been seen, else
  - `started_at`
- If `elapsed_ms > codex.stall_timeout_ms`, terminate the worker and queue a retry.
- If `stall_timeout_ms <= 0`, skip stall detection entirely.

Part B: Trello state refresh

- Fetch current card states for all running card IDs.
- For each running card:
  - If the lookup returns not found/deleted: terminate worker, clean workspace, and suppress retry.
  - If the card's board ID no longer matches the resolved configured board ID: terminate worker
    without workspace cleanup and suppress retry.
  - If Trello state/list ID is terminal: terminate worker, clean workspace, and suppress retry.
  - If Trello state/list ID is still active: update the in-memory card snapshot.
  - If Trello state/list ID is neither active nor terminal: terminate worker without workspace
    cleanup and suppress retry.
- Java implementation extension: an authorized current-card move to an inactive or terminal list
  registers its worker, current turn, board and resolved list before the Trello request. Reconciliation
  MAY let that existing turn finish while the open card remains at that exact destination. This
  exception expires 60 seconds after the first registration and MUST NOT extend the existing turn
  timeout or stall policy. Failed moves clear the exception; repeated moves and agent events MUST NOT
  renew its deadline. A successful handoff MUST stop turn continuation even if the card becomes active
  again. This bounded completion window preserves the current turn's existing permissions; it is not
  a final-answer-only sandbox. Missing cards, archival, a different board or another inactive target
  retain immediate cancellation. Deadline cancellation MUST run independently of tracker requests
  and the reconciliation operation lock. It MUST interrupt only the captured current worker before
  requesting any fresh tracker state. Terminal workspace cleanup waits for the ordinary serialized
  worker-exit or reconciliation path after cancellation establishes the current cleanup decision.
- If that cleanup lookup fails or omits the card, the Java implementation MUST remove the canceled
  worker from running counts and runtime accrual while retaining its card claim in separate pending
  cleanup bookkeeping. Ordinary ticks MUST retry the lookup without restarting that worker. A known
  terminal or missing card permits workspace cleanup; a known active, inactive or out-of-scope card
  releases the pending claim without removing its workspace. Lookup MUST use the current tracker
  configuration when it names the same target, including equivalent endpoint spellings, while
  workspace cleanup MUST use the attempt's original workspace configuration.
- A pending handoff cleanup backlog of 128 MUST pause new dispatch until it falls below that
  threshold. Already-running workers MAY finish and add pending cleanup, so the bound is the threshold
  plus in-flight capacity. Unknown cleanup decisions MUST NOT be discarded to reduce the backlog.
  Below the threshold, unrelated cards retain their normal concurrency capacity. The runtime MUST
  log why dispatch is paused; this extension adds no configuration or status-API field.
- If state refresh fails globally, keep workers running and try again on the next tick.
- If state refresh partially fails for some cards, implementations MAY keep those workers running
  and retry them on the next tick, but MUST log which card IDs were not refreshed.

Termination policies:

- Terminal, deleted, board-out-of-scope, and non-active reconciliation terminations MUST suppress
  retry.
- Stall terminations MUST schedule retry.
- Operator-triggered cancellation is implementation-defined, but the implementation MUST document
  whether cancellation schedules retry.
- When retry is suppressed, the running entry MUST be removed, the claim MUST be released, and the
  later worker process-exit notification for the same worker identity MUST be ignored for retry
  purposes.
- When workspace cleanup follows worker termination, implementations SHOULD either wait until the
  worker is confirmed stopped or document a bounded grace/force-kill policy before deleting the
  workspace.
- Java implementation: terminal workspace removal MUST wait for actual runner return, including
  `after_run`, independently of a canceled Future's state. Deferred removal MUST retain the card
  claim and original workspace configuration. Reconciliation MUST NOT block waiting for runner
  return. A runner that does not return leaves a reported retained workspace. Retained normalized workspace
  paths MUST NOT be dispatched to another card or tracker target while shutdown remains unresolved.
  The same applies to the workspace path of a running worker, which keeps running after a reload
  selects another tracker target.
  Every canceled worker MUST retain this ownership while its shutdown remains unresolved, including
  nonterminal cancellation and handoff expiry that do not request deletion. Pending retries MUST
  preserve their attempt metadata but MUST NOT dispatch or remove the directory before confirmation.
  Unconfirmed exit MUST cancel that worker's queued retry and retire its bound usage probe so unrelated
  cards can proceed. Pending ownership contributes to the existing 128-entry cleanup dispatch threshold.
  Deferred `before_remove` MUST receive its configured execution budget independently of a worker's
  cancellation interrupt; cleanup MUST restore the caller's interruption afterwards.
  Unconfirmed removal-hook exit MUST retain ownership for every cleanup caller, including startup
  and terminal/missing retry cleanup without a running worker. The retained identifier and workspace
  configuration MUST remain those of the removal attempt. Startup MUST stop starting removal hooks
  when the combined retained/pending ownership reaches the existing 128-key dispatch threshold.
- Runtime app-server and hook shutdown MUST confirm exit of the direct process and attached
  descendants captured before shutdown. Each shutdown allows two seconds for graceful termination
  and two seconds after forcible termination, using a shared deadline per phase. Interruptions MUST
  NOT bypass confirmation. If exit remains unconfirmed, the runtime MUST retain the workspace and
  its claim, report the failure and suppress further dispatch for that card until operator recovery.
  Secondary final-response finalization failures MUST NOT replace a known unconfirmed-shutdown
  result with a retryable failure. Ordinary final-response failure behavior remains unchanged.
  Configured commands MUST remain foreground, keep children attached and MUST NOT replace children
  during shutdown. Detached/reparented processes and adversarial fork loops are outside this bounded
  ownership contract. Retained claims are process-local; operators MUST confirm process exit before
  restarting the service or manually removing a retained workspace. These rules add no configuration fields.

### 8.6 Startup Terminal Workspace Cleanup

When the service starts:

1. Query Trello for cards in terminal states/list IDs.
2. Include archived cards, cards in archived lists, and cards in archived boards when the
   corresponding normalized special states are terminal.
3. For each returned card identifier, remove the corresponding workspace directory.
4. If the terminal-cards fetch fails, log a warning and continue startup.

This prevents stale terminal workspaces from accumulating after restarts.

Limitations:

- Deleted cards usually cannot be enumerated from a Trello board after deletion.
- Implementations SHOULD NOT delete unknown workspace directories at startup unless they have a
  documented persisted card/workspace index or a documented destructive cleanup policy.

## 9. Workspace Management and Safety

### 9.1 Workspace Layout

Workspace root:

- `workspace.root` (normalized absolute path)

Per-card workspace path:

- `<workspace.root>/<sanitized_card_identifier>`

Workspace persistence:

- Workspaces are reused across runs for the same card.
- Successful runs do not auto-delete workspaces.

### 9.2 Workspace Creation and Reuse

Input: `card.identifier`

Algorithm summary:

1. Sanitize identifier to `workspace_key`.
2. Compute workspace path under workspace root.
3. Ensure the workspace path exists as a directory.
4. Mark `created_now=true` only if the directory was created during this call; otherwise
   `created_now=false`.
5. If `created_now=true`, run `after_create` hook if configured.

Notes:

- This section does not assume any specific repository/VCS workflow.
- Workspace preparation beyond directory creation, for example dependency bootstrap, checkout/sync,
  code generation, is implementation-defined and is typically handled via hooks.

### 9.3 OPTIONAL Workspace Population (Implementation-Defined)

The spec does not require any built-in VCS or repository bootstrap behavior.

Implementations MAY populate or synchronize the workspace using implementation-defined logic and/or
hooks, for example `after_create` and/or `before_run`.

Failure handling:

- Workspace population/synchronization failures return an error for the current attempt.
- If failure happens while creating a brand-new workspace, implementations MAY remove the partially
  prepared directory.
- Reused workspaces SHOULD NOT be destructively reset on population failure unless that policy is
  explicitly chosen and documented.
- Java implementation: on an ordinary `after_create` failure or timeout, remove the workspace
  created by that call after confirmed hook shutdown, running `before_remove` first. If rollback
  fails, refuse reuse of the incomplete path for the lifetime of the service until it is removed.
  Unconfirmed hook shutdown retains the workspace under the existing process ownership rules.
  If service execution ends during setup, the partially created directory can remain; operators
  must confirm its processes have exited and remove the incomplete workspace before resuming.

### 9.4 Workspace Hooks

Supported hooks:

- `hooks.after_create`
- `hooks.before_run`
- `hooks.after_run`
- `hooks.before_remove`

Execution contract:

- Execute in a local shell context appropriate to the host OS, with the workspace directory as
  `cwd`.
- On POSIX systems, run hooks through a non-login shell such as `bash -c <script>`. Do not use a
  login shell as the default because profile startup can change the effective directory or otherwise
  make hook behavior depend on host-specific shell initialization.
- Hook timeout uses `hooks.timeout_ms`; default: `60000 ms`.
- Log hook start, failures, and timeouts.
- Java implementation: drain hook output during execution, retain a bounded diagnostic prefix for
  failures and timeouts, and do not wait for output EOF after foreground process exit.

Failure semantics:

- `after_create` failure or timeout is fatal to workspace creation.
- `before_run` failure or timeout is fatal to the current run attempt.
- `after_run` failure or timeout is logged and ignored.
- `before_remove` failure or timeout is logged and ignored.

### 9.5 Safety Invariants

This is the most important portability constraint.

Invariant 1: Run the coding agent only in the per-card workspace path.

- Before launching the coding-agent subprocess, validate:
  - `cwd == workspace_path`

Invariant 2: Workspace path MUST stay inside workspace root.

- Normalize both paths to absolute.
- Require `workspace_path` to have `workspace_root` as a prefix directory, not merely a string
  prefix.
- Reject any path outside the workspace root.

Invariant 3: Workspace key is sanitized.

- Only `[A-Za-z0-9._-]` allowed in workspace directory names.
- Replace all other characters with `_`.

## 10. Agent Runner Protocol (Coding Agent Integration)

This section defines Symphony's language-neutral responsibilities when integrating a Codex
app-server. The Codex app-server protocol for the targeted Codex version is the source of truth for
protocol schemas, message payloads, transport framing, and method names.

Protocol source of truth:

- Implementations MUST send messages that are valid for the targeted Codex app-server version.
- Implementations MUST consult the targeted Codex app-server documentation or generated schema
  instead of treating this specification as a protocol schema.
- If this specification appears to conflict with the targeted Codex app-server protocol, the Codex
  protocol controls protocol shape and transport behavior.
- Symphony-specific requirements in this section still control orchestration behavior, workspace
  selection, prompt construction, continuation handling, and observability extraction.

### 10.1 Launch Contract

Subprocess launch parameters:

- Command: `codex.command`
- Working directory: workspace path
- Transport/framing: the protocol transport required by the targeted Codex app-server version

Notes:

- The default command is `codex app-server`.
- On POSIX systems, `bash -c <codex.command>` is a conforming launch default; a login shell is not.
- On non-POSIX systems, process launch behavior is implementation-defined and MUST be documented.
- Model, reasoning effort, approval policy, sandbox policy, cwd, prompt input, and OPTIONAL tool
  declarations are supplied using fields supported by the targeted Codex app-server version.

RECOMMENDED additional process settings:

- Max line size: 10 MB, for safe buffering.

### 10.2 Session Startup Responsibilities

Reference: https://developers.openai.com/codex/app-server/

Startup MUST follow the targeted Codex app-server contract. Symphony additionally requires the
client to:

- Start the app-server subprocess in the per-card workspace.
- Initialize the app-server session using the targeted Codex app-server protocol.
- Create or resume a coding-agent thread according to the targeted protocol.
- Supply the absolute per-card workspace path as the thread/turn working directory wherever the
  targeted protocol accepts cwd.
- Start the first turn with the rendered card prompt.
- Start later in-worker continuation turns on the same live thread with continuation guidance rather
  than resending the original card prompt.
- Supply the implementation's documented model, reasoning effort, approval, and sandbox policy using
  fields supported by the targeted protocol.
- Include card-identifying metadata, such as `<card.identifier>: <card.title>`, when the targeted
  protocol supports turn or session titles.
- Advertise implemented client-side tools using the targeted protocol.

For stdio app-server transport, the client MUST:

1. Start `codex app-server` or the configured compatible app-server command.
2. Read and write messages using the framing required by the targeted protocol; current Codex stdio
   app-server versions use newline-delimited JSON messages.
3. Send the targeted protocol's `initialize` request.
4. Send the targeted protocol's `initialized` notification after initialization succeeds.
5. Only then call `thread/start`, `thread/resume`, or the equivalent version-specific thread
   creation/resume method.

If client-side dynamic tools are implemented through Codex app-server experimental APIs, startup
MUST enable the experimental capability required by the targeted protocol, for example
`capabilities.experimentalApi = true` in Codex protocol versions that define that field.

Session identifiers:

- Extract `thread_id` from the thread identity returned by the targeted Codex app-server protocol.
- Extract `turn_id` from each turn identity returned by the targeted Codex app-server protocol.
- Emit `session_id = "<thread_id>-<turn_id>"`
- Reuse the same `thread_id` for all continuation turns inside one worker run.

### 10.3 Streaming Turn Processing

The client processes app-server updates according to the targeted Codex app-server protocol until
the active turn terminates.

Completion conditions:

- Targeted-protocol turn completion signal -> success
- Targeted-protocol turn failure signal -> failure
- Targeted-protocol turn cancellation signal -> failure
- turn stream silence timeout (`turn_timeout_ms`) -> failure
- subprocess exit -> failure

Failure results MAY include a structured failure category and an optional earliest retry time. The
Codex adapter MUST derive the usage-limit category only from the targeted protocol's exact
structured `usageLimitExceeded` value. It MUST use the documented turn-error message for visible
reason text and MUST NOT copy raw error details, account payloads, or rate-limit payloads into that
result.

Continuation processing:

- If the worker decides to continue after a successful turn, it SHOULD start another turn on the same
  live thread using the targeted protocol.
- The app-server subprocess SHOULD remain alive across those continuation turns and be stopped only
  when the worker run is ending.

Transport handling requirements:

- Follow the transport and framing rules of the targeted Codex app-server version.
- For stdio-based transports, keep protocol stream handling separate from diagnostic stderr handling
  unless the targeted protocol specifies otherwise.

### 10.4 Emitted Runtime Events (Upstream to Orchestrator)

The app-server client emits structured events to the orchestrator callback. Each event SHOULD
include:

- `event` (enum/string)
- `timestamp` (UTC timestamp)
- `codex_app_server_pid` (if available)
- `worker_identity` for all worker-originated events
- OPTIONAL `usage` map (token counts)
- payload fields as needed

Worker-originated event handling requirements:

- Events from a worker MUST include the orchestrator-generated worker identity assigned before spawn.
- The orchestrator MUST validate worker identity before mutating running state, session metadata,
  token counters, rate-limit snapshots, stall timestamps, retry state, or running card snapshots.
- Events for ignored, missing, or stale worker identities MUST be logged at debug level and ignored.

Important emitted events include, for example:

- `session_started`
- `startup_failed`
- `turn_completed`
- `turn_failed`
- `turn_cancelled`
- `turn_ended_with_error`
- `turn_input_required`
- `approval_auto_approved`
- `unsupported_tool_call`
- `notification`
- `other_message`
- `malformed`

### 10.5 Approval, Tool Calls, and User Input Policy

Model, reasoning, approval, sandbox, and user-input behavior is implementation-defined.

Policy requirements:

- Each implementation MUST document its chosen approval, sandbox, and operator-confirmation posture.
- Approval requests and user-input-required events MUST NOT leave a run stalled indefinitely.
- An implementation MAY either satisfy them, surface them to an operator, auto-resolve them, or fail
  the run according to its documented policy.

Example high-trust behavior:

- Auto-approve command execution approvals for the session.
- Auto-approve file-change approvals for the session.
- Treat user-input-required turns as hard failure.

This Java implementation's documented posture:

- Command execution approval requests are auto-approved for the session.
- File change approval requests are auto-approved for the session.
- Permission escalation approval requests are cancelled; the configured sandbox policy stays in
  effect.
- Tool user-input requests and MCP elicitation requests are answered immediately with empty
  answers so the turn continues without an operator instead of failing the run.
- Other unsupported server-initiated requests receive a protocol method-not-found error and the
  session continues.

Unsupported dynamic tool calls:

- Supported dynamic tool calls that are explicitly implemented and advertised by the runtime SHOULD
  be handled according to their extension contract.
- If the agent requests a dynamic tool call that is not supported, return a tool failure response
  using the targeted protocol and continue the session.
- This prevents the session from stalling on unsupported tool execution paths.

Optional client-side tool extension:

- An implementation MAY expose a limited set of client-side tools to the app-server session.
- Current standardized optional tool: `trello_rest`.
- If implemented, supported tools SHOULD be advertised to the app-server session during startup
  using the protocol mechanism supported by the targeted Codex app-server version.
- If implemented using Codex app-server dynamic tools, the implementation MUST enable the targeted
  protocol's experimental API capability and advertise the tool through `dynamicTools` or the
  equivalent version-specific mechanism.
- Unsupported tool names SHOULD still return a failure result using the targeted protocol and
  continue the session.
- When Trello tool operations are enabled, the implementation MUST enforce `trello_tools` policy
  before executing the request.

`trello_rest` extension contract:

- Purpose: execute a Trello REST API request using Symphony's configured Trello auth for the current
  session.
- Availability: only meaningful when `tracker.kind == "trello"` and valid Trello auth is
  configured.
- Trello Automation/Butler is not required for this tool.
- Trello Workflow Conformance, defined in Section 11.6, requires this tool or an equivalent
  write-capable Trello tool when workflows expect the agent to perform Trello handoff writes.
- Preferred input shape:

  ```json
  {
    "method": "GET",
    "path": "cards/{cardId}",
    "query": {
      "fields": "name,desc,idList,closed,labels,dateLastActivity"
    },
    "body": {
      "optional": "json object for write requests"
    }
  }
  ```

- `method` MUST be a non-empty string.
- `method` SHOULD be one of `GET`, `POST`, `PUT`, or `DELETE`.
- `path` MUST be a non-empty string.
- `path` MUST be a Trello API path relative to `tracker.endpoint`, without a leading slash.
- `path` MUST NOT be a full URL, scheme-relative URL, absolute path, or contain `.` / `..` path
  traversal segments.
- `path` MUST NOT contain a query string or fragment; callers MUST use `query` for query parameters.
- Implementations MUST construct the request URL by appending the validated path under
  `tracker.endpoint`'s path prefix, preserving the `/1` prefix in the default endpoint.
- `query` is OPTIONAL and, when present, MUST be a JSON object.
- `body` is OPTIONAL and, when present, SHOULD be a JSON object unless the implementation explicitly
  supports another Trello request body shape.
- The implementation MUST inject Trello auth from the active Symphony workflow/runtime config.
- The coding agent MUST NOT be required to read raw Trello tokens from disk.
- The tool MUST reject requests whose `query`, `body`, or implementation-supported headers contain
  Trello authentication material, including `key`, `token`, `oauth_consumer_key`, `oauth_token`, or
  equivalent auth fields. The runtime is solely responsible for injecting Trello auth.
- The Trello tool execution context MUST include the current Trello card ID and resolved board ID
  from the active worker session. For current-card-scoped operations, the tool MUST compare requested
  card IDs against this session context and reject requests targeting any other card unless an
  explicit allowlist permits broader access.
- If `trello_tools.enabled == false`, implementations SHOULD NOT advertise `trello_rest`; any direct
  invocation MUST fail with a structured disabled-tool error.
- The tool MUST execute one Trello HTTP operation per tool call.
- Multipart attachment uploads are out of scope unless an implementation explicitly documents
  support for them within Trello Free-plan attachment limits.
- Implementations SHOULD restrict the allowed path/method combinations to the current configured
  board and its cards unless they intentionally document broader access.
- Implementations SHOULD disallow token, member account, organization-wide, enterprise, and
  destructive `DELETE` operations by default unless explicitly enabled by documented policy.
- Write-capable operations MUST require `trello_tools.allow_writes == true`.
- Move operations MUST be limited to the configured board and the configured move allowlist.
- Comment, checklist, and URL attachment writes MUST respect the corresponding `trello_tools`
  allow flags.
- For write-capable operations, implementations SHOULD prefer typed high-level tools, for example
  `trello_add_comment`, `trello_upsert_workpad`, `trello_move_current_card`,
  `trello_update_blocker_recheck_status`, `trello_upsert_checklist_item`, and
  `trello_add_url_attachment`. The Java implementation also ships the opt-in
  `trello_create_follow_up_card` tool defined in Section 11.7.
- Implementations MAY ship only a subset of typed high-level tools when generated or documented
  workflows need only that subset. Unsupported tool names still MUST return a structured tool
  failure instead of stalling the session.
- Java implementation extension: each typed tool validates the call's `arguments` against the same
  JSON Schema object it advertises as `inputSchema`. Validation runs after the unsupported-tool,
  `trello_tools.enabled`, `trello_tools.allow_writes`, current-card checks, and per-tool allow
  flags. It runs before other per-tool policy checks or tracker requests. Arguments that are not a
  JSON object, omit a required property, use a wrong JSON type or `null`, use an empty string, use a
  value outside an `enum`, or contain a property the schema does not declare MUST fail with error
  code `invalid_tool_arguments`. A required string that contains only whitespace fails with the
  same code. The message names the argument location, the violated rule, and, for an undeclared
  property, that property's name. It MUST NOT contain the supplied value. Trello policy,
  control-character rules, attachment URL policy, move allowlists, and managed-workpad rules remain
  implementation checks after schema validation.
- A Trello workpad tool, when implemented, SHOULD maintain one current-card comment whose text starts
  with `## Codex Workpad`, update that comment instead of creating duplicate progress comments, and
  fail visibly if the existing workpad cannot be updated.
- When a workpad upsert finds more than one workpad comment, the implementation SHOULD update one
  authoritative workpad first and report the duplicate cleanup outcome in the tool result. Deleting
  the duplicate comments needs `trello_tools.allow_destructive_operations`; without that opt-in the
  updated workpad text SHOULD make the required manual cleanup visible on the card.
- Java implementation extension: every Trello comment that Symphony creates or updates ends with one
  human-readable attribution footer. The footer is the comment's final Markdown paragraph and is
  exactly `_Written by Symphony_`, or `_Written by Symphony · <detail>_` when a managed-comment family
  needs one line of extra visible identity. Exact `Managed by Symphony` footers remain a supported
  read format for existing comments and follow-up relationships. New writes use `Written by Symphony`;
  unchanged historical content is not rewritten solely to change the label. This applies to
  `trello_add_comment` handoff comments, the
  Codex workpad, the blocker-recheck status, and the prerequisite status comment. Comment-writing tools
  MUST remove footers that the agent supplied at the end of its text and append exactly one canonical
  footer. Text without a body besides the footer MUST be rejected before mutation. The footer MUST
  NOT contain raw HTML, opaque markers, credentials, private paths, or account names.
- The attribution footer identifies authorship for board users; it MUST NOT grant ownership. Each
  update or delete path MUST still prove that a comment belongs to its own managed family, such as
  the workpad heading, the prerequisite-status heading, or the blocker-recheck link, before changing
  it. A comment that only carries the plain footer, copies footer text, or has a malformed or
  misplaced footer MUST stay an ordinary comment for every family it does not otherwise belong to.
  Ordinary user comments MUST NOT receive the footer automatically.
- Comments written before the footer existed gain it only when their owning path changes their
  visible content. An owning path that compares the current text with its desired state MUST ignore
  a missing or present footer, so an unchanged legacy comment is not rewritten only to add it.
  Implementations MUST NOT bulk-rewrite historical comments to add the footer.
- The Java implementation exposes `trello_update_blocker_recheck_status` for a generated-workflow
  stale-blocker recheck. Its `status` is `checking` or `resumed`. The tool reads a deep current-card
  comment window and classifies only the newest ordinary comment after excluding the Codex workpad,
  Symphony-managed prerequisite comments, and exact canonical blocker-recheck comments. A canonical
  blocker-recheck comment ends with the exact human-readable `Written by Symphony` Markdown footer
  whose detail is a link to the qualifying comment action on the current Trello card. Similar
  visible text, a malformed link, or a link to another card remains ordinary. A blocker handoff
  added through `trello_add_comment` carries the plain footer and remains an ordinary comment for
  this classification. The tool MUST NOT scan past a newer ordinary human comment.
- That newest ordinary comment is a blocker handoff only when its first non-blank line starts with
  `Blocked:` or `Blocked by ...`, matched without case sensitivity. An ordinary discussion that only
  contains the word `blocked` MUST NOT qualify.
- `checking` creates or updates one managed blocker-recheck comment and binds it to the qualifying
  blocker comment action. A repeated `checking` call for that same action is idempotent. A managed
  `resumed` state for the same blocker MUST NOT regress on a continuation or retry. A newer qualifying
  blocker action MUST re-enter `checking` on the same managed comment.
- The rendered prompt's recent-comment window MUST NOT determine whether a stale blocker exists. When
  the recheck tool is advertised, the workflow MUST call `checking` before testing for a blocker or making another Codex-requested
  Trello write, so the tool can classify its deep current-card comment window. A no-blocker result
  MUST create no managed status. When a blocker qualifies, it is the comment being rechecked and MUST
  remain unchanged; `checking` creates or updates a separate Symphony-managed status. The absence of
  an existing managed recheck comment MUST NOT suppress that call. A configured automatic
  pre-dispatch move MAY occur before the Codex session starts.
  When the tool is unavailable, its status-write prerequisite does not apply. This does not establish
  that no blocker exists; preserve known blockers and use the configured tool-disabled handoff path.
- If the initial `checking` call returns a tool failure, including a refresh failure or missing-card
  result, the workflow MUST stop that attempt without testing the blocker, calling `resumed`, or
  requesting another Trello write. It MUST report the failure in the final response and begin the next
  dispatched retry with `checking` again. It MUST NOT use the ordinary blocked handoff after this
  failure because its comment, workpad, or move would violate the required write ordering.
- `resumed` MUST fail unless the newest ordinary comment is the qualifying blocker handoff and that
  action-bound recheck episode has first entered managed `checking`. Retrying an already managed
  `resumed` state for the same blocker action MUST succeed idempotently and stay resumed. Only the
  workflow's successful semantic recheck may make the first `resumed` request. A failed or
  still-blocked not-yet-resumed episode MUST remain in `checking`; an already-resumed episode retains
  its last-confirmed state until a newer qualifying blocker action starts a new episode. The resumed
  message is `No longer blocked; working on <short task summary>.`
- If a `resumed` request returns any tool failure, including a stale, not-started, refresh-failure,
  or missing-card result, the workflow MUST stop that attempt without claiming resumed work, using
  the ordinary blocked handoff, or requesting another Trello write. It MUST report the failure in
  the final response and begin the next dispatched retry with `checking` again. A stale result means
  the newly qualifying blocker MUST enter its own `checking` episode before it can resume.
- Repeated pickup and retry MUST NOT create blocker-recheck comment spam. If several exact managed
  comments exist, the newest addressable one is authoritative. Duplicate deletion requires
  `trello_tools.allow_destructive_operations`; without it, the authoritative comment MUST show
  manual-cleanup guidance. A full fetched window with no managed footer MUST fail closed instead of
  creating a status that could duplicate an older comment outside the fetched window.
- While a structured Codex usage-limit pause is active, implementations MAY maintain a bounded,
  marker-delimited section in the authoritative workpad with the clean error message, next attempt
  time, and rechecking state. This update MUST preserve non-managed workpad text, obey comment-write
  and destructive-operation policy, and use the normal full-window and duplicate-workpad safety
  rules. An agent-proposed workpad body containing either managed marker MUST be rejected with a
  structured failure before cleanup-note stripping, normalization, or tracker I/O; agents cannot
  create, replace, or remove this Symphony-owned section. Before any workpad mutation,
  implementations MUST inspect every fetched duplicate workpad. Unbalanced or nested markers, or
  more than one balanced section in one workpad, MUST be treated as malformed; managed sections in
  more than one workpad MUST be treated as ambiguous. Both states MUST fail closed without changing
  or deleting any comment. When exactly one older, non-authoritative duplicate owns the section,
  destructive consolidation MUST copy it onto the authoritative workpad before deleting its former
  owner. If destructive cleanup is disabled, or deletion of that owner fails, the operation MUST
  report failure rather than claim safe ownership. Agent and orchestrator workpad updates for the
  same card MUST serialize their complete fetch-and-write sequences so one update cannot erase the
  other's newer text. A managed duplicate-workpad cleanup notice MUST remain idempotent across
  repeated state updates.
  Failure to update this optional visible section MUST NOT clear or bypass the dispatch pause. Failed
  removals SHOULD retain capped, expiring cleanup ownership with retry delay. Cleanup MUST remove
  every observed owned occurrence or report failure so ownership remains eligible for retry. After
  restart, an implementation that encounters its stale managed marker in the normal prompt refresh
  SHOULD remove it before dispatch, subject to the same comment-write policy.
- Trello-visible status, workpad, handoff, and blocker text SHOULD be sufficient for a Trello board
  user who does not have shell or host access to understand why a card is waiting, blocked, or not
  moving. Local logs and diagnostics MAY include equivalent operator detail, but they MUST NOT be the
  only place where a board user can learn the actionable reason.
- If writes are exposed through generic `trello_rest`, the implementation MUST classify each write
  request before execution and enforce the same policy as the corresponding high-level operation. If
  a write request cannot be safely classified, it MUST fail with a structured policy error.
- A request that is valid Trello API syntax but violates local `trello_tools` policy MUST return
  `success=false` with a structured policy error.
- Tool result semantics:
  - HTTP 2xx -> `success=true`
  - HTTP non-2xx -> `success=false`, preserving status code and response body when safe
  - invalid input, missing auth, unsupported path/method, or transport failure -> `success=false`
    with an error payload
- Return the Trello response or error payload as structured tool output that the model can inspect
  in-session.

User-input-required policy:

- Implementations MUST document how targeted-protocol user-input-required signals are handled.
- A run MUST NOT stall indefinitely waiting for user input.
- A conforming implementation MAY fail the run, surface the request to an operator, satisfy it
  through an approved operator channel, or auto-resolve it according to its documented policy.
- The example high-trust behavior above fails user-input-required turns immediately.

### 10.6 Timeouts and Error Mapping

Timeouts:

- `codex.read_timeout_ms`: request/response timeout during startup and sync requests. The
  `thread/start` request of a sandboxed session MUST wait at least 60 seconds, because Codex checks
  the protected paths in separate sandboxed processes before it answers
- `codex.turn_timeout_ms`: maximum silence interval while a turn stream is active; each
  app-server output resets it, so it is not a total turn runtime cap
- `codex.stall_timeout_ms`: enforced by orchestrator based on event inactivity

Error mapping (RECOMMENDED normalized categories):

- `codex_not_found`
- `invalid_workspace_cwd`
- `response_timeout`
- `turn_timeout`
- `process_exit`
- `response_error`
- `turn_failed`
- `turn_cancelled`
- `turn_input_required`
- `codex_protocol_error`
- `codex_permissions_unavailable`: the protected paths, workspace and sandbox policy cannot be combined
  into an enforceable permission profile

### 10.7 Agent Runner Contract

The `Agent Runner` wraps workspace + prompt + app-server client.

Behavior:

1. Create/reuse workspace for card.
2. Build prompt from workflow template.
3. Start app-server session.
4. Forward app-server events to orchestrator.
5. On any error, fail the worker attempt. The orchestrator will retry.

Note:

- Workspaces are intentionally preserved after successful runs.

## 11. Tracker Integration Contract (Trello-Compatible)

### 11.1 REQUIRED Operations

An implementation MUST support these tracker adapter operations:

1. `fetch_candidate_cards()`
   - Return cards in configured active states/list IDs for a configured Trello board.

2. `fetch_terminal_cards()`
   - Return cards in configured terminal states/list IDs for startup cleanup.
   - Include archived cards, archived-list cards, and archived-board cards when those normalized
     states are terminal.

3. `fetch_card_states_by_ids(card_ids)`
   - Used for active-run reconciliation and retry-time checks.
   - Returns normalized cards when found.
   - For per-card not-found/deleted results, implementations SHOULD return a typed per-card missing
     result rather than failing the entire batch when possible.

Compatibility note:

- Implementations MAY expose deprecated aliases named `fetch_candidate_issues`,
  `fetch_issues_by_states`, and `fetch_issue_states_by_ids`, but their semantics MUST be Trello
  card semantics when `tracker.kind == "trello"`.

### 11.2 Query Semantics (Trello)

Trello-specific requirements for `tracker.kind == "trello"`:

- `tracker.kind == "trello"`
- REST endpoint default `https://api.trello.com/1`
- Auth uses `tracker.api_key` and `tracker.api_token`
- Auth MUST NOT be logged
- Auth SHOULD use the Trello-supported `Authorization` header format:
  - `Authorization: OAuth oauth_consumer_key="<api_key>", oauth_token="<api_token>"`
- Implementations MAY use Trello's documented `key=<api_key>` and `token=<api_token>` query
  parameters when necessary, but request URLs MUST be redacted before logging.
- `tracker.board_id` maps to the configured Trello board and is resolved to the board ID returned by
  Trello
- Candidate card fetch uses the configured board and the active selection rules in Section 8.2
- State refresh by ID uses Trello card IDs and resolves each card's current board ID, list name, and
  list archived state
- Startup terminal cleanup fetches cards matching the terminal selection rules in Section 8.2,
  archived cards, cards in archived lists, and cards in archived boards when those normalized states
  are terminal
- Network timeout default: `30000 ms`
- The adapter MUST account for documented Trello API rate limits and `429` responses
- The adapter SHOULD enforce local rate limiting with separate buckets for Trello's documented
  limits:
  - API key: 300 requests per 10 seconds
  - API token: 100 requests per 10 seconds
- The adapter SHOULD use bounded exponential backoff with jitter for retryable Trello transport
  errors and `429` responses
- The adapter SHOULD honor response retry hints such as `Retry-After` if Trello provides them
  - This Java implementation honors `Retry-After` in seconds and as an HTTP date and bounds it at
    `30000 ms`, the same bound as the slowed poll interval in Section 8.1. A longer value is
    treated as `30000 ms`, a past date as no wait, and an unparseable value as a missing header.
- The adapter SHOULD make every `429` response and its `Retry-After` deadline available to poll
  scheduling (Section 8.1), including responses that a retry recovered from.
- The adapter MUST NOT automatically retry tracker write requests. A lost response after Trello
  applied a write would repeat it, for example by posting a duplicate comment.
- The adapter SHOULD avoid unnecessary `/1/members/` calls because member-related endpoints can be
  more constrained than board/card reads

Recommended Trello API access pattern:

1. Fetch the configured board with at least `id`, `name`, and `closed`, and store the returned `id` as
   the resolved configured board ID.
2. Fetch board lists with `filter=all` and fields such as `id`, `name`, `closed`, and `pos`.
3. Build `list_id -> list` mapping from the fetched lists.
4. Fetch open board cards from the configured board for candidate dispatch.
5. Normalize each card and attach its current list metadata as `state`, `list_name`, `list_closed`,
   `state_source`, and `board_id`.
6. Filter candidate cards using `tracker.active_list_ids` as authoritative for list-backed open
   cards when configured, otherwise using `tracker.active_states`.
7. Fetch archived board cards only when needed for terminal cleanup or state reconciliation.
8. For individual card refresh, fetch the card with `idBoard` and its list, or maintain a fresh enough
   list mapping, to normalize the current state accurately and reject cards that moved to another board.

Recommended `fetch_terminal_cards()` strategy:

1. Fetch the configured board metadata.
2. Fetch all board lists with `filter=all`.
3. Fetch board cards using a filter that includes archived cards. Trello's REST API calls archived
   cards `closed`.
4. For terminal list IDs and archived lists, fetch list cards when needed to avoid missing open cards
   in terminal or archived lists.
5. Normalize all results through the same card normalization pipeline and de-duplicate by Trello card
   ID.

Important:

- Trello REST payload shapes and available fields can drift. Keep request construction isolated and
  test the exact fields REQUIRED by this specification.
- Trello card `closed` only means the card itself is archived; archived lists and boards must be
  handled separately.
- A non-Trello implementation MAY change transport details, but the normalized outputs MUST match
  the domain model in Section 4.

### 11.3 Normalization Rules

Candidate card normalization SHOULD produce fields listed in Section 4.1.1.

Additional normalization details:

- Trello `id` -> `id`
- Trello `name` -> `title`
- Trello `desc` -> `description`
- Trello `idList` -> `list_id`
- Trello list name -> `list_name`
- Trello list name -> `state` when card, list, and board are all open
- Trello `closed == true` on the card -> `state = "Archived"` and `state_source = "card_closed"`
- Trello list `closed == true` and card `closed == false` -> `state = "ArchivedList"` and
  `state_source = "list_closed"`
- Trello board `closed == true` -> `state = "ArchivedBoard"` and `state_source = "board_closed"`
- Deleted or not-found card in a per-card lookup -> typed missing/deleted result; if normalized as a
  card snapshot, use `state = "Deleted"` and `state_source = "deleted"`
- Trello `shortLink` -> `short_link`
- Trello `shortUrl` -> `short_url`
- Trello `idShort` -> `id_short`
- Trello `url` -> `url`
- Trello `dateLastActivity` -> `updated_at`
- Trello `due` -> `due_at`
- Trello `dueComplete` -> `due_complete`
- Trello `pos` -> `position`
- `labels` -> lowercase strings
  - Prefer label `name` when present.
  - Fall back to label color/name conventions only if documented.
- `label_ids` -> Trello label IDs when available.
- `priority` -> integer from configured `tracker.priority_labels`, using the best/highest priority
  label match.
- `created_at` -> derived from Trello ObjectId timestamp when possible, otherwise null.
- A malformed `idShort` (not a whole number), `dateLastActivity`, `due`, or comment `date` (not an
  ISO-8601 instant), or `pos` (not a decimal number) fails normalization of that card with
  `trello_unknown_payload`. A blank date counts as no date, but a blank `pos` is malformed.
- `fetch_candidate_cards()` and `fetch_terminal_cards()` MUST skip a card that fails normalization, log
  its card ID and the error code as a warning, and return the other cards. A failed Trello request, or
  a response that is not a list of card objects, still fails the whole fetch.
- `blocked_by` -> empty by default unless populated by the Trello prerequisite checklist convention.

### 11.4 Trello Prerequisite Checklist Convention

The Java Trello implementation supports a Trello Free-compatible prerequisite convention using
normal Trello checklists. Checklist names are display-only; users may name the checklist `Must finish
first`, `Prerequisites`, or anything else.

For each non-blank checklist item, after trimming leading and trailing whitespace:

- An exact prerequisite item is exactly one Trello card reference, such as a full
  `https://trello.com/c/<shortLink>` card URL, a 24-character Trello card ID, or an 8-to-24
  character alphanumeric Trello short link containing at least one digit.
- An ordinary reference item uses Markdown link syntax around the Trello card URL, such as
  `related to [the API card](https://trello.com/c/abc123)`.
- An ambiguous item contains a bare Trello card URL with surrounding text or malformed Markdown, such
  as `Wait for https://trello.com/c/abc123` or `refs: https://trello.com/c/abc123`.
- An ordinary non-reference item contains no Trello card reference.

A checklist is a prerequisite checklist when every non-blank item is an exact prerequisite item. The
current Trello card MUST be treated as blocked until every referenced Trello card is terminal under
the workflow terminal-state model. Multiple prerequisite checklists on one Trello card are unioned
and duplicate references are deduplicated for lookup and display.

A checklist is an ambiguous prerequisite checklist when it contains any ambiguous item, or when exact
prerequisite items are mixed with any ordinary item or Markdown ordinary-reference item. Ambiguous
checklists MUST block dispatch safely. Trello-visible waiting guidance MUST explain how to fix the
checklist by making prerequisite checklist items exactly one bare Trello card reference each, moving
notes to a separate checklist, or using Markdown links for non-prerequisite references.

Ordinary checklists do not populate `blocked_by`. Markdown Trello card links, description links,
Trello comments, and attachment links are included in selected-card prompt context as a missed
dependency safety net, but they MUST NOT become scheduler blockers in this issue.

Before dispatch eligibility is evaluated, the implementation SHOULD refresh referenced card state and
sync prerequisite checklist item completion: terminal referenced cards are checked, unresolved or
non-terminal references are unchecked. Dispatch MUST use live referenced-card state, not the current
manual checklist item state. If checklist sync fails, dispatch remains safe and one managed
Trello-visible waiting status records the sync problem without creating comment spam.

When a skipped Trello card has unresolved, missing, inaccessible, unsupported cross-board, ambiguous,
or sync-failed prerequisites, Symphony MUST update one managed Trello-visible status/workpad comment
or equivalent card-visible surface. Board users MUST NOT need host logs to understand why a Trello
card has not left an active list. In the Java implementation, that status comment starts
with `## Symphony Prerequisite Status` and ends with the `Written by Symphony` attribution footer
from Section 10.5.

Java implementation extension: the candidate poll reads a Trello card's comments for the managed
prerequisite status only when the card is active and in a blocker-enforced state. A card without
waiting prerequisites or prerequisite problems is read only when it has comments. The poll remembers
the result in memory within the card's canonical tracker endpoint and resolved board namespace
only when the comment count and a nonblank last-activity timestamp are available. An incomplete
activity observation invalidates any remembered result and runs a fresh lookup without caching it.
The poll also reads comments again when the namespace or either activity value changes, or after
Symphony attempts a status write, including a write rejected with HTTP 429. Removing prerequisite
checklist items still updates a remembered waiting status to resolved on the next poll.

### 11.5 Error Handling Contract

RECOMMENDED error categories:

- `unsupported_tracker_kind`
- `missing_tracker_api_key`
- `missing_tracker_api_token`
- `missing_tracker_board_id`
- `trello_api_request` (transport failures)
- `trello_api_status` (non-2xx HTTP)
- `trello_api_rate_limited`
- `trello_unknown_payload`
- `trello_missing_list_mapping`
- `trello_unsupported_operation`
- `trello_auth_failed`
- `trello_permission_denied`
- `trello_card_not_found`
- `trello_board_closed`

When an object or list response is expected, JSON `null` bodies and null elements in response lists
MUST produce `trello_unknown_payload` at the response boundary. A null element fails the whole list response.
Per-card lookups report this error for the affected card and preserve successful results for other
cards; candidate and terminal fetches fail as a whole for these invalid list responses.

Orchestrator behavior on tracker errors:

- Candidate fetch failure: log and skip dispatch for this tick.
- Running-state refresh global failure: log and keep active workers running.
- Running-state refresh per-card not-found/deleted result: terminate that worker and clean workspace.
- Startup terminal cleanup failure: log warning and continue startup.

### 11.6 Tracker Writes (Important Boundary)

Symphony does not require first-class tracker write APIs in the orchestrator.

- Card mutations, such as list moves, comments, checklist updates, labels, attachments, and PR
  metadata, are typically handled by the coding agent using tools defined by the workflow prompt.
- Java implementation extension: prerequisite checklist item sync and the managed prerequisite
  waiting status are service-owned tracker writes. They are limited to the documented prerequisite
  convention and do not expose general checklist or comment mutation to Codex.
- The service remains a scheduler/runner and Trello reader, except for workflow-configured pickup
  transitions such as `tracker.in_progress_state`.
- This boundary only limits where card mutation decisions live. It does not require operators to
  infer completion from logs or move cards manually when a workflow is configured with scoped Trello
  write tools.
- Workflow-specific success often means "reached the next handoff state", for example
  `Human Review`, rather than Trello terminal state `Done`.
- The handoff signal is normally produced by the agent, because the agent has the semantic context
  to know whether the requested work is reviewable, blocked, or unsafe to hand off.
- A workflow MAY also configure an initial pickup transition, such as moving a Trello card from
  `Ready for Codex` to `In Progress`, before implementation work starts. This mirrors the original
  Symphony workflow pattern while keeping the mutation decision in `WORKFLOW.md`.
- If the `trello_rest` client-side tool extension is implemented, it is still part of the agent
  toolchain rather than orchestrator business logic.
- Write-capable Trello operations require a token that was authorized with write permission.
- Read-only deployments SHOULD disable write-capable Trello tool operations.

Trello Workflow Conformance:

- Workflows that expect the agent to perform Trello handoff transitions MUST provide a scoped
  Trello client-side tool, MCP tool, or documented equivalent that supports the required writes.
- The configured Trello tool MUST enforce `trello_tools` or a documented equivalent local policy.
- Write-capable workflows MUST support the specific Trello writes they instruct the agent to
  perform. For the recommended workflow in this Java implementation, that means adding a comment to
  the current card, upserting the single `## Codex Workpad` comment, maintaining the managed
  blocker-recheck status when an exact stale blocker handoff qualifies, and moving the current card
  to an allowed board-local list.
- Java implementation extension: every Trello comment Symphony writes ends with the
  `Written by Symphony` attribution footer described in Section 10.5, and the generated workflow and
  shipped Trello skills tell the agent not to write the footer itself.
- Java implementation extension: Trello-facing markdown written by `trello_add_comment` and
  `trello_upsert_workpad` escapes a GitHub issue reference such as `#2076` when it would be the
  first visible text of a paragraph or unordered bullet item. This avoids Trello rendering issue
  references as headings while preserving normal Markdown headings and hashtags later in the same
  line.
- If a workflow instructs the agent to add or update checklist items, labels, URL attachments, PR
  links, or other Trello fields, the implementation MUST provide a scoped tool or documented
  equivalent for those writes before claiming conformance for that workflow.
- Write tools MUST be scoped to the configured board and current card unless an explicit allowlist
  permits broader access. Java implementation extension: `trello_tools.follow_up_cards.enabled` is
  the explicit opt-in that lets `trello_create_follow_up_card` create one new card, and board labels
  for it, on the configured board as defined in Section 11.7.
- Read-only deployments MAY disable write-capable operations, but then the implementation MUST
  document that the agent cannot perform Trello handoff transitions itself.
- When Trello Workflow Conformance is enabled and write-capable operations are enabled, startup
  validation SHOULD verify that the configured token can perform write operations or emit an
  operator-visible warning if capability verification is not possible without side effects.
- Implementations MAY verify write capability using a documented non-destructive check, a dedicated
  test card, or `trello_tools.assume_write_scope=true`.

### 11.7 Trello Follow-Up Card Extension (OPTIONAL)

This Java workflow extension lets the coding agent record useful work it finds outside the current
Trello card's acceptance criteria as a separate actionable Trello card, without expanding the
current card's scope. It works on Trello Free Workspaces with normal cards, lists, labels, URL
attachments, checklists, comments, and descriptions. It MUST NOT depend on Trello Custom Fields,
Advanced Checklists, mirror cards, or another paid Trello feature.

Onboarding and findings policy:

- Interactive guided setup, including board creation and import, MUST explain that Codex can create
  linked cards for out-of-scope findings in the configured destination and that creation does not
  start work. It MUST ask whether to allow this, defaulting to No for a new configuration.
- Same-board reconfiguration MUST show the existing choice and preserve it on Enter, with `[Y/n]` for enabled
  and `[y/N]` for disabled. Non-interactive setup MUST NOT prompt or implicitly enable the feature;
  it MUST preserve same-board choices and default new configurations to disabled.
- Yes MUST enable `follow_up_cards.enabled`, Trello tools, writes, comments, URL attachments, and
  checklists. No MUST disable only follow-up creation. The choice MUST preserve unrelated workflow
  settings, move allowlists, follow-up limits, and destination configuration. The explanation MUST
  name a configured destination that differs from Inbox.
- Forced regeneration for a different board MUST start follow-up creation disabled. Regeneration
  without a resolvable previous board identity MUST also default to disabled. A board's full ID
  and short link MUST count as the same identity. Only the enabled choice changes; permissions,
  move allowlists, limits, and destination settings MUST remain intact. The tool MUST reject a
  destination outside the configured board before writing.
- Agent instructions MUST cover actionable pre-existing bugs, errors, warnings, flaky tests, and
  environment-specific failures discovered during implementation, review, CI inspection, tests, or
  command runs. Problems introduced or worsened by the current change MUST be addressed within
  the current card. A follow-up MUST NOT replace that repair. A remaining pre-existing problem is
  tracked separately after the regression is fixed.
- Before creating a follow-up for a discovered problem, the agent MUST establish that it exists on
  the actual target branch and record the repository, branch, exact commit, and baseline evidence.
  Missing baseline evidence remains a verification gap in the workpad, not a confirmed finding.
- The card MUST be actionable using only its description and the codebase, independently of the
  original session and machine. It MUST include affected paths, trigger, expected and observed
  behavior, reproduction commands, required versions and environment conditions, reproducible
  fixtures, sanitized evidence, scope rationale, completion criteria, and verification commands.
  External links MAY supplement the evidence but MUST NOT replace it. Reproduction limits and
  suspicions MUST be explicit. Improvements without a failing reproduction describe the baseline
  behavior and desired measurable outcome.

`LocalSetupFollowUpCardsTest` and `WorkflowFollowUpCardsSettingsTest` verify the setup choices and
setting preservation. `CodexSkillStructureTest` and `TrelloBoardSetupTest` verify the shipped
follow-up policy. Handoff review verifies the case-specific baseline evidence, regression repair,
and self-contained reproduction and completion criteria in each card; text assertions alone do
not establish those facts.

Tool contract:

- The tool name is `trello_create_follow_up_card`. It is advertised only when `trello_tools.enabled`,
  `trello_tools.allow_writes`, `trello_tools.allow_url_attachments`, `trello_tools.allow_comments`, and
  `trello_tools.follow_up_cards.enabled` are all true.
- Arguments are `title` (one line, at most 200 characters), `description` (Markdown, at most 4000
  characters), `acceptance_criteria` (1 to 10 one-line strings, each at most 300 characters), and
  the optional `relationship`, default `related`. The input schema and the tool MUST reject other
  arguments, so the agent cannot name a card ID, list ID, board, or label.
- Invalid arguments, including control characters, a multi-line title, or a description line that
  starts with `_Written by Symphony` or `_Managed by Symphony`, MUST fail with a structured error
  before any Trello request.
- The source card is the current worker session's card. All reads and writes MUST stay on the
  configured board, except that the archived-card lookup below MAY read a linked card to learn which
  board it is on. It MUST ignore a card on another board.
- The tool requires `trello_tools.allow_url_attachments` and `trello_tools.allow_comments`. The two prerequisite relationships also
  require `trello_tools.allow_checklists`. A disabled permission MUST fail before any Trello request.
- The destination is the open list selected by `follow_up_cards.list_id` or, when unset,
  `follow_up_cards.list_name`. A missing list, a name that matches more than one open list, or a
  list that is active or terminal under the tracker configuration MUST fail before any write. This
  keeps follow-up cards out of dispatch until a person moves them.
- The tool MUST NOT delete or archive cards, comments, labels, attachments, or checklists.

Created card:

- The new card is placed at the bottom of the destination list. Its name is `title`. Its
  description is the agent description, an `## Acceptance criteria` section with one bullet per
  criterion, and the Symphony metadata footer as the last paragraph. Agent-supplied Markdown follows
  the GitHub issue-number escaping rule from Section 11.6.
- The card gets the `follow_up_cards.label` label unless that value is empty, plus the configured
  relationship label for its relationship. A missing label is created on the configured board.
  Labels are visual helpers only; implementations MUST NOT read relationship meaning from labels.
- The new card gets a URL attachment to the source card, and the source card gets a URL attachment
  to the new card, so each card shows a visible link to the other.

Relationship convention:

- The metadata footer is the accepted explicit convention for follow-up relationships. It is the
  exact last paragraph of the follow-up card description:
  `_Written by Symphony · Follow-up of [the source card](https://trello.com/c/<shortLink>) · <relationship text>_`.
- `<relationship text>` is exactly one of `Related work, no required order` (`related`),
  `This card must wait for the source card to finish first` (`follow_up_waits_for_current`), or
  `The source card must wait for this card to finish first` (`current_waits_for_follow_up`).
- Implementations MUST assign follow-up relationship meaning only from that exact footer. A Trello
  attachment, a pasted card URL, a manually linked card, a label, or footer text that differs in
  any character is a plain reference. Implementations MUST NOT assume that Trello card links are
  bidirectional.
- The source card's Symphony-managed `Follow-ups` workpad section records every created follow-up
  with its title and the reciprocal footer
  `_Written by Symphony · Follow-up [the follow-up card](https://trello.com/c/<shortLink>) · <source-side relationship text>_`.
  The source-side text is `Related work, no required order.`,
  `The follow-up card must wait for this card to finish first.`, or
  `This card must wait for the follow-up card to finish first.` respectively. Both cards therefore
  retain an explicit relationship record. Attachments alone still carry no relationship meaning.
- The two ordered relationships are true prerequisites and MUST use the Trello prerequisite
  checklist convention from Section 11.4 with a checklist named `Must finish first`:
  `follow_up_waits_for_current` adds the source card URL as an exact item on the follow-up card, and
  `current_waits_for_follow_up` adds the follow-up card URL as an exact item on the source card. A
  related follow-up gets no prerequisite checklist.
- An existing `Must finish first` item keeps its checkmark, because prerequisite sync owns it. If
  the card that receives the item already has a checklist with that name that holds anything other
  than exact card references, or several checklists with that name, the request MUST fail before
  that card changes instead of making the checklist ambiguous.
- When `follow_up_cards.move_current_card_to_blocked` is true, a `current_waits_for_follow_up`
  request also adds a source-card comment whose first line starts with `Blocked by` and links the
  follow-up card, then moves the source card to `tracker.blocked_state`. Both happen only in the
  call that adds the prerequisite item to the source card, so a retry neither repeats the comment
  nor moves a card that a person has since unblocked. The move MUST pass the same
  board-local move allowlist as `trello_move_current_card`, and the comment needs
  `trello_tools.allow_comments`. A missing `tracker.blocked_state`, a disallowed move, or disabled
  comments MUST fail before any write.

Bounds and idempotency:

- Before creating a card, the tool reads the open cards on the configured board and keeps those
  whose description ends with a metadata footer naming the source card. A card among them whose
  name equals `title` after `normalize_state_name` from Section 4.2 is the existing follow-up. The
  tool MUST NOT create a second card for it. It returns that card and adds any missing label, link,
  or prerequisite item, with the blocked handoff above when it adds the source card's item.
- Duplicate detection also accepts a matching normalized title plus a source-card attachment in
  either direction. When the exact relationship footer is missing or changed, the tool MUST return
  the existing card with relationship `unknown` and `current_card_must_wait=false`. It MUST NOT
  reconstruct a footer, add a prerequisite, move either card, or infer a relationship from the link.
- An existing follow-up with a different relationship MUST fail with a structured conflict error
  without changing either card.
- When no open card is the existing follow-up, the tool MUST look for an archived one before it
  creates a card. It looks up the cards that the source card's URL attachments link to and that are
  not among the open cards. An archived card on the configured board whose name equals `title` after
  `normalize_state_name` is the existing follow-up. The tool MUST return it with the status
  `follow_up_card_archived` and MUST NOT write to Trello, whatever relationship the call asks for.
- The archived-card lookup MUST look up at most 10 cards per call, not counting the client's usual
  retries. It MUST look up links with the attachment name Symphony gives a follow-up with this title
  first. A linked card that is deleted or
  that the token cannot read does not count. Any other failed lookup MUST fail the call before any
  write.
- A new card MUST fail with a structured error when the source card already has
  `max_cards_per_source_card` unfinished follow-up cards, or when the process created
  `max_cards_per_hour` follow-up cards in the last hour. A follow-up is unfinished while it is in
  an open, non-terminal list. The hourly window MAY be process-local.
- Concurrent calls in one process MUST NOT both create a card for the same source card and title.
- Creating labels, cards, links, prerequisite items, comments, and moves is a sequence of separate
  Trello requests. A failure part way MUST be reported as a tool failure. A later call with the same
  title completes the remaining writes through the existing-follow-up path above.

Result and workflow use:

- A successful result reports `status` (`follow_up_card_created`, `follow_up_card_exists`, or
  `follow_up_card_archived`), the follow-up card ID and URL, the destination list name, the
  relationship,
  `current_card_must_wait` and `current_card_moved_to`. A typed relationship also reports the
  follow-up title. A duplicate found only through its title and attachment reports `unknown` and a
  note asking for manual review of its relationship. An archived follow-up reports the relationship
  its footer records, or `unknown` without an exact footer for the source card,
  `current_card_must_wait=false`, the name of its list, and a note that the card is archived.
- Symphony MUST update the managed `Follow-ups` workpad section before reporting a typed follow-up
  that is not archived as successful. A retry repairs a failed workpad write without creating
  another card. Later agent
  workpad updates and Codex usage updates MUST preserve the section. The workpad tool MUST reject
  agent-supplied managed markers. Malformed sections, duplicate workpads, and an existing source
  entry whose relationship footer was edited require manual repair;
  follow-up creation MUST NOT delete comments to repair them.
- Generated workflows SHOULD tell the agent to file out-of-scope work with this tool when it is
  available and to stop and hand off as blocked when the current card must wait. When the tool is unavailable or fails, the agent SHOULD list the follow-up
  work in the workpad or final response instead of expanding the card's scope.

## 12. Prompt Construction and Context Assembly

### 12.1 Inputs

Inputs to prompt rendering:

- `workflow.prompt_template`
- normalized `card` object
- compatibility alias `issue`, pointing to the same normalized card object
- OPTIONAL `attempt` integer, retry/continuation metadata
- Java implementation extension `pull_request_handoff` object (Section 19.6)

### 12.2 Rendering Rules

- Render with strict variable checking.
- Render with strict filter checking.
- Convert card object keys to strings for template compatibility.
- Preserve nested arrays/maps, labels and blockers, so templates can iterate.
- `issue` and `card` MUST be identical by value for prompt rendering.

### 12.3 Retry/Continuation Semantics

`attempt` SHOULD be passed to the template because the workflow prompt can provide different
instructions for:

- first run (`attempt` null or absent)
- continuation run after a successful prior session
- retry after error/timeout/stall

### 12.4 Failure Semantics

If prompt rendering fails:

- Fail the run attempt immediately.
- Let the orchestrator treat it like any other worker failure and decide retry behavior.

## 13. Logging, Status, and Observability

### 13.1 Logging Conventions

REQUIRED context fields for card-related logs:

- `card_id`
- `card_identifier`

REQUIRED context for coding-agent session lifecycle logs:

- `session_id`

Compatibility note:

- Implementations MAY additionally emit `issue_id` and `issue_identifier` aliases for legacy log
  consumers, but `card_id` and `card_identifier` are the Trello-native fields.

Message formatting requirements:

- Use stable `key=value` phrasing.
- Include action outcome (`completed`, `failed`, `retrying`, etc.).
- Include concise failure reason when present.
- Avoid logging large raw payloads unless necessary.
- Avoid logging Trello request URLs when using query-parameter auth.

### 13.2 Logging Outputs and Sinks

The spec does not prescribe where logs are written, such as stderr, file, remote sink, etc.

Requirements:

- Operators MUST be able to see startup/validation/dispatch failures without attaching a debugger.
- Implementations MAY write to one or more sinks.
- If a configured log sink fails, the service SHOULD continue running when possible and emit an
  operator-visible warning through any remaining sink.

### 13.3 Runtime Snapshot / Monitoring Interface (OPTIONAL but RECOMMENDED)

If the implementation exposes a synchronous runtime snapshot for status pages or monitoring, it
SHOULD return:

- `running` (list of running session rows)
- each running row SHOULD include `turn_count`
- `retrying` (list of retry queue rows)
- running and retry rows SHOULD include the Trello card URL when known, preferring the card's short
  URL and falling back to its full URL, so operators can click through to the card; omit or null it
  when neither URL is known
- `routing`
  - `active_lists` (configured active states/lists)
  - `terminal_lists` (configured terminal states/lists)
  - `handoff_lists` (the configured Trello move allowlist from Section 5.3.7)
- `codex_totals`
  - `input_tokens`
  - `output_tokens`
  - `total_tokens`
  - `seconds_running` (aggregate runtime seconds as of snapshot time, including active sessions)
- `rate_limits` (latest coding-agent rate limit payload, if available)
- `dispatch_pause` (`null` while idle, otherwise a stable code plus detection and deadline
  timestamps; it MUST NOT include raw account or provider payloads or the configured command
  string)
- `polling` (`null` before the workflow is loaded, otherwise `configured_interval_ms`,
  `effective_interval_ms`, `slowdown_reason` (`null` or the stable code `trello_rate_limited`),
  and `last_rate_limited_at` (`null` until Trello first answers `429`))

RECOMMENDED snapshot error modes:

- `timeout`
- `unavailable`

### 13.4 OPTIONAL Human-Readable Status Surface

A human-readable status surface, terminal output, status page, etc., is OPTIONAL and
implementation-defined.

If present, it SHOULD draw from orchestrator state/metrics only and MUST NOT be REQUIRED for
correctness.

### 13.5 Session Metrics and Token Accounting

Token accounting rules:

- Agent events can include token counts in multiple payload shapes.
- Prefer absolute thread totals when available, such as:
  - `thread/tokenUsage/updated` payloads
  - `total_token_usage` within token-count wrapper events
- Ignore delta-style payloads such as `last_token_usage` for status page/API totals.
- Extract input/output/total token counts leniently from common field names within the selected
  payload.
- For absolute totals, track deltas relative to last reported totals to avoid double-counting.
- Do not treat generic `usage` maps as cumulative totals unless the event type defines them that
  way.
- Accumulate aggregate totals in orchestrator state.

Runtime accounting:

- Runtime SHOULD be reported as a live aggregate at snapshot/render time.
- Implementations MAY maintain a cumulative counter for ended sessions and add active-session
  elapsed time derived from `running` entries, for example `started_at`, when producing a
  snapshot/status view.
- Add run duration seconds to the cumulative ended-session runtime when a session ends, normal exit
  or cancellation/termination.
- Continuous background ticking of runtime totals is not REQUIRED.

Rate-limit tracking:

- Track the latest rate-limit payload seen in any agent update.
- Any human-readable presentation of rate-limit data is implementation-defined.

### 13.6 Humanized Agent Event Summaries (OPTIONAL)

Humanized summaries of raw agent protocol events are OPTIONAL.

If implemented:

- Treat them as observability-only output.
- Do not make orchestrator logic depend on humanized strings.

### 13.7 OPTIONAL HTTP Server Extension

This section defines an OPTIONAL HTTP interface for observability and operational control.

If implemented:

- The HTTP server is an extension and is not REQUIRED for conformance.
- The implementation MAY serve server-rendered HTML or a client-side application for the status page.
- The status page/API MUST be observability/control surfaces only and MUST NOT become REQUIRED for
  orchestrator correctness.
- If the HTTP server binds to a non-loopback interface, operational endpoints such as
  `POST /api/v1/refresh` SHOULD require authentication or be otherwise access-controlled.

Extension config:

- `server.port` (integer, OPTIONAL)
  - Enables the HTTP server extension.
  - `0` requests an ephemeral port for local development and tests.
  - Java-generated workflows use stable positive ports by default so several deployed workflow
    processes can expose predictable status endpoints.
  - CLI `--port` overrides `server.port` when both are present.
- `SYMPHONY_HTTP_PORT` / `QUARKUS_HTTP_PORT` (Java implementation environment extension)
  - Uses Quarkus's normal HTTP port override path.
  - When either external port override is present, it takes precedence over `server.port`.
- `SYMPHONY_AUTOSTART` (Java implementation environment extension)
  - Defaults to `true`.
  - Set to `false` only for tests or embedded/injected service usage where the caller starts the
    orchestrator explicitly.

Enablement (extension):

- Start the HTTP server when a CLI `--port` argument is provided.
- Start or reconfigure the HTTP server through the implementation's host framework when an external
  port override such as `SYMPHONY_HTTP_PORT` or `QUARKUS_HTTP_PORT` is present.
- Start the HTTP server when `server.port` is present in `WORKFLOW.md` front matter.
- The `server` top-level key is owned by this extension.
- Positive `server.port` values bind that port.
- Implementations SHOULD bind loopback by default (`127.0.0.1` or host equivalent) unless explicitly
  configured otherwise.
- Changes to HTTP listener settings, for example `server.port`, do not need to hot-rebind;
  restart-required behavior is conformant.

#### 13.7.1 Human-Readable Status Page (`/`)

- Host a human-readable status page at `/`.
- The returned document SHOULD depict the current state of the system, for example active sessions,
  retry delays, token consumption, runtime totals, recent events, and health/error indicators.
- It is up to the implementation whether this is server-generated HTML or a client-side app that
  consumes the JSON API below.

#### 13.7.2 JSON REST API (`/api/v1/*`)

Provide a JSON REST API under `/api/v1/*` for current runtime state and operational debugging.

Minimum endpoints:

- `GET /api/v1/state`
  - Returns a summary view of the current system state, running sessions, retry queue/delays,
    aggregate token/runtime totals, latest rate limits, and any additional tracked summary fields.
  - Suggested response shape:

    ```json
    {
      "generated_at": "2026-02-24T20:15:30Z",
      "counts": {
        "running": 2,
        "retrying": 1
      },
      "running": [
        {
          "card_id": "000000000000000000000101",
          "card_identifier": "TRELLO-aBcDeFgH",
          "card_url": "https://trello.com/c/SYNTH001",
          "state": "In Progress",
          "session_id": "thread-1-turn-1",
          "turn_count": 7,
          "last_event": "turn_completed",
          "last_message": "",
          "started_at": "2026-02-24T20:10:12Z",
          "last_event_at": "2026-02-24T20:14:59Z",
          "tokens": {
            "input_tokens": 1200,
            "output_tokens": 800,
            "total_tokens": 2000
          }
        }
      ],
      "retrying": [
        {
          "card_id": "000000000000000000000202",
          "card_identifier": "TRELLO-zYxWvUtS",
          "card_url": "https://trello.com/c/SYNTH002",
          "attempt": 3,
          "due_at": "2026-02-24T20:16:00Z",
          "error": "no available orchestrator slots"
        }
      ],
      "codex_totals": {
        "input_tokens": 5000,
        "output_tokens": 2400,
        "total_tokens": 7400,
        "seconds_running": 1834.2
      },
      "dispatch_pause": null,
      "rate_limits": null,
      "polling": {
        "configured_interval_ms": 5000,
        "effective_interval_ms": 20000,
        "slowdown_reason": "trello_rate_limited",
        "last_rate_limited_at": "2026-02-24T20:15:02Z"
      }
    }
    ```

- `GET /api/v1/<card_identifier>`
  - Returns card-specific runtime/debug details for the identified card, including any information
    the implementation tracks that is useful for debugging.
  - Suggested response shape:

    ```json
    {
      "card_identifier": "TRELLO-aBcDeFgH",
      "card_id": "000000000000000000000101",
      "status": "running",
      "workspace": {
        "path": "/tmp/symphony_workspaces/TRELLO-aBcDeFgH"
      },
      "attempts": {
        "restart_count": 1,
        "current_retry_attempt": 2
      },
      "running": {
        "session_id": "thread-1-turn-1",
        "turn_count": 7,
        "state": "In Progress",
        "started_at": "2026-02-24T20:10:12Z",
        "last_event": "notification",
        "last_message": "Working on tests",
        "last_event_at": "2026-02-24T20:14:59Z",
        "tokens": {
          "input_tokens": 1200,
          "output_tokens": 800,
          "total_tokens": 2000
        }
      },
      "retry": null,
      "logs": {
        "codex_session_logs": [
          {
            "label": "latest",
            "path": "/var/log/symphony/codex/TRELLO-aBcDeFgH/latest.log",
            "url": null
          }
        ]
      },
      "recent_events": [
        {
          "at": "2026-02-24T20:14:59Z",
          "event": "notification",
          "message": "Working on tests"
        }
      ],
      "last_error": null,
      "tracked": {}
    }
    ```

  - If the card is unknown to the current in-memory state, return `404` with an error response, for
    example `{"error":{"code":"card_not_found","message":"..."}}`.
  - `card_not_found` SHOULD be reserved for card-details lookups whose path segment is a
    syntactically valid card identifier for this worker; any other unknown local API route SHOULD
    return `404` with one neutral route-miss code such as `not_found`, so a route typo never reads
    as a failed Trello card lookup.

- `GET /api/v1/local-status` (Java implementation extension)
  - Loopback-only worker identity probe used by the managed local lifecycle commands, for example
    `setup-local check`, `start`, and `status`, to verify that the process answering on a port
    manages the expected workflow file and Trello board.
  - Normal `status` evaluates this identity response together with managed PID ownership for each
    selected workflow. It does not use platform service-manager state as a runtime-health signal.
  - Returns the resolved Trello board ID, the configured board id/key, the selected workflow path,
    and the worker process id.
  - Requests from non-loopback clients receive `404` so the endpoint and the local paths it exposes
    are not revealed off-host.

- `POST /api/v1/refresh`
  - Queues an immediate Trello poll + reconciliation cycle, best-effort trigger; implementations
    MAY coalesce repeated requests.
  - Suggested request body: empty body or `{}`.
  - Suggested response (`202 Accepted`) shape:

    ```json
    {
      "queued": true,
      "coalesced": false,
      "requested_at": "2026-02-24T20:15:30Z",
      "operations": ["poll", "reconcile"]
    }
    ```

API design notes:

- The JSON shapes above are the RECOMMENDED baseline for interoperability and debugging ergonomics.
- Implementations MAY add fields, but SHOULD avoid breaking existing fields within a version.
- This Java implementation serializes the `/api/v1/state` HTTP API fields with the snake_case keys
  shown above.
- Endpoints SHOULD be read-only except for operational triggers like `/refresh`.
- Unsupported methods on defined routes SHOULD return `405 Method Not Allowed`.
- API errors SHOULD use a JSON envelope such as `{"error":{"code":"...","message":"..."}}`.
- If the status page is a client-side app, it SHOULD consume this API rather than duplicating state
  logic.

## 14. Failure Model and Recovery Strategy

### 14.1 Failure Classes

1. `Workflow/Config Failures`
   - Missing `WORKFLOW.md`
   - Invalid YAML front matter
   - Unsupported tracker kind or missing Trello credentials/board ID
   - Missing coding-agent executable

2. `Workspace Failures`
   - Workspace directory creation failure
   - Workspace population/synchronization failure, implementation-defined; can come from hooks
   - Invalid workspace path configuration
   - Hook timeout/failure

3. `Agent Session Failures`
   - Startup handshake failure
   - Turn failed/cancelled
   - Turn timeout after `turn_timeout_ms` without app-server output
   - User input requested and handled as failure by the implementation's documented policy
   - Subprocess exit
   - Stalled session, no activity
   - App-server protocol error

4. `Tracker Failures`
   - API transport errors
   - Non-2xx status
   - Rate limits
   - Auth/permission failures
   - Malformed payloads
   - Card not found/deleted
   - Board/list archived or unavailable

5. `Observability Failures`
   - Snapshot timeout
   - Status page render errors
   - Log sink configuration failure

### 14.2 Recovery Behavior

- Dispatch validation failures:
  - Skip new dispatches.
  - Keep service alive.
  - Continue reconciliation where possible.

- Worker failures:
  - Convert to retries with exponential backoff.

- Trello candidate-fetch failures:
  - Skip this tick.
  - Try again on next tick.

- Reconciliation state-refresh failures:
  - Keep current workers when the failure is global.
  - Cleanly stop and cleanup a worker when its specific card is confirmed deleted or terminal.
  - Retry unknown per-card refresh failures on the next tick.

- Trello API rate limits:
  - Back off and retry within configured bounds.
  - If retries are exhausted, surface a tracker failure and let the normal tick/retry path continue.
  - Log a warning that names the current `polling.interval_ms`, the workflow file, and recommends
    increasing the interval when rate limiting happens often, especially with more than 5-10 boards
    sharing one Trello token.
  - Lengthen the effective poll interval and recover after a quiet period as Section 8.1 describes.

- Status page/log failures:
  - Do not crash the orchestrator.

### 14.3 Partial State Recovery (Restart)

Current design is intentionally in-memory for scheduler state.
Restart recovery means the service can resume useful operation by polling Trello state and reusing
preserved workspaces. It does not mean retry timers, running sessions, or live worker state survive
process restart.

After restart:

- No retry timers are restored from prior process memory.
- No running sessions are assumed recoverable.
- Service recovers by:
  - startup terminal workspace cleanup
  - fresh polling of active Trello cards
  - re-dispatching eligible work

Limitations:

- Deleted cards cannot always be discovered from Trello after deletion.
- If deterministic cleanup of deleted-card workspaces is required, implementations SHOULD persist a
  card/workspace index.

### 14.4 Operator Intervention Points

Operators can control behavior by:

- Editing `WORKFLOW.md`, prompt and most runtime settings.
- `WORKFLOW.md` changes are detected and re-applied automatically without restart according to
  Section 6.2.
- Changing card state in Trello:
  - terminal list, archived card, archived list, or archived board -> running session is stopped and
    workspace cleaned when reconciled
  - non-active list -> running session is stopped without cleanup
- Deleting a Trello card:
  - running session is stopped and workspace cleaned when deletion is discovered by per-card lookup
  - queued retry is released and workspace cleaned when deletion is discovered
- Restarting the service for process recovery or deployment, not as the normal path for applying
  workflow config changes.

## 15. Security and Operational Safety

### 15.1 Trust Boundary Assumption

Each implementation defines its own trust boundary.

Operational safety requirements:

- Implementations SHOULD state clearly whether they are intended for trusted environments, more
  restrictive environments, or both.
- Implementations SHOULD state clearly whether they rely on auto-approved actions, operator
  approvals, stricter sandboxing, or some combination of those controls.
- Workspace isolation and path validation are important baseline controls, but they are not a
  substitute for whatever approval and sandbox policy an implementation chooses.

### 15.2 Filesystem Safety Requirements

Mandatory:

- Workspace path MUST remain under configured workspace root.
- Coding-agent cwd MUST be the per-card workspace path for the current run.
- Workspace directory names MUST use sanitized identifiers.

RECOMMENDED additional hardening for deployments:

- Run under a dedicated OS user.
- Restrict workspace root permissions.
- Mount workspace root on a dedicated volume if possible.
- Keep deployed access to existing host paths opt-in. If a deployment supports access to paths
  outside the managed workspace root, operators SHOULD configure explicit allowed host paths rather
  than exposing broad filesystem access by default.

### 15.3 Secret Handling

- Support `$VAR` indirection in workflow config.
- For production deployments, prefer file-backed secret mechanisms over plain service environment
  variables when the host supervisor supports them.
- Do not log Trello API keys, Trello tokens, Codex credentials, or secret env values.
- Validate presence of secrets without printing them.
- Do not place Trello credentials in rendered prompts.
- Client-side Trello tools MUST inject auth internally rather than requiring the agent to read or
  print raw credentials.
- Prefer Trello authorization headers over query-parameter auth when practical.
- If query-parameter auth is used, request URLs MUST be redacted before logging.

### 15.4 Hook Script Safety

Workspace hooks are arbitrary shell scripts from `WORKFLOW.md`.

Implications:

- Hooks are fully trusted configuration.
- Hooks run inside the workspace directory.
- Hook output SHOULD be truncated in logs.
- Hook timeouts are REQUIRED to avoid hanging the orchestrator.

### 15.5 Harness Hardening Guidance

Running Codex agents against repositories, Trello boards, and other inputs that can contain
sensitive data or externally-controlled content can be dangerous. A permissive deployment can lead
to data leaks, destructive mutations, or full machine compromise if the agent is induced to execute
harmful commands or use overly-powerful integrations.

Implementations SHOULD explicitly evaluate their own risk profile and harden the execution harness
where appropriate. This specification intentionally does not mandate a single hardening posture, but
implementations SHOULD NOT assume that Trello card data, repository contents, prompt inputs, or tool
arguments are fully trustworthy just because they originate inside a normal workflow.

Possible hardening measures include:

- Tightening Codex approval and sandbox settings described elsewhere in this specification instead
  of running with a maximally permissive configuration.
- Adding external isolation layers such as OS/container/VM sandboxing, network restrictions, or
  separate credentials beyond the built-in Codex policy controls.
- Filtering which Trello boards, lists, labels, members, or cards are eligible for dispatch so
  untrusted or out-of-scope tasks do not automatically reach the agent.
- Narrowing the `trello_rest` tool so it can only read or mutate data inside the intended board
  scope, rather than exposing general workspace-wide Trello access.
- Disallowing destructive Trello API methods by default.
- Reducing the set of client-side tools, credentials, filesystem paths, and network destinations
  available to the agent to the minimum needed for the workflow.
- Using a dedicated Trello token with the minimum practical scope and membership needed for the
  configured board.

The correct controls are deployment-specific, but implementations SHOULD document them clearly and
treat harness hardening as part of the core safety model rather than an optional afterthought.

## 16. Reference Algorithms (Language-Agnostic)

### 16.1 Service Startup

```text
function start_service():
  configure_logging()
  start_observability_outputs()
  start_workflow_watch(on_change=reload_and_reapply_workflow)

  state = {
    poll_interval_ms: get_config_poll_interval_ms(),
    max_concurrent_agents: get_config_max_concurrent_agents(),
    running: {},
    claimed: set(),
    retry_attempts: {},
    ignored_worker_identities: bounded_set(),
    completed: set(),
    codex_totals: {input_tokens: 0, output_tokens: 0, total_tokens: 0, seconds_running: 0},
    codex_rate_limits: null
  }

  validation = validate_dispatch_config()
  if validation is not ok:
    log_validation_error(validation)
    fail_startup(validation)

  startup_terminal_workspace_cleanup()

  schedule_tick(delay_ms=0)

  event_loop(state)
```

### 16.2 Poll-and-Dispatch Tick

```text
on_tick(state):
  state = reconcile_running_cards(state)

  validation = validate_dispatch_config()
  if validation is not ok:
    log_validation_error(validation)
    notify_observers()
    schedule_tick(state.poll_interval_ms)
    return state

  cards = tracker.fetch_candidate_cards()
  if cards failed:
    log_tracker_error()
    notify_observers()
    schedule_tick(state.poll_interval_ms)
    return state

  for card in sort_for_dispatch(cards):
    if no_available_slots(state):
      break

    if should_dispatch(card, state):
      state = dispatch_card(card, state, attempt=null)

  notify_observers()
  schedule_tick(state.poll_interval_ms)
  return state
```

### 16.3 Reconcile Active Runs

```text
function reconcile_running_cards(state):
  state = reconcile_stalled_runs(state)

  running_ids = keys(state.running)
  if running_ids is empty:
    return state

  refreshed = tracker.fetch_card_states_by_ids(running_ids)
  if refreshed global failure:
    log_debug("keep workers running")
    return state

  for running_id in running_ids:
    result = refreshed.get(running_id)

    if result is missing_or_deleted:
      state = terminate_running_card(
        state, running_id, cleanup_workspace=true, suppress_retry=true
      )
    else if result failed:
      log_debug("keep worker running for unrefreshed card")
    else if is_out_of_configured_board_scope(result.card):
      state = terminate_running_card(
        state, result.card.id, cleanup_workspace=false, suppress_retry=true
      )
    else if is_terminal_card(result.card):
      state = terminate_running_card(
        state, result.card.id, cleanup_workspace=true, suppress_retry=true
      )
    else if is_active_card(result.card):
      state.running[result.card.id].card = result.card
    else:
      state = terminate_running_card(
        state, result.card.id, cleanup_workspace=false, suppress_retry=true
      )

  return state
```

```text
function terminate_running_card(state, card_id, cleanup_workspace, suppress_retry):
  running_entry = state.running.remove(card_id)
  if running_entry is missing:
    return state

  if running_entry.worker_identity is not null:
    state.ignored_worker_identities.add(
      running_entry.worker_identity,
      expires_after=max_worker_shutdown_grace_period()
    )
  kill_worker_best_effort(running_entry.worker_handle)

  if cleanup_workspace:
    workspace_manager.remove_for_identifier_if_present(running_entry.identifier)

  if suppress_retry:
    state.claimed.remove(card_id)
  else:
    tracker.release_from_dispatch_if_needed(running_entry.card)
    state = schedule_retry(state, card_id, next_attempt_from(running_entry), {
      identifier: running_entry.identifier,
      error: "worker terminated"
    })

  return state
```

### 16.4 Dispatch One Card

```text
function dispatch_card(card, state, attempt):
  if card.id in state.claimed or card.id in state.running:
    return state

  state.claimed.add(card.id)
  cancel_retry_timer_if_present(card.id)
  state.retry_attempts.remove(card.id)
  worker_identity = new_unique_worker_identity()

  state.running[card.id] = {
    worker_handle: null,
    monitor_handle: null,
    worker_identity,
    start_status: "pending_spawn",
    identifier: card.identifier,
    card,
    session_id: null,
    codex_app_server_pid: null,
    last_codex_message: null,
    last_codex_event: null,
    last_codex_timestamp: null,
    codex_input_tokens: 0,
    codex_output_tokens: 0,
    codex_total_tokens: 0,
    last_reported_input_tokens: 0,
    last_reported_output_tokens: 0,
    last_reported_total_tokens: 0,
    retry_attempt: normalize_attempt(attempt),
    started_at: now_utc()
  }

  worker = spawn_worker(
    identity=worker_identity,
    fn -> run_agent_attempt(card, attempt, worker_identity, parent_orchestrator_pid) end
  )

  if worker spawn failed:
    state.running.remove(card.id)
    return schedule_retry(state, card.id, next_attempt(attempt), {
      identifier: card.identifier,
      error: "failed to spawn agent"
    })

  state.running[card.id].worker_handle = worker.handle
  state.running[card.id].monitor_handle = worker.monitor_handle
  state.running[card.id].start_status = "running"

  return state
```

### 16.5 Worker Attempt (Workspace + Prompt + Agent)

```text
function run_agent_attempt(card, attempt, worker_identity, orchestrator_channel):
  workspace = workspace_manager.create_for_card(card.identifier)
  if workspace failed:
    fail_worker("workspace error")

  if run_hook("before_run", workspace.path) failed:
    fail_worker("before_run hook error")

  session = app_server.start_session(workspace=workspace.path)
  if session failed:
    run_hook_best_effort("after_run", workspace.path)
    fail_worker("agent session startup error")

  max_turns = config.agent.max_turns
  turn_number = 1

  while true:
    prompt = build_turn_prompt(workflow_template, card, attempt, turn_number, max_turns)
    if prompt failed:
      app_server.stop_session(session)
      run_hook_best_effort("after_run", workspace.path)
      fail_worker("prompt error")

    turn_result = app_server.run_turn(
      session=session,
      prompt=prompt,
      card=card,
      on_message=(msg) -> send(orchestrator_channel, {
        codex_update,
        card.id,
        worker_identity,
        msg
      })
    )

    if turn_result failed:
      app_server.stop_session(session)
      run_hook_best_effort("after_run", workspace.path)
      fail_worker("agent turn error")

    refreshed_card = tracker.fetch_card_states_by_ids([card.id])
    if refreshed_card global failure:
      app_server.stop_session(session)
      run_hook_best_effort("after_run", workspace.path)
      fail_worker("card state refresh error")

    result = refreshed_card.get(card.id)
    if result is missing_or_deleted:
      break

    if result failed:
      app_server.stop_session(session)
      run_hook_best_effort("after_run", workspace.path)
      fail_worker("card state refresh error")

    if result contains card:
      card = result.card

    if is_out_of_configured_board_scope(card):
      break

    if is_terminal_card(card):
      break

    if not is_active_card(card):
      break

    if turn_number >= max_turns:
      break

    turn_number = turn_number + 1

  app_server.stop_session(session)
  run_hook_best_effort("after_run", workspace.path)

  exit_normal()
```

### 16.6 Worker Exit and Retry Handling

```text
function current_running_entry_for_worker_event(card_id, worker_identity, state):
  state.ignored_worker_identities.remove_expired()

  if worker_identity in state.ignored_worker_identities:
    state.ignored_worker_identities.remove(worker_identity)
    return ignored

  running_entry = state.running.get(card_id)
  if running_entry is missing:
    return missing

  if running_entry.worker_identity != worker_identity:
    return stale

  return running_entry
```

```text
on_codex_update(card_id, worker_identity, msg, state):
  running_entry = current_running_entry_for_worker_event(card_id, worker_identity, state)
  if running_entry is ignored or missing or stale:
    log_debug("stale or unknown Codex update ignored")
    return state

  state = apply_codex_update_to_running_entry(state, card_id, msg)
  notify_observers()
  return state
```

```text
on_worker_exit(card_id, worker_identity, reason, state):
  running_entry = current_running_entry_for_worker_event(card_id, worker_identity, state)
  if running_entry is ignored or missing or stale:
    log_debug("stale or unknown worker exit ignored")
    return state

  state.running.remove(card_id)
  state = add_runtime_seconds_to_totals(state, running_entry)

  if reason == normal:
    state.completed.add(card_id)  # bookkeeping only
    state = schedule_retry(state, card_id, 1, {
      identifier: running_entry.identifier,
      delay_type: continuation
    })
  else:
    tracker.release_from_dispatch_if_needed(running_entry.card)
    state = schedule_retry(state, card_id, next_attempt_from(running_entry), {
      identifier: running_entry.identifier,
      error: format("worker exited: %reason")
    })

  notify_observers()
  return state
```

```text
on_retry_timer(card_id, state):
  retry_entry = state.retry_attempts.pop(card_id)
  if missing:
    return state

  refreshed = tracker.fetch_card_states_by_ids([card_id])
  if refreshed global failure:
    return schedule_retry(state, card_id, retry_entry.attempt + 1, {
      identifier: retry_entry.identifier,
      error: "retry card refresh failed"
    })

  result = refreshed.get(card_id)

  if result is missing_or_deleted:
    state.claimed.remove(card_id)
    workspace_manager.remove_for_identifier_if_present(retry_entry.identifier)
    return state

  if result failed:
    return schedule_retry(state, card_id, retry_entry.attempt + 1, {
      identifier: retry_entry.identifier,
      error: "retry card refresh failed"
    })

  card = result.card

  if is_out_of_configured_board_scope(card):
    state.claimed.remove(card_id)
    return state

  if is_terminal_card(card):
    state.claimed.remove(card_id)
    workspace_manager.remove_for_identifier_if_present(card.identifier or retry_entry.identifier)
    return state

  if not is_active_card(card):
    state.claimed.remove(card_id)
    return state

  if not should_dispatch_ignoring_claim(card, state):
    tracker.release_from_dispatch_if_needed(card)
    return schedule_retry(state, card_id, retry_entry.attempt + 1, {
      identifier: card.identifier,
      error: "card is active but not currently dispatch-eligible"
    })

  if available_slots(state) == 0:
    tracker.release_from_dispatch_if_needed(card)
    return schedule_retry(state, card_id, retry_entry.attempt + 1, {
      identifier: card.identifier,
      error: "no available orchestrator slots"
    })

  state.claimed.remove(card_id)
  return dispatch_card(card, state, attempt=retry_entry.attempt)
```

## 17. Test and Validation Matrix

A conforming implementation SHOULD include tests that cover the behaviors defined in this
specification.

Validation profiles:

- `Core Conformance`: deterministic tests REQUIRED for all conforming implementations.
- `Trello Workflow Conformance`: REQUIRED when the workflow expects the agent to perform Trello
  handoff transitions.
- `Extension Conformance`: REQUIRED only for OPTIONAL features that an implementation chooses to
  ship.
- `Real Integration Profile`: environment-dependent smoke/integration checks RECOMMENDED before
  production use.

Unless otherwise noted, Sections 17.1 through 17.7 are `Core Conformance`. Bullets that begin with
`If ... is implemented` are `Extension Conformance`.

For the Java Repository Quality Profile in Section 19.5, the normal formatting and compiler gates
exercise unnamed try-with-resources variables and named-local resources in
`JavaSyntaxCompatibilityTest`; the test verifies resource closure. Formatter updates also verify
that a second formatting pass leaves the source unchanged.

### 17.1 Workflow and Config Parsing

- Workflow file path precedence:
  - explicit runtime path is used when provided
  - cwd default is `WORKFLOW.md` when no explicit runtime path is provided
- Workflow file changes are detected and trigger re-read/re-apply without restart
- Invalid workflow reload keeps last known good effective configuration and emits an
  operator-visible error
- Missing `WORKFLOW.md` returns typed error
- Invalid YAML front matter returns typed error
- Front matter non-map returns typed error
- Empty and comment-only front matter loads as an empty config
- A second YAML document, even empty or after a null first document, returns `workflow_parse_error`
  naming its starting line. The loader, startup configuration read and setup editor share this rule.
  A final document end and markers inside scalar values remain valid.
- Front matter aliases resolve to the anchored scalar, sequence, or map, including anchor names
  containing backslashes or quotes and names that differ from their diagnostic escapes; an undefined alias, an
  alias inside its own anchored node, and alias expansion past the node or character limit return
  `workflow_parse_error`
- A front matter merge key or a key repeated in one map returns `workflow_parse_error` naming the
  key's path
- A front matter tag with a malformed `%` escape and an invalid verbatim tag return
  `workflow_parse_error`, on keys and values, in block and flow style, while valid escapes and
  verbatim tags load
- Config defaults apply when OPTIONAL values are missing
- `tracker.kind` validation enforces currently supported kind (`trello`)
- `tracker.api_key` works, including `$VAR` indirection
- `tracker.api_token` works, including `$VAR` indirection
- File-backed tracker secrets enforce the 65,536-byte limit independently of metadata, accept the
  exact boundary and finite pipe-like content, preserve strict UTF-8 and trailing CR/LF behavior,
  and close streams on success and failure. Overflow returns `secret_file_too_large`; malformed
  UTF-8 and I/O failures return `secret_file_read_error` naming the setting without secret values.
  `ConfigResolverTest` owns controlled zero/understated-size and stream-lifecycle checks plus real
  filesystem byte-boundary checks; `WorkflowConfigPromptTest` owns loaded-workflow secret behavior,
  and `WorkflowLoaderFuzzTest` retains the in-memory secret seam. The byte limit imposes no deadline
  on a pipe with no writer or a stalled producer.
- `$VAR` resolution works for tracker API key, tracker API token, and path values
- A key or token from the shell environment or a dotenv file is refused for a `tracker.endpoint`
  other than the one the same source binds it to, a literal workflow value needs no binding, the
  binding compares after normalization, and the refusal names the source and the line to add
- A path value whose leading `$VAR` or `${VAR}` is unset or blank is never kept as literal text
- If fail-fast path variables are implemented, an unset or blank leading `$VAR` or `${VAR}` in
  `workspace.root`, `codex.additional_writable_roots`, `SYMPHONY_CODEX_ADDITIONAL_WRITABLE_ROOTS`,
  or a `file:` secret path fails configuration and names the setting and the variable, and in
  `repository.default_path` it resolves to absent
- Path values expand a leading `${VAR}` or `${VAR}/suffix` the same way as `$VAR` and `$VAR/suffix`
- `~` path expansion works
- An empty item in a `tracker` or `trello_tools` list field returns `config_type_error`, and a path
  field the platform rejects returns `config_value_error` naming the field, except a
  `repository.default_path` next to a configured `repository.default_url`, which resolution drops
- `repository.default_path` that contains a control character or a Unicode line or paragraph
  separator returns `config_value_error`, and is ignored when
  `repository.default_url` is set
- `tracker.blocker_enforced_states` defaults and normalization work
- Tracker list-role overlap validation rejects one Trello list used by two roles and allows the
  in-progress pickup list inside the active lists
- `codex.command` is preserved as a shell command string
- Per-state concurrency override map normalizes state names and ignores invalid values
- Priority label map normalizes label names and ignores invalid values
- `tracker.required_labels` defaults to empty and normalizes configured labels while preserving
  blank values as non-matching dispatch requirements
- Prompt template renders `card`, compatibility alias `issue`, and `attempt`
- `card` and `issue` prompt variables contain identical normalized card data
- Prompt rendering fails on unknown variables, strict mode
- `github.pull_request_mode` accepts `create` and `branch_only`, ignoring case, and rejects other
  values; `github.no_pr_label` defaults to `No PR`, and an empty or null value disables it
- `pull_request_handoff` resolves the documented precedence between the workflow default and the
  card label, matching the label like other Trello label names
- If the pre-handoff review loop profile from Section 19.7 is implemented,
  `repository.codex_review_max_rounds` defaults to `3`,
  `repository.codex_review_extended_max_rounds` to `5` or the round limit when that is higher, and
  `repository.codex_review_timeout_ms` to `3600000`; negative or non-integer round limits, an
  extended limit below the round limit, non-positive or non-integer budgets, and reviewer model or
  effort values that are not one command word fail configuration; a round limit of `0` leaves the
  prompt unchanged; otherwise the final runtime section orders the review loop before local
  validation and every publication path, passes a review brief to `codex review -` on stdin with the
  reviewer model and effort, narrows later rounds to the change since the previous round, and names
  the sandbox bypass flag for the nested review only when the workflow's Codex turns already run
  without the sandbox

### 17.2 Workspace Manager and Safety

- Deterministic workspace path per card identifier
- Missing workspace directory is created
- Existing workspace directory is reused
- Existing non-directory path at workspace location is handled safely, replace or fail per
  implementation policy
- OPTIONAL workspace population/synchronization errors are surfaced
- `after_create` hook runs only on new workspace creation
- `WorkspaceManagerTest` covers fresh retry after ordinary setup failure, confirmed timeout,
  preservation of reused workspaces and unconfirmed shutdown, and a failed rollback that blocks
  reuse until cleanup. `LocalAgentRunnerTest` verifies the retry prepares the workspace before
  invoking the worker.
- `before_run` hook runs before each attempt and failure/timeouts abort the current attempt
- `after_run` hook runs after each attempt and failure/timeouts are logged and ignored
- `before_remove` hook runs on cleanup, rollback of a failed `after_create` included, and
  failures/timeouts are ignored
- `HookRunnerTest` covers verbose successful and failing foreground hooks, bounded UTF-8 output,
  timeout diagnostics, and attached-child cleanup.
- Hook processes, `before_remove` included, do not receive the credential variables of a board that was
  connected after the worker started, and an unresolvable connected board does not block cleanup
- Workspace path sanitization and root containment invariants are enforced before agent launch
- Agent launch uses the per-card workspace path as cwd and rejects out-of-root paths
- Prefix checks treat workspace root as a directory boundary, not a plain string prefix

### 17.3 Trello Tracker Client

- JSON `null` bodies where an object or list is expected, and null response-list elements, produce
  `trello_unknown_payload`
- A null list element fails the whole response, while a null per-card response preserves other
  successful lookup results
- Candidate card fetch uses active states/list names and board ID
- Candidate card fetch treats `active_list_ids` as authoritative for list-backed open cards when
  configured
- Terminal card fetch treats `terminal_list_ids` as authoritative for list-backed open cards when
  configured
- Trello auth is sent without logging API key/token values
- Trello API fetch maps `idList` to Trello list name
- Trello API fetch handles archived card, archived list, and archived board states separately
- `fetch_terminal_cards()` includes configured terminal states and terminal list IDs
- `fetch_terminal_cards()` uses a card filter that includes archived cards when archived cards are
  terminal
- `fetch_terminal_cards()` fetches list cards when needed for terminal or archived list coverage
- Candidate card fetch accounts for endpoint limits, batching, and rate limits when present
- If proactive local Trello rate limiting is implemented, it tracks API-key and API-token buckets
  independently
- `429` rate-limit responses are retried within configured bounds
- If adaptive poll scheduling is implemented, every `429` response, retried or not and from reads or
  writes, reaches poll scheduling with its `Retry-After` deadline
- `Retry-After` waits stay bounded
- Archived cards normalize to terminal state `Archived` when configured
- Cards in archived lists normalize to `ArchivedList` when list metadata is available
- Cards in archived boards normalize to `ArchivedBoard` when board metadata is available
- Deleted/not-found cards from per-card lookup produce a typed missing result
- Labels are normalized to lowercase
- Priority is derived from configured priority labels
- Blockers default to empty when no Trello-specific blocker convention is implemented
- If blocker derivation is implemented, blockers are normalized according to the documented
  convention
- If the managed prerequisite status is implemented, repeated candidate polls clear a stale waiting
  status after prerequisite items are removed, do not read comments for it on inactive or terminal
  cards or on commentless cards without prerequisite state, and do not repeat the comment read while
  a card's complete comment activity is unchanged, except after a status write attempt or a lookup
  with incomplete activity. Missing or blank last-activity timestamps prevent lookup reuse, and a
  failed status write, including HTTP 429, requires a fresh lookup on the next poll
- Pickup move destination resolution rejects ambiguous open-list names without a tracker write,
  selects the sole matching configured active list ID, and ignores closed duplicates, as covered by
  `TrelloClientTest`. A unique open match retains the existing active-list ordering behavior, and
  duplicates do not affect a card that needs no pickup move.
- Card state refresh by ID returns minimal normalized cards or typed per-card missing results
- Selected-card reference context retains each reference's source line across titles, descriptions,
  comments, checklist items, and attachments. Parser and client tests cover logical line separators,
  exact checklist references and first-occurrence deduplication; the
  `relationship-context-deduplication-and-rendering` harness scenario verifies the generated prompt.
- Card state refresh by ID reports a card whose payload fails normalization as a typed per-card
  failure and still returns the other requested cards
- Candidate and terminal card fetches skip a card whose payload fails normalization, log a warning with
  its card ID, and still return the other cards, while a failed card list request fails the whole
  fetch. `TrelloClientTest` covers every card list request of both fetches
- Error mapping covers request errors, non-2xx statuses, rate limits, missing list mappings, auth
  failures, permission failures, not-found cards, and malformed payloads

### 17.4 Orchestrator Dispatch, Reconciliation, and Retry

- Dispatch sort order is later active-state/list first, priority, Trello position, creation time,
  identifier
- Required-label dispatch matching ignores case and surrounding whitespace
- A blank `tracker.required_labels` entry matches no card
- Card missing any configured `tracker.required_labels` label is not eligible for dispatch
- Card in `tracker.blocker_enforced_states` with non-terminal blockers is not eligible
- Card in `tracker.blocker_enforced_states` with terminal blockers is eligible
- Card is claimed before worker spawn begins
- Pending running entry with unique per-spawn worker identity is recorded before worker spawn can
  emit lifecycle events
- Worker-originated events include the unique per-spawn worker identity
- Stale worker-originated events for an older worker identity do not update session metadata, token
  counters, stall timestamps, retry state, running card snapshots, or newer running entries
- Ignored worker identity tracking is bounded by size, TTL, or both
- Worker spawn failure leaves a retry entry or explicitly releases the claim
- Active-state card refresh updates running entry state
- Active-state card refresh stops and releases a running card that no longer satisfies
  `tracker.required_labels`
- Non-active state stops running agent without workspace cleanup
- Terminal state stops running agent and cleans workspace
- Archived card stops running agent and cleans workspace when `Archived` is terminal
- Card in archived list stops running agent and cleans workspace when `ArchivedList` is terminal
- Card in archived board stops running agent and cleans workspace when `ArchivedBoard` is terminal
- Deleted/not-found card stops running agent and cleans workspace
- Terminal, deleted, board-out-of-scope, and non-active reconciliation terminations suppress retry
- Reconciliation-suppressed worker exits are ignored for retry purposes
- Retry timer checks current card state before re-dispatch
- Retry timer releases and requeues active cards that no longer satisfy `tracker.required_labels`
- Retry timer cleans terminal/deleted workspaces when possible
- Reconciliation with no running cards is a no-op
- Normal worker exit schedules a short continuation retry, attempt 1
- Abnormal worker exit increments retries with 10s-based exponential backoff
- Retry backoff cap uses configured `agent.max_retry_backoff_ms`
- Retry queue entries include attempt, due time, identifier, and error
- Retry deferral retains the natural due time, owning command, tracker target, and callback
  generation so pause clearing, reload, and stale callbacks cannot transplant or consume work
- A tracker/board/workspace reload keeps in-flight reconciliation, release, and cleanup bound to the
  launch config; old-target retries retire instead of becoming attempts for same-ID new-target cards
- Stall detection kills stalled sessions and schedules retry
- Slot exhaustion requeues retries with explicit error reason
- Poll scheduling adds jitter that never shortens the delay
- A tick that observed Trello `429` responses lengthens the effective poll interval up to its bound,
  and quiet periods recover it stepwise to `polling.interval_ms`
- The next tick waits for the rest of a pending `Retry-After` and does not wait out a `Retry-After`
  that a request already sat out
- Orchestrator operations are serialized: a retry dispatch that races a poll tick cannot exceed
  `agent.max_concurrent_agents`, a worker exit waits for an in-flight operation before its tracker
  I/O, and stop waits for an in-flight tick and cancels the workers that tick dispatched
- If a refresh trigger is implemented, a refresh that races tick completion runs as the next tick
  instead of waiting for the polling interval, and a refresh that races stop is a no-op that never
  schedules work after shutdown
- If a snapshot API is implemented, it returns running rows, retry rows, token totals, and rate
  limits
- If a snapshot API is implemented, snapshot and card-detail reads do not wait for an in-flight
  orchestrator operation and show the state as of one point of that operation. These changes are
  visible before the tracker, workspace, or worker call that follows them in the same operation:
  the selected board at startup, the stopped state at stop, the new routing after a reload, a
  dispatched card, a refreshed or terminated running card, a worker exit, a scheduled or fired
  retry, and an installed, rearmed, or cleared dispatch pause. A handoff deadline cancels its worker
  outside the operation lock, so those reads MAY show the canceled card until the deadline's
  follow-up operation gets the lock and publishes
- If a snapshot API is implemented, timeout/unavailable cases are surfaced

- `SymphonyOrchestratorShutdownTest` holds a canceled runner and its `after_run` hook alive to verify
  terminal/missing cleanup ordering, retained claims and original workspace ownership. Its real
  fake-app-server fixture confirms both direct-process and attached-child exit before removal.
- `RuntimeProcessShutdownTest` verifies bounded no-exit failure and interruption preservation.
  `LocalAgentRunnerTest` verifies that unconfirmed app-server shutdown prevents `after_run` from
  starting in the retained workspace.
- An unresolvable connected board blocks new sessions without stopping the worker. A tick with several
  dispatchable cards resolves the connected boards once and logs the block once, the tick after the
  repair starts the cards, and a blocked retry keeps its attempt number and backoff. A failure other
  than an unresolvable board is logged with its stack trace

### 17.5 Coding-Agent App-Server Client

- Launch command uses workspace cwd and invokes the configured command
- On POSIX systems, launch uses the non-login `bash -c <codex.command>`
- Session startup follows the targeted Codex app-server protocol
- For stdio app-server transport, startup sends initialize, then initialized, before thread start or
  resume
- Client identity/capability payloads are valid when the targeted Codex app-server protocol requires
  them
- Policy-related startup payloads use the implementation's documented model, reasoning,
  approval, and sandbox settings
- Thread and turn identities exposed by the targeted protocol are extracted and used to emit
  `session_started`
- Request/response read timeout is enforced
- Turn timeout is enforced as a silence interval: app-server output during the turn resets it, and a
  turn that keeps streaming past `turn_timeout_ms` is not failed
- Transport framing required by the targeted protocol is handled correctly
- For stdio-based transports, diagnostic stderr handling is kept separate from the protocol stream
- Command/file-change approvals are handled according to the implementation's documented policy
- Unsupported dynamic tool calls are rejected without stalling the session
- User input requests are handled according to the implementation's documented policy and do not
  stall indefinitely
- Usage and rate-limit telemetry exposed by the targeted protocol is extracted
- Approval, user-input-required, usage, and rate-limit signals are interpreted according to the
  targeted protocol
- If client-side tools are implemented, session startup advertises the supported tool specs using
  the targeted app-server protocol
- If client-side tools use Codex app-server experimental APIs, startup enables the targeted
  protocol's experimental capability
- If the `trello_rest` client-side tool extension is implemented and enabled for the session:
  - the tool is advertised to the session
  - valid `method` / `path` / `query` / `body` inputs execute against configured Trello auth
  - HTTP non-2xx responses produce `success=false` while preserving safe response details
  - invalid arguments, missing auth, unsupported operations, and transport failures return
    structured failure payloads
  - unsupported tool names still fail without stalling the session
  - caller-supplied Trello auth material in `query`, `body`, or implementation-supported headers is
    rejected
  - current-card-scoped operations reject card IDs outside the active worker session context unless
    explicitly allowlisted
  - generic write requests are classified before execution; unclassified writes fail with structured
    policy errors
  - `trello_tools` policy violations return structured policy errors
  - destructive operations are disallowed by default unless explicitly configured
- If the standardized `trello_rest` tool is implemented but disabled for the session, it is withheld
  or direct invocation fails with a structured disabled-tool error
- Java implementation extension: every typed Trello tool rejects arguments outside its advertised
  `inputSchema`, including undeclared properties, with `invalid_tool_arguments` after allow flags
  and before other per-tool policy checks or tracker requests. Disabled tools retain their existing
  refusal errors, and validation failures do not contain the supplied value

### 17.6 Observability

- Validation failures are operator-visible
- Structured logging includes card/session context fields
- Logging sink failures do not crash orchestration
- Trello credentials are redacted from logs
- Token/rate-limit aggregation remains correct across repeated agent updates
- Structured Codex usage-limit handling is activated only by the exact protocol category, selects a
  valid exhausted-window reset or bounded fallback, suppresses pickup churn, and permits exactly one
  availability probe at a deadline
- Command reload isolates pauses, callbacks, retries, and rate-limit snapshots; tracker reload keeps
  physical card, workpad, and workspace ownership in the originating endpoint/board scope
- If a snapshot API is implemented, `dispatch_pause` is either null or exactly the stable code and
  timestamps, without raw account/provider data or the configured command string
- If a snapshot API is implemented, `polling` shows the configured and the effective poll interval
  and the slowdown reason
- If managed usage workpad sections are implemented, marker ownership, duplicate handling, cleanup,
  restart staleness, and agent/orchestrator serialization follow Section 10.5
- If a human-readable status surface is implemented, it is driven from orchestrator state and does
  not affect correctness
- If humanized event summaries are implemented, they cover key wrapper/agent event classes without
  changing orchestrator behavior

### 17.7 CLI and Host Lifecycle

- Diagnostics Markdown tests render list values and table cells through an independent CommonMark
  parser with GFM tables. They verify visible angle-bracket markers with repeated backslashes,
  escaped opening backticks, and valid code spans. A rendered setup-failure report MUST retain
  markers while excluding the original private values.

- CLI accepts a positional workflow path argument (`path-to-WORKFLOW.md`)
- CLI uses `./WORKFLOW.md` when no workflow path argument is provided
- CLI errors on nonexistent explicit workflow path or missing default `./WORKFLOW.md`
- CLI surfaces startup failure cleanly
- CLI exits with success when application starts and shuts down normally
- CLI exits nonzero when startup fails or the host process exits abnormally
- If generated workflow body migration (Section 19.4.1) is implemented, deterministic tests cover
  every classification for updates and supported downgrades, metadata and prefix/suffix
  preservation, LF and CRLF input, confirm, decline, batch, dry-run, and non-interactive runs,
  backup, atomic replacement, validation, rollback, permission preservation, link and path-set
  limits, major-downgrade rejection, provenance recording by setup, and both installer integrations.
  Setup CLI tests cover reserved provenance-path rejection before side effects for normalized
  paths, case variants, symbolic-link aliases with or without a target, and existing hard links, and they accept
  valid custom manifests. Store and migration tests preserve collided manifest bytes and workflows
  while retaining forward-compatible provenance fields. Setup check, port repair, and card
  commands still work beside an older collided manifest.
  Installer process tests cover unreadable installed versions, tracked and untracked build inputs,
  ignored configuration, retained non-input files, untracked file and directory collisions with the
  checked commit refused before worker stop, other Git failures in that check, ignored files
  replaced at newly tracked paths, the older-Git fallback, a collision-free update beside untracked
  files with worker stop and restart, temporary directories containing path-list separators or
  quoting characters, inherited alternate object directories, filenames containing blank lines,
  staged builds, failed help probes, and rejected
  migrations before restart. They also cover BOM-prefixed root POMs, clean and modified
  index-flagged paths, failed index inspection, and sibling staging for archive replacement.
  PowerShell POM tests use real Git output under non-UTF-8 console encodings and verify encoding
  restoration after successful and failed reads. Literal mojibake prefixes remain invalid XML.
  The native Windows wrapper lifecycle checks the exact build directory under a path containing
  command metacharacters and non-ASCII characters. It requires managed PID tracking immediately
  after update using the installer's selected Java search path. A deferred-task fixture MUST verify
  immediate startup even when task submission succeeds without running its action. A native Startup
  fallback test executes its generated command through Windows PowerShell 5 and verifies Unicode
  launcher paths survive PowerShell 7 generation. The Codex batch shim test checks a Unicode npm
  prefix, arguments containing spaces and Unicode, and the child exit status.
  Native installer suites MUST restore the persistent user PATH after success or test failure;
  suites that modify it MUST share a JUnit resource lock. Migration ownership tests MUST read
  Java-written BOM-less UTF-8 manifests correctly under Windows PowerShell 5 and PowerShell 7.
- On native Windows, runtime process shutdown MUST confirm native process-object signaling before
  releasing its workspace. An exit-code observation alone is insufficient. Regression checks MUST
  delete an owned app-server working directory immediately after shutdown returns.
- If native Windows `setup-local` (Section 19.4) is implemented, it finds tools it starts by bare
  name through `PATH` and `PATHEXT`, starts a `.cmd` or `.bat` match such as the npm `codex.cmd`
  shim through `cmd.exe` with each argument and the exit status unchanged, and fails the launch
  instead of passing an argument that `cmd.exe` would change

- If the guided tutorial in Section 19.4 is implemented, deterministic tests drive it against a
  stateful fake Trello API and cover success on both paths, wrong-list and missing-comment
  corrections, the bounded polling window with a later manual check, skip, stop, keep and archive
  answers, archive after a failure, and a process-level interrupt that archives only the tutorial
  board
- Installer tutorial-offer tests cover the completed setup/autostart/handoff order, Yes, No,
  Enter and EOF, and redirected execution that performs no prompt, credential/configuration read
  or Trello request. Failure and cancellation preserve installed files, configuration and autostart
  artifacts. A real POSIX terminal interrupt verifies tutorial-board archival and detached worker
  survival. Native Windows cancellation uses an owned private console and process job to verify
  a live JVM tutorial stand-in before Ctrl+C, its shutdown-hook record, bounded child/installer
  exit, and retained installation artifacts. The hook is installed before atomic readiness
  publication, and the child has no timed or normal exit path. Setup and scheduled tasks remain
  synthetic; this check does not exercise native JLine interaction, real Trello archival or a
  persistent worker. Linux PowerShell parity tests do not replace this native cancellation check.
- If Java setup and lifecycle commands are implemented, a failure that wraps an I/O or transport
  failure names its cause type and detail without file-system exception paths or parser content, and
  the setup failure troubleshooting report redacts that message under the public-safe diagnostics
  contract
- If Java setup and lifecycle commands are implemented, the command in a `setup-local` failure report
  parses back to the same request for every option the parser of `setup-local` and its subcommands
  accepts, the command in `diagnostics` output holds every option its parser accepts, and a private
  option value in a public-safe report is redacted, values with spaces or apostrophes are quoted for
  Bash, PowerShell, and cmd, and an option name that contains a private value stays unchanged
- If Java setup and lifecycle commands are implemented, the `--lookup` hint that `start` prints for
  a missing or oversized file-backed secret resolves as printed, without a selector, for a workflow
  outside the connected-board manifest and for a workflow reached through a symbolic link; a state
  home that cannot be listed does not fail `diagnostics`; a secret path with a variable resolves when
  the variable comes from the default env file, the connected board's env file, or an env file
  selected with `--env`, and the process environment takes precedence; it also resolves when `--board`
  selects a workflow outside the config directory; a credential value used as a path variable is not
  shown, also when the workflow holds the credential itself or the env file changes during the run;
  `stop` removes the recorded start attempt with the PID file; and a recorded workflow that no longer
  exists is skipped
- If Java setup and lifecycle commands are implemented, `start` refuses an unconnected workflow
  whose `tracker.endpoint` the default dotenv credentials do not belong to before any request
  reaches a fake server, refuses a connected workflow edited to such an endpoint before the
  credential preflight and the launch, starts a workflow whose endpoint `TRELLO_API_ENDPOINT` in
  the dotenv file or the shell environment binds the credentials to, refuses shell credentials that
  only a dotenv file binds, the setup commands refuse and bind their credentials the same way, and
  the board card commands send the credentials to a bound custom endpoint and refuse an unbound or
  mismatched one before any request, whatever `tracker.kind` says.
  Neither the setup Trello client nor the worker's Trello client follows a redirect with the key
  and token. Credential binding tests distinguish encoded path separators from literal separators,
  exclude credential-bearing endpoint values from errors, and refuse automatic dotenv rebinding
  when custom variables remain unchecked.
- Tests for guided setup, `new-board` and `start --workflow` connect a board while the workflow file
  of another connected board with the same generated file name is missing. Both boards MUST stay
  connected, also when the manifest names the missing file through a link to its directory. Tests
  also cover the `import-board` refusal, a forced reconnect of the second of two boards with the same
  name, and the output line for a board that an explicit path replaces. A registered path that links
  to the missing generated file counts as that file. The port of a connected board without a workflow
  file MUST NOT go to another board, and guided setup, including its dry run, MUST refuse that port
  without a member or board lookup. Interactive creation MUST refuse it before the board name
  prompt, without a member or workspace lookup or a credential write. An existing board named at the prompt
  MAY keep its own port.
- Custom-manifest selection MUST survive trusted setup, worker launch and runtime resolution.
  `SYMPHONY_TRELLO_MANIFEST` selects that manifest for lifecycle and card-helper commands. Helpers
  for different manifests MUST use separate transport directories. Profiles MUST deny the selected
  manifest. Automatic workspace defaults MUST remain outside protected config storage and the application
  directory, including source-mode setup with config in the checkout.
  Installer updates MUST stop and restart every initialized helper for the selected config directory,
  preserving each manifest identity and leaving helpers for other config directories running. A failed
  helper restart MUST NOT keep planned workers stopped: the installer MUST start them first, MUST
  try the helpers again, and MUST report partial success only when the workers started.
  Every spelling of a config directory, including a link, MUST select the same helper for the same
  manifest and state home, also when first starts run at the same time. A link that is changed to
  another config directory MUST select that directory's helper, and a running helper MUST keep serving
  the configuration it was started for. When a config directory was moved and replaced by a link, start
  MUST refuse while the helper started at the previous path runs, and MUST name the command that stops
  it. The external profile MUST give the client the real path of a
  linked config directory, because the client may be unable to resolve it.
  Stop and disconnect MUST preserve the connection when an occupied status port does not return
  a verifiable worker identity and no owned process can be stopped. Helper shutdown MUST remain
  usable after the config directory is moved or deleted, using retained process identity.
  Windows helper directories MUST reject inherited grants to other principals at creation;
  native Windows tests MUST exercise a parent with inheritable grants and validate the result.
  Restarts MUST preserve transport grants limited to reads for readiness and replies, or message
  creation and deletion for requests. Other principals MUST NOT change transport ownership or ACLs,
  write replies, or access private state. Native tests MUST verify readable reply publication and
  private claim markers even when the caller's request grants access to other principals.
  Reply-publication failure MUST retain the claim until recovery; a retained claim MUST prevent
  execution even before a reply exists. Profiles MUST reject writable request storage beneath a
  protected launch, configuration or credential path. Restricted workers MUST deny the whole
  sibling request-storage directory, including other manifest identities. Uninstall preserves request
  storage by default; `--remove-state` and `--remove-all-local-data` MUST remove queued and staged
  payloads even after the state directory has been removed. POSIX and PowerShell process tests own
  this cleanup evidence. Cleanup MUST normalize equivalent state path spellings and refuse overlaps
  with preserved config or workspace roots, including resolved directory aliases. Before deleting
  state, cleanup MUST recheck any config and workspaces still present after their individual prompts;
  selecting a cleanup flag MUST NOT override a declined confirmation.
  Uninstall MUST stop a live helper of the selected configuration even when the recorded and selected
  config or state paths are different spellings of the same directory, such as a trailing separator,
  a `..` segment or a link. It MUST leave helpers of other configurations running.
  Retained helper state after uninstall MUST permit reinstallation without the old launcher when
  no recorded helper PID is live. Without that launcher, a live recorded PID MUST stop installation
  before code replacement and produce recovery guidance. Installer process tests cover both paths.
  Windows launchers MUST carry expanded Java classpaths in the environment rather than the encoded
  PowerShell command line.
- A source that targets a different already connected board MUST be refused before worker stop or
  publication; the operator disconnects its previous connection before retargeting it.
  Replacement lookup MUST use the API-resolved board ID, never a board name that equals another
  board's ID. First-time imports MUST create managed config storage even when the selected manifest
  lives elsewhere. Forced board-setup restarts MUST preserve the explicitly selected manifest.
  Replacement and reserved-port checks MUST recognize the same managed paths and original source
  aliases as workflow selection. Forced setup through an imported source alias MUST stop the old
  worker before replacing its registration, or preserve the old registration when stopping fails.
  Importing an unversioned replacement MUST remove the managed destination's obsolete provenance.
  Imported integration metadata and card-list roles MUST reflect the imported snapshot.
  Retargeting an external registered source to an unconnected board MUST replace its old registration
  and stop its old worker. `ManagedWorkflowImportTest` covers that source-selector boundary.
  `ConnectedBoardStartupTest` MUST prevent a competing start between worker stop and publication.
  Imports MUST resolve a stable positive effective HTTP port before stopping workers or publishing
  files, including environment overrides that supersede an unresolved workflow-port variable.
  Reusing a managed path for another board MUST rotate its
  old logs; reimporting the same board MUST retain them. `ManagedWorkflowImportTest` covers both
  boundaries alongside the existing local lifecycle tests.
- Connected-workflow and helper tests MUST cover snapshot imports, source aliases, relative credential
  resolution, removal of variables that copy another board's credentials, raw-worker refusal, recovery with missing or malformed configuration, disconnect and
  policy-edit races, and helper shutdown during an accepted write. Mutation checks MUST show that
  removing each lock or shutdown guard fails its owning race test.
- Helper process tests MUST execute card commands without a worker, reject linked, special,
  malformed and oversized messages, refuse replay after restart, and clean up a child whose ready
  handshake fails. When a recorded PID is alive but its arguments cannot be inspected, helper
  lifecycle commands MUST treat it as stale while no helper holds the installation's process lock:
  start replaces the record, and stop and status report a stopped helper. While the lock is held,
  start MUST NOT launch a second helper, status MUST report a running helper, and stop MUST fail.
  No command may signal the unverified process.
  Real Codex turns MUST exercise the built client with its generated profile and
  the built worker, verifying denied credentials and config writes, read-only installation inputs,
  allowed workspace writes and explicit unrestricted mode. Native Windows and macOS require native
  verification; Linux or PowerShell-on-Linux evidence does not substitute for it.
- If the board card commands of Section 19.8 are implemented, deterministic tests drive them against
  a stateful fake Trello API and cover board selection with one board, several boards, `--board`,
  `--workflow`, and an unknown board; an unconnected workflow, refused before its credentials are
  read, and a workflow with a `tracker.endpoint` the credentials are not bound to, whatever
  `tracker.kind` says, or another board, each refused before any
  Trello request; credentials that never appear in output or failures; moves by list name and by
  role, including ambiguous and unset roles, and active and terminal roles taken from configured
  list ids; `trello_tools` refusals for moves, new cards, comments, and archiving; refusal of a card
  on another board and of an archived card; the `--json` shape of every command; a card without a
  short link, named by its id; escaped Trello text; and diagnostics that redact the card arguments.
  Installer tests cover, for both installers, the skill copy, the marker, the recorded skill
  directory, removal on uninstall, a user-made skill directory that the scripts and their dry runs
  keep, and a linked skill directory, marker, or `SKILL.md`. They also cover a `CODEX_HOME` on a
  drive that does not exist for `install.ps1`.
- setup output and failures quote and escape member, workspace, board, and list names from Trello,
  and escape board URLs, board identifiers, and Trello error text. Diagnostics still redact secrets
  in Trello error text and connected board names with quotes, backslashes, control characters, or
  bidirectional control characters, both as Trello returned them and as messages show them, and a
  board name that is part of a private path leaves no other part of that path readable
- diagnostics hide a board name completely when another board name is part of it, and hide the list
  and label names in messages about overlapping list roles, duplicate list selectors, and duplicate
  workflow keys
- `setup-local check` quotes the board in its suggested `repair-port` command for the user's shell,
  uses the first of name, key, and id that is safe in a command and selects only that board, and
  explains the repair in words when there is none
- every setup command that takes `--key` and `--token` rejects an empty or whitespace-only value for
  either one before any prompt or Trello request, also when the environment, `.env`, or the same
  option after the subcommand has a usable credential
- installed-wrapper defaults keep the installed workspace and state roots when the installed config
  directory is passed explicitly
- setup edits of the server port, follow-up card settings, review settings, and Codex access change
  only the edited settings: comments, quoting, line endings, anchors, and all other lines stay. An
  edit that cannot reach the intended settings fails and leaves the file unchanged
- installer-managed setup forwards the configured state home to managed worker startup
- `logs` without log files names the searched state home and prints the `start` command quoted for
  POSIX shells, PowerShell, and `cmd`, also with `--follow`
- installer updates stop workers tracked in configured and legacy state roots, restart them in the
  configured root, and leave legacy logs available as history
- installer updates that fail to download or build leave the app and its workers alone; an update that
  is killed after the stop or during the replacement is finished by a retry, which restarts the
  recorded board, keeps a stopped board stopped, and keeps worker logs; a worker that starts after the
  stop or during the replacement keeps the previous app; a card helper that was running comes back in
  each of these cases, and one that does not come back keeps no worker stopped; a second installer for
  the same app refuses
- installer updates restart the board of a running and of an ended worker for start records with and
  without an env file, restart it without stopping a program that now has its PID, keep the recorded
  boards of another manifest, and leave a directory alone that another program put at the app path
  during the preparation or after an interruption
- `start` and `stop` remove their workflow from the restart record, and an installer stop keeps it

### 17.8 Trello Workflow Conformance

These checks are REQUIRED when the workflow expects the agent to perform Trello handoff transitions.

- Scoped Trello write-capable tool, MCP tool, or equivalent is available to the agent.
- `trello_tools.enabled=false` disables or withholds the standardized `trello_rest` tool.
- `trello_tools.allow_writes=false` causes write requests to fail with structured policy errors.
- Comment writes are allowed only when `trello_tools.allow_comments` permits them.
- Card moves are allowed only to configured board-local list IDs or names.
- Agent-requested checklist writes are allowed only when `trello_tools.allow_checklists` permits
  them. The Java implementation's service-owned prerequisite checklist sync is a separate tracker
  extension, not a generic agent checklist tool.
- URL attachment writes are allowed only when `trello_tools.allow_url_attachments` permits them, and
  the attached URL is an HTTP(S) URL without credentials, query string, or fragment.
- Destructive operations are disabled unless explicitly configured.
- Except for the explicitly configured Section 11.7 follow-up card extension, every Trello write a handoff tool call sends targets the current card or that card's own comments
  and checklists, and a call refused by `trello_tools` policy or argument validation sends no write.
- When the Section 11.7 follow-up card extension ships, the tool is withheld unless
  `trello_tools.follow_up_cards.enabled` is true, creates cards only in an allowed non-active list on
  the configured board, records relationships only through the exact metadata footer and Section
  11.4 prerequisite checklists, enforces its duplicate, per-card, and hourly bounds, and reports an
  archived follow-up with the same title without a write and within its lookup limit.
- If the attribution footer extension is implemented, every Symphony-written comment family ends
  with exactly one canonical footer after creates, updates, retries, and echoed input; the footer
  never makes a comment editable or deletable by another family; and lookalike, malformed,
  user-authored, legacy, other-card, and wrong-family comments stay unchanged.
- Startup validates write capability or emits an operator-visible warning when verification is not
  possible without side effects.
- Generated workflow prompts render the card's current list, and a reviewed card in `Merging` with
  nothing to merge moves to `Done` while a card with no review handoff or whose work needs a PR keeps
  the merge or `Blocked` flow.
- When the workflow ships skills that rewrite or force-push branches, their shell steps run against
  real Git repositories. A rewrite leaves commits on another person's pull request and commits linked
  to another account unchanged, a failed owner lookup stops it, and a push that would drop newer
  remote commits is refused.

### 17.9 Real Integration Profile (RECOMMENDED)

These checks are RECOMMENDED for production readiness and MAY be skipped in CI when credentials,
network access, or external service permissions are unavailable.

- A real Trello smoke test can be run with valid credentials supplied by `TRELLO_API_KEY` and
  `TRELLO_API_TOKEN` or a documented local bootstrap mechanism.
- Real integration tests SHOULD use isolated test cards/workspaces and clean up Trello artifacts
  when practical.
- Real integration tests SHOULD verify behavior against open cards, archived cards, cards in
  archived lists, terminal-list cards, and per-card not-found/deleted lookup behavior when
  practical.
- When the branch-only handoff profile in Section 19.6 changes, real integration checks SHOULD cover
  a branch-only board, a `No PR` card on a `create` board, the untracked proposed description file,
  rework, later pull request creation, and the branch merge from `Merging`, as listed in the live
  E2E guide.
- The branch-only live profile also covers changed branch tips returning to review without merging,
  a complete refreshed handoff, and merging only after renewed approval. With evidence writes
  disabled and move destinations retained, it covers the complete final-response handoff, explicit
  human-copy request, review transition with no active or retrying work, and later merge completion
  from the copied card evidence. `docs/live-e2e.md` scenarios 12 and 13 own these live boundaries.
  `TrelloBoardSetupTest.branchOnlyHandoffWithoutEvidenceToolsStillMovesToReviewAndEndsTheRun`
  checks the generated instructions against actual runtime tool advertisement; the shipped-skill
  checks preserve the same disabled-tool and enabled-write-failure rules. Those automated checks
  do not replace the real-Codex evidence.
- `SymphonyOrchestratorHandoffTest` forces reconciliation during an owned move and during the final
  response. It covers completed protocol output, bounded expiry and external-state cancellation.
  The live disabled-evidence case MUST preserve a complete final message and successful turn
  completion, not only a transition to the review list.
- A skipped real-integration test SHOULD be reported as skipped, not silently treated as passed.
- If a real-integration profile is explicitly enabled in CI or release validation, failures SHOULD
  fail that job.
- Java implementation extension: `scripts/live-bugbash/run.sh` runs the live bug-bash scenario
  manifest against real Trello, Codex, and GitHub sandbox resources when explicitly opted in, and
  against local fakes otherwise. It reports skipped rows as skipped, keeps known-bug rows separate
  from passes, and archives every run-owned Trello board it registered.
- Java implementation extension: A harness interruption MUST cancel active scenario operations
  and wait for them to settle before final cleanup. Cleanup MUST remain available after scenario
  cancellation. Command cancellation MUST discard pending process-group escalation when the child
  closes its inherited output pipes. The leader-exit grace alone MUST NOT discard pending escalation
  while descendants still hold those pipes. Failed board discovery or an unsuccessful private-context
  scan MUST prevent a successful run result. Results MUST distinguish verified source revisions
  from unverified existing installations. Resume MUST rerun a row when that revision differs from
  the current target or is unavailable. Direct Codex
  probes MUST use run-scoped HOME and configuration paths. GitHub authentication MUST remain absent
  unless the GitHub sandbox integration was explicitly enabled.

### 17.10 Installation Telemetry (Extension Conformance)

These checks are REQUIRED only when the installation telemetry profile in Section 19.9 is shipped.

- If installation telemetry is implemented, the serialized report contains exactly the allowlisted
  envelope fields and properties of Section 19.9, in a stable order, with the fixed protocol flags,
  and representative Windows, macOS, Linux, and unknown-platform fixtures serialize to the
  documented vocabulary; `null` stays distinct from `0`, installed-version strings that are not a
  plain release become `null`, and contaminated fixture inputs never appear in the output
- If installation telemetry is implemented, `preview` prints the complete report body immediately,
  before and after an identity exists, and performs no request, creates no identity, and changes no
  schedule or preference
- If installation telemetry is implemented, debug mode prints a preview immediately and again only
  when a field other than the report ID or timestamp changes, including a new reporting-period
  identity after erasure and resumption, sends nothing, and the environment
  precedence rules of Section 19.9 hold for every combination of stored mode and override
- If installation telemetry is implemented, disable, debug and log overrides resolve from the
  selected dotenv file with non-blank process environment values taking precedence; setup honors
  its explicit env path, and managed workers honor their configured dotenv path
- If installation telemetry is implemented, the first successful import or create during setup is
  counted before the first heartbeat; failed, cancelled, validation-only, and re-persisted
  operations are not counted; repeated persistence of the same board is not counted twice;
  disconnecting keeps the totals; and no counter accrues while reporting is disabled
- If installation telemetry is implemented, the notice is shown before the first eligible operation,
  the shared five-minute deadline starts once at the first ready worker and survives restarts,
  concurrent first workers create one identity and one deadline, explicit `enable` needs no new
  grace period, the disable environment variable is honored from unattended installation on, an
  installer rerun leaves the stored preference untouched, and shutdown sends nothing
- If installation telemetry is implemented, at most one report is accepted per active UTC day,
  brief sessions report on eligible startup, the recurring check attempts promptly once the
  deadline has passed, transient failures use
  bounded backoff with a valid bounded `Retry-After`, a report pending across midnight is replaced
  by a fresh observation, retries keep the report ID and timestamp, and no offline backlog exists
- If installation telemetry is implemented, a body failure after response headers preserves the
  status and retry metadata even when the HTTP response future fails before yielding a body
  stream. An incomplete HTTP 200 body never counts as acceptance. Deterministic callback-order
  coverage in `BoundedHttpTest` and loopback coverage in `PostHogCaptureClientTest` own this check
- If installation telemetry is implemented, separate JVM processes create one identity, share one
  daily claim and the counters, recover from a dead claim owner, ignore late completions after a
  preference change, tolerate lock contention, refuse to report on invalid state, and preserve the
  preference across upgrades
- If installation telemetry is implemented, the interactive disable review accepts `yes`, `no`,
  Enter, `privacy`, `y`, `n`, and `p`, defaults to No, repeats on invalid input, returns to the
  question after `privacy`, leaves the preference unchanged on Enter, end of input, cancellation,
  or a crash before confirmation, keeps a persisted disable across a later crash, does not
  overwrite a concurrent preference change on cancellation and reports that change in its outcome,
  succeeds without a review when already disabled, disables directly for non-interactive input and
  `--yes`, reports overrides truthfully, stays disabled across restarts and checks beyond the grace
  period, and `enable` resumes with the existing identity and counters
- If installation telemetry is implemented, a confirmed disable discards pending work and blocks
  later attempts, an in-flight request is described as not retractable, and a failed preference
  write is reported as an error instead of success
- If installation telemetry is implemented, transport tests cover acceptance, quota-limited
  responses recorded as deferrals rather than acceptance, validation failures, transient errors,
  header and body timeouts within one budget, bounded response reading, refused redirects, the
  absence of leaked headers, credentials, and host metadata, a missing token, an invalid endpoint
  override that leaves preference commands working, and no test contacts the production endpoint
- If installation telemetry is implemented, platform normalization distinguishes Windows 10, 11,
  and Server releases by build, macOS product releases from Darwin versions, fixed and rolling Linux
  releases, and runtime architectures, and treats malformed local strings and detector failures as
  unknown
- If installation telemetry is implemented, the installed wrappers dispatch the `telemetry`
  commands with documented help and exit codes on the supported platforms, the dashboard fixture
  produces the documented results, the bundled privacy text is readable offline, and the field list
  in the schema, the notice, and the privacy text stay synchronized by test

Automated erasure is an activation-gated extension of the installed profile. The authorization-only
PoC MUST NOT capture or delete events. The lifecycle runner MAY delete its own synthetic TEST data.
Ordinary validation MUST remain offline. A live capability probe MUST require explicit opt-in,
verify its test target against selected infrastructure state and live metadata, and record results
without credentials. Local signature verification and authenticated test invocations MUST NOT be
reported as successful public ingress, durable admission, or unattended erasure. The trial evidence
and remaining gates are recorded in [native erasure verification](docs/telemetry-erasure-research.md#es256-and-jose-rejected).

Offline contract checks MUST verify that acknowledgment retains empty-result flags. Maintainer
cleanup tests MUST verify that delayed event counts retain and report flags with late events and
archive only empty results whose fresh count remains zero.
Offline lifecycle-runner tests MUST resume completed operations with empty, incomplete and
person-bound complete flags, wait for private flag metadata before acknowledging, and reject
ambiguous bindings before acknowledgment. The runner MUST distinguish retention by both the
public outcome and the private flag kind.

Before a future automated-erasure implementation is accepted, ownership verification MUST work
when no enrollment event exists and when every event older than one year is unavailable. Public
capture events and mutable person properties MUST NOT establish or replace erasure authority.
Any required credential binding and operation state MUST have a lifetime independent of analytics
retention and person deletion. Enrollment MUST recover from a lost request, a lost response and a
client restart without allowing knowledge of an installation ID to recover or replace its secret.
For a design requiring enrollment, the client MUST persist its credential and confirm durable
enrollment before reporting under that identity. A lost acknowledgment MUST NOT strand reported
data or permit a second owner to claim the identity. These are release gates for the implementation. Production activation MUST NOT depend on
PostHog completing a deletion batch or the hosted observation reaching a final outcome.

Prefer supported PostHog-native proof of possession without revealing the credential on each
erasure request when it is simple to implement and maintain. Otherwise, within the same constraints,
a fallback trial MAY use a per-installation bearer secret over HTTPS, with the public
installation ID derived from a domain-separated SHA-256 hash of that secret. The client MUST
generate 32 random bytes using a cryptographically secure generator and persist them before
reporting. Routine analytics MUST contain only the derived ID. The erasure service MUST derive
the target from the credential and MUST NOT accept caller-selected deletion scopes. Knowledge of
the public ID alone MUST NOT authorize erasure. Missing or malformed credentials MUST NOT produce
an unfiltered deletion. The service MUST remain entirely PostHog-hosted. Accepting this credential
model does not waive the scoped-deletion, retry, retention or unattended-completion gates.
Both designs MUST preserve ownership verification beyond the one-year analytics window without
requiring periodic credential or public-key retransmission.

The development-only [ownership PoC](docs/telemetry-erasure-research.md#ownership-proof-options) demonstrates public native
HMAC and bearer authentication. HMAC is the selected ownership component for implementation.
Its live runner MUST require explicit opt-in, verify the managed TEST binding, and create only
authorization-only functions with no capture or deletion capability. It MUST record cleanup
results. Its stateless verification and accepted concurrent replays MUST NOT be reported as durable
job admission or completed erasure. Lost HMAC issuance responses MAY be abandoned before any client
report uses that ID; the client MUST persist the replacement credential before reporting.

Automated erasure validation MUST cover concurrent disable during issuance, atomic credential
persistence, secret redaction, pending/accepted/complete/refused status, restart retries, prevention
of enable before completion, stable installation identity after resumption and fresh reporting
periods. Ordinary CI uses loopback endpoints. The hosted TEST lifecycle runner MUST record physical
completion separately from acceptance, verify exact old-period event absence and unrelated canary
survival, then repeat under a second period and replay the first request.

## 18. Implementation Checklist (Definition of Done)

Use the same validation profiles as Section 17:

- Section 18.1 = `Core Conformance`
- Section 18.2 = `Trello Workflow Conformance`
- Section 18.3 = `Extension Conformance`
- Section 18.4 = `Real Integration Profile`

### 18.1 REQUIRED for Conformance

- Workflow path selection supports explicit runtime path and cwd default
- `WORKFLOW.md` loader with YAML front matter + prompt body split
- Typed config layer with defaults and `$` resolution
- Dynamic `WORKFLOW.md` watch/reload/re-apply for config and prompt
- Polling orchestrator with single-authority mutable state
- Trello tracker client with candidate fetch + state refresh + terminal fetch
- Trello normalization that distinguishes card archived state, list archived state, board archived
  state, and per-card deleted/not-found state
- Trello API rate-limit handling for `429` responses
- Trello auth handling with credential redaction
- Workspace manager with sanitized per-card workspaces
- Workspace lifecycle hooks (`after_create`, `before_run`, `after_run`, `before_remove`)
- Hook timeout config (`hooks.timeout_ms`, default `60000`)
- Coding-agent app-server subprocess client using compatible app-server protocol handling
- Codex launch command config (`codex.command`, default `codex app-server`)
- Strict prompt rendering with `card`, compatibility alias `issue`, and `attempt` variables
- Exponential retry queue with continuation retries after normal exit
- Configurable retry backoff cap (`agent.max_retry_backoff_ms`, default 5m)
- Reconciliation that stops runs on terminal/non-active/deleted Trello states
- Reconciliation termination policies that suppress retry for terminal/deleted/board-out-of-scope/
  non-active cards and retry stalled cards
- Workspace cleanup for terminal cards, startup sweep + active/retry transition
- Claim-before-spawn dispatch behavior with a pending running entry before worker spawn and unique
  per-spawn worker identity checks on worker-originated events
- Structured logs with `card_id`, `card_identifier`, and `session_id`
- Operator-visible observability, structured logs; OPTIONAL snapshot/status surface

### 18.2 REQUIRED for Trello Workflow Conformance

Required when the workflow expects the agent to perform Trello handoff transitions:

- Scoped Trello write-capable client-side tool, MCP tool, or documented equivalent.
- `trello_tools` policy enforcement before every Trello tool request.
- `trello_tools.enabled=true` for the standardized `trello_rest` tool, or equivalent documented
  enablement for non-`trello_rest` tools.
- Trello tool execution context includes the active worker session's current card ID and resolved
  board ID.
- Ability to perform every Trello write the workflow tells the agent to perform.
- Ability to add comments to the current card when the workflow uses comment handoff and
  `trello_tools.allow_comments` permits it.
- Ability to move the current card to allowed board-local lists.
- Ability to maintain the current-card `## Codex Workpad` comment when the workflow uses the workpad
  pattern and `trello_tools.allow_comments` permits it.
- Ability to maintain the current-card managed blocker-recheck status when the generated workflow
  detects an exact stale blocker handoff and `trello_tools.allow_comments` permits it.
- Ability to add or update checklist items on the current card when the workflow asks for checklist
  writes and `trello_tools.allow_checklists` permits it.
- Ability to add policy-enabled URL attachments, such as GitHub PR links, when the workflow asks for
  URL attachment writes, the URL has no credentials, query string, or fragment, and
  `trello_tools.allow_url_attachments` permits it.
- Write operations are scoped to the configured board and current card unless explicitly allowlisted.
- If generic `trello_rest` is implemented, writes are classified and unclassified writes fail with
  structured policy errors.
- Destructive operations are disabled by default.
- Write-capable operations require a Trello token with write permission, or an operator-visible
  warning when startup cannot verify write capability without side effects.

### 18.3 RECOMMENDED Extensions (Not REQUIRED for Core Conformance)

- HTTP server extension honors CLI `--port` over `server.port`, uses a safe default bind host, and
  exposes the baseline endpoints/error semantics in Section 13.7 if shipped.
- HTTP server extension access-controls operational endpoints when bound to a non-loopback
  interface.
- Repository-local agent skills follow Section 19.1 when generated workflows reference skills.
- Deployment host path access follows Section 19.2 when operators expose files outside managed
  workspaces.
- The opt-in Java live E2E harness follows Section 19.3 when external Trello credentials are
  supplied.
- Local installer and onboarding commands follow Section 19.4 when this repository's one-liner
  scripts or `setup-local` command are used.
- Java repository quality gates follow Section 19.5 for this repository's maintained implementation.
- The pre-handoff Codex review loop follows Section 19.7 unless a workflow sets its round limit to
  `0`.
- Installation usage reporting follows Section 19.9 when this repository's installed copies report
  daily heartbeats.
- `trello_rest` client-side tool extension exposes scoped Trello REST access through the app-server
  session using configured Symphony auth.
- `trello_rest` client-side tool extension disallows destructive operations by default.
- The opt-in follow-up card tool follows Section 11.7 when `trello_tools.follow_up_cards.enabled` is
  true.
- TODO: Persist retry queue and session metadata across process restarts.
- TODO: Make observability settings configurable in workflow front matter without prescribing UI
  implementation details.
- TODO: Add pluggable tracker adapters beyond Trello.

### 18.4 Operational Validation Before Production (RECOMMENDED)

- Run the `Real Integration Profile` from Section 17.9 with valid credentials and network access.
- Verify hook execution and workflow path resolution on the target host OS/shell environment.
- If the OPTIONAL HTTP server is shipped, verify the configured port behavior and loopback/default
  bind expectations on the target environment.
- Verify that the Trello token has read permission for scheduler-only deployments and write
  permission only when write-capable Trello tools are intentionally enabled.
- Verify proactive local Trello rate limiting against documented API-key and API-token limits when
  the implementation chooses to ship local throttling.

## 19. Java Implementation Extension Profiles

The profiles in this section document optional behavior shipped by this Java repository. They are not
required for a language-agnostic Symphony-for-Trello implementation, but they are part of this
repository's supported behavior when the corresponding files, commands, or deployment paths are used.

### 19.1 Repository-Local Agent Skills

Generated workflows MAY reference repository-local Codex skills to keep `WORKFLOW.md` readable while
still giving the agent detailed operational procedures.

When this profile is used:

- skill files live under `.codex/skills/<skill-name>/SKILL.md`
- the workflow prompt names the skills that are relevant for the current board workflow
- skills are instructional prompt context for the coding agent, not Java runtime plugins
- missing or ignored skills MUST NOT break scheduler startup, but can reduce agent behavior quality
- if the rendered prompt references this Java implementation's shipped namespaced skill paths, the
  runtime SHOULD install those skills into the per-card workspace after workspace sync hooks and
  before Codex starts so deployed workspaces do not depend on the target repository containing
  Symphony-specific skill files
- prompts that do not reference the namespaced shipped skill paths SHOULD keep their existing
  workspace shape, such as hand-authored workflows that expect an empty workspace root, so the
  runtime never adds skill files a workflow's prompt does not use
- when the per-card workspace is a Git checkout root, this Java implementation SHOULD keep shipped
  skill files out of normal `git status` output for the target repository
- skills that cause Trello writes still rely on the scoped Trello tools from Section 10.5 and the
  `trello_tools` policy from Section 5.3.7
- skills MUST NOT require the agent to read Trello API keys, Trello tokens, Codex auth files, or
  other deployment secrets

This Java repository ships skills for Trello workpad updates, Trello handoff, PR feedback sweeps,
repository sync, commits, push/PR preparation, merge flow from `Merging`, and live-run debugging. The
runtime packages those skills and refreshes them under a per-card workspace's
`.codex/skills/symphony-trello-*` directories before starting Codex when the rendered prompt
references them. The recommended generated workflow references those skills only as supporting
instructions. The workflow front matter and scoped tools remain the authoritative runtime controls.

GitHub commit authoring extension:

- when generated workflows create commits for work that may be published as a GitHub pull request,
  the commit skill SHOULD first reuse a task-checkout-local Git author when both `user.name` and
  `user.email` are configured and the checkout-local `symphony-trello.github-author-verified`
  marker is `true`
- when the task checkout has no complete workflow-verified local Git author, the commit skill SHOULD
  resolve the authenticated GitHub login with the same GitHub CLI authentication context used for PR
  publication and configure the task checkout's Git author name from that login before the first
  commit is created
- the preferred author email is the user's public GitHub email when available, otherwise an actual
  GitHub noreply address returned by the authenticated account's email API
- GitHub CLI auth used for PR-bound work SHOULD have the email-read scope required by the account
  email API when the public email may be absent
- the workflow SHOULD NOT guess a noreply address format when the account email API does not return
  one
- push-time author verification SHOULD fail closed when the default branch, merge-base range, or PR
  commit author set cannot be verified
- if identity lookup fails before PR-bound commits are created, the workflow SHOULD block visibly
  instead of using a generic fallback author
- before moving a card to `Human Review`, generated workflows SHOULD verify that every commit in the
  PR range is authored with the authenticated GitHub login and email, including commits that already
  existed when continuing an existing PR
- a PR with any commit authored as a generic Codex identity SHOULD NOT be treated as ready for human
  review
- generated workflows MAY explicitly allow an author-only rewrite of the current non-default task PR
  branch, followed by `git push --force-with-lease --force-if-includes`, when the PR range contains
  wrong-author commits
- an author-only rewrite MUST NOT change the author of a commit on a pull request that another person
  opened, or of a commit that the source host links to another person's account. The workflow MUST
  stop and report those commits instead, and it MUST also stop when it cannot look up the owner of
  the pull request or of a published commit
- a rewritten branch MUST be pushed with a lease that makes Git refuse the push when the remote branch
  has commits that the rewrite did not start from
- generated workflows SHOULD NOT rewrite the default branch, an unnamed branch, or a branch that
  contains unrelated human-owned work only to fix author metadata
- local-only or no-push work MAY use the existing local Git identity because no GitHub PR author
  identity is needed
- commit messages SHOULD follow the target repository's documented convention, such as
  `CONTRIBUTING.md`, before applying this repository's preferences
- when no documented convention exists, the workflow SHOULD inspect recent default-branch commit
  subjects and infer a clear existing style; histories with no commits, one commit, no reachable
  default branch, or mixed styles SHOULD be treated as inconclusive and fall back to Conventional
  Commits

GitHub issue assignment extension:

- before implementation starts, and after any stale-blocker check allows the card to continue,
  GitHub-enabled generated workflows SHOULD tell the agent to assign the GitHub issues the card
  clearly implements to the authenticated GitHub account
- the agent SHOULD confirm the assignment by reading the issue's assignees back, because GitHub can
  drop an assignee without an error when the account lacks permission
- only issues in the repository selected for the card qualify; pull requests, issues from other
  repositories, issues mentioned only as context, and issue-like text that does not resolve to an
  issue SHOULD NOT be assigned
- assignment SHOULD use the existing GitHub CLI authentication and MUST NOT require new credentials
  or another GitHub access path
- a failed or skipped assignment, for example because of missing auth, missing permission, or an
  unresolvable issue, MUST NOT block the implementation; the workflow SHOULD record which issue was
  not assigned and why in the workpad, or in the final response when workpad tools are disabled
- generated workflows without GitHub integration MUST NOT include the assignment instruction

GitHub pull request publication extension:

- generated workflows SHOULD create ready-for-review, non-draft pull requests by default
- generated workflows SHOULD create draft pull requests only when the Trello card explicitly asks for
  a draft PR
- if a draft pull request already exists for completed repository-changing work and the card did not
  ask for draft, generated workflows SHOULD mark it ready for review before moving the card to
  `Human Review`
- before creating or updating a pull request body, generated workflows SHOULD inspect the target
  repository's default/base template source rather than task-branch-only template files
- generated workflows SHOULD inspect supported repository-local single-template locations under
  `.github/`, the repository root, and `docs/`, matching `pull_request_template` filenames
  case-insensitively with supported `.md` or `.txt` extensions
- if no single-file template is selected, generated workflows SHOULD inspect
  `PULL_REQUEST_TEMPLATE/` directories under `.github/`, the repository root, and `docs/`
- when a PR template is selected, generated workflows SHOULD preserve its headings, checklists, and
  prompts while filling concrete task details, implementation summary, validation, caveats, and
  linked Trello/GitHub context
- if no PR template exists, generated workflows MAY use the normal generated PR body
- if multiple directory template candidates exist and no Trello card or repository instruction
  selects exactly one, generated workflows SHOULD block or ask for human input instead of guessing

GitHub merge extension:

- before merging from `Merging`, generated workflows SHOULD sweep top-level PR comments, inline
  review comments, review states, review threads, Codex review comments, and checks
- generated workflows SHOULD resolve addressed GitHub review threads when the authenticated GitHub
  user can resolve them
- generated workflows MUST NOT merge while actionable feedback, required reviews, mergeability,
  required checks, auth, or repository policy remain unresolved
- if a review thread cannot be resolved because of permissions or API limitations but the feedback is
  otherwise addressed, generated workflows MAY merge only when the unresolved thread and reason are
  recorded clearly

### 19.2 Deployment Host Path Access Profile

Deployed Symphony should expose host paths explicitly. The default posture is that Codex can read and
write Symphony-managed workspace paths, but not arbitrary host files.

When this profile is used:

- undeclared host paths are blocked by default for security reasons
- an operator may allow one or more files or folders with documented setup options, workflow config,
  or environment settings
- allowed host paths SHOULD be reflected in Codex's `workspaceWrite` writable roots when that
  sandbox mode is used
- setup and generated workflow guidance document the equivalent `--add-path`,
  `codex.additional_writable_roots`, and `SYMPHONY_CODEX_ADDITIONAL_WRITABLE_ROOTS` settings
- a less strict Codex inner sandbox MAY be enabled for trusted workflows only when the surrounding
  host or service boundary intentionally allows that access
- blocker comments for filesystem access problems SHOULD explain that the requested file or folder
  is inaccessible because undeclared host paths are blocked by default, SHOULD point to the
  documented setting that relaxes access, and MUST NOT copy absolute host paths, per-card workspace
  locations, account names, or deployment-specific paths into Trello-visible text

Generated workflows SHOULD prefer writable per-card checkouts over editing shared host checkouts.
They MUST classify repository need before applying a missing-source blocker. Repository-independent
work without repository-relative references can run without a selected source. A fully qualified
GitHub issue or pull request URL is a direct external action target and does not require a checkout
when the card asks only for an API action. Repository-relative references require repository identity.
One unambiguous identity in ordinary card context MUST be sufficient and, when files are needed, the
agent MUST derive its normal credential-free clone URL and prepare a per-card checkout. A selected
remote URL also supplies identity without requiring a checkout. A selected local path or `file://`
source can supply identity only when read-only inspection finds exactly one explicit, unambiguous
compatible remote. Otherwise, the agent MUST block and request a fully qualified repository URL
together with the issue or pull request number. It MUST NOT derive identity from the local path,
directory name, or branch. Repository-changing work requires a usable identity and checkout.

The agent MUST append runtime repository-source context after the persisted workflow prompt. Runtime
source selection, task classification, and source blocker decisions in that final context supersede
conflicting earlier workflow guidance. In particular, a no-source runtime context MUST tell Codex to
ignore legacy unconditional missing-source blockers and classify the current task before deciding
whether an absent source blocks it. Existing workflow files do not require regeneration for this
upgrade behavior.

Repository context is selected in this order: explicit Trello card repository URL or local checkout
path, one unambiguous repository identity in ordinary card task context, workflow
`repository.default_url`, workflow `repository.default_path`, and no repository. Explicit Trello
card sources use a labelled line such as `Repository URL: <url>`,
`Repository path: <path>`, `Local checkout: <path>`, or `Repository: <url-or-path>`. Ordinary
unlabelled web links are not explicit source declarations, but clear task context can still supply
repository identity. Each source declaration is read from one
logical line. If multiple declarations are present, they MUST all name the same source. URL labels
and `repository.default_url` accept credential-free HTTP(S), username-only `ssh://`, SCP-style SSH,
and `file://` URLs. Path and checkout labels accept local checkout paths. Generic `Repository:`
labels accept either form. HTTP(S) source URLs MUST NOT include user info, query strings, or
fragments. URI paths MAY keep safe percent-encoding, but encoded or literal control characters are
invalid. A valid selected source suppresses lower-priority fallbacks, and an invalid explicit Trello
card source does not fall back. Existing workflow `repository.default_url` values preserve
compatibility by normalizing outer token wrapping and trailing prose punctuation before validation;
a default URL that becomes a valid selected source through that normalization is not malformed.
Every explicit source that wins selection is validated with a read-only probe. Workflow defaults are
fallbacks and are not validated or prepared when ordinary card context clearly identifies another
repository. Validation does not create a
checkout or write to the selected source. A selected source that remains malformed, is unavailable,
unreadable, or uncheckoutable blocks even when the card is otherwise repository-independent; it is
not treated as an absent source.
A valid selected source does not make repository-independent work repository-changing. Repository
identity MUST NOT be inferred from unrelated checkouts, prior cards, or workspace residue.

When a workflow `repository.default_url` remains malformed after compatibility normalization,
exactly one unambiguous card repository identity overrides that unused fallback. Full issue and
pull-request URLs remain direct and checkout-free for API-only work. For repository-changing work, a
full repository, issue, pull-request, or file URL, `owner/repository`, or equivalent single identity
selects the card repository. With no card identity, the malformed workflow URL blocks
unconditionally, including for repository-independent work; conflicting identities also block. A
lower-priority `repository.default_path` never establishes identity or replaces the invalid selected
URL. It may be considered only after exactly one card identity overrides the URL and read-only Git
remote inspection confirms the path matches that identity. An invalid lower-priority path does not
affect a higher-priority valid URL.

Only when the classified task needs repository files, the agent should prepare a separate writable
task worktree under the per-card workspace. For a selected remote, including an explicit card remote,
a configured `repository.default_path` remains a non-authoritative checkout candidate. The agent uses
it before discovery only after read-only Git remote inspection proves it matches the already selected
identity; the path never establishes identity merely because it is configured. An explicitly selected
local path does not receive a second path candidate. Otherwise, the agent searches accessible local
checkouts by Git remote identity and reuses one unambiguous match without cloning; it clones only when
none exists. From the reused or new repository, it fetches the remote default branch before creating
the worktree from that fresh branch. An explicit card branch, ref, base, or checkout arrangement
overrides this behavior.
The agent should not edit a shared checkout worktree directly unless the Trello card explicitly
requests direct work, the checkout is writable, and deployment filesystem policy permits it,
including Git metadata writes when direct commits are required. `--add-path <checkout>` is not a
direct-checkout commit guarantee. This preserves the security default while still allowing cards to
reuse existing host repositories when an operator has allowed access, and it keeps the workspace root
available for runtime-managed metadata such as Codex skills.

### 19.3 Opt-In Java Live E2E Harness

Live Trello and real-Codex verification is environment-dependent. This repository therefore keeps
normal CI deterministic while providing an opt-in Java integration-test harness and documented manual
strict real-Codex procedures.

When this profile is used:

- normal `verify` MUST NOT require Trello credentials or live Codex execution
- opt-in live tests MUST require explicit credentials or flags before touching Trello
- this Java repository uses `SYMPHONY_RUN_LIVE_E2E=1` for fake-Codex live Trello checks and
  `SYMPHONY_RUN_REAL_CODEX_DOCKER_E2E=1` for the slower real-Codex Docker live check
- live tests SHOULD create isolated disposable Trello boards or cards
- deterministic fake-Codex live tests SHOULD run before strict real-Codex checks
- strict real-Codex checks SHOULD wait for Trello handoff and `/api/v1/state` to drain to zero
  running and retrying entries before reporting success
- live verification loops SHOULD poll Trello comments and the card's current list, not only local
  service state
- live test output and committed documentation MUST avoid leaking Trello tokens, private board IDs,
  private card IDs, private project names, account names, or private host paths

### 19.4 Local Installer And Plan B Onboarding Profile

This Java repository ships an OpenClaw-inspired local onboarding profile. The public install scripts
download versioned GitHub Release archives by default. Java setup code owns Trello, Codex, GitHub,
board, and workflow decisions so shell and PowerShell do not duplicate product behavior.

When this profile is used:

- `install.sh`, `install.ps1`, `uninstall.sh`, and `uninstall.ps1` are stable public entrypoints for
  first install, update-oriented reruns, and conservative uninstall
- `install.ps1` and `uninstall.ps1` MUST read the same arguments the same way through `-File`, the call
  operator, and a script block. An option MUST replace only its own environment default and leave
  every other environment default effective. A value without an option name MUST be refused as an
  unknown option, and an option given more than once MUST be refused. The call operator and a script
  block MUST also refuse a public option with a value next to a named parameter with a text value,
  because PowerShell hides their order from the script
  ([ADR 0175](docs/adr/0175-bind-powershell-installer-parameters-by-name-only.md))
- the default installer MUST download a release archive, verify its SHA3-256 checksum from the
  release's `checksums.txt`, and unpack it into the installer-managed app directory. It MUST NOT
  require Git or Maven for the default release-archive path
- installer and uninstaller output MAY use color to accent headings and status words, but every
  status MUST stay readable from its words alone. `NO_COLOR` set to a non-empty value MUST turn color
  off. `CLICOLOR_FORCE` set to a non-empty value other than `0` MAY turn color on for redirected
  output. Otherwise the scripts MUST NOT color output when `CLICOLOR=0`, when `TERM` is `dumb`, or
  when output is not an interactive terminal, so redirected logs, CI output, and dry-run captures
  stay free of escape sequences
- the release workflow MUST publish a Sigstore attestation bundle for the release assets, signed
  without a long-lived key by the release workflow on the default branch. For releases from the
  first signed release onward, when GitHub CLI 2.65 or newer with `gh attestation verify` is installed, the
  default installer MUST verify the downloaded archive against that bundle with that signer identity
  before unpacking, and MUST stop without unpacking when the bundle download or the verification
  fails. When GitHub CLI is absent, is older than 2.65, or lacks `gh attestation verify`, or the release predates the
  first signed release, the installer MUST keep the checksum check, print one note that the
  signature was not checked, and continue
- the installer MAY support an explicit source-checkout mode for development and testing. In that
  mode it MUST clone or update the configured Git ref, run the Maven wrapper to build the packaged
  Quarkus app, and keep the rest of setup behavior equivalent to release-archive installs
- the installer MUST detect the supported OS/architecture, a Java 25+ JDK including `javac`, Codex
  CLI, and Codex CLI authentication before delegating to product setup. Source-checkout mode MUST
  also detect Git. Supported local platforms are macOS arm64/amd64, Linux arm64/amd64, WSL2 through
  the Linux path, and best-effort native Windows PowerShell on amd64/arm64. WSL2 with the Linux
  installer is the recommended Windows setup path
- missing Java, Codex CLI, Codex npm-fallback Node/npm, or source-checkout Git prerequisites MUST
  produce concrete assisted installation. The installer MUST reuse an existing authenticated Codex
  CLI first and otherwise fall back to a user-local Codex npm install under the installer-selected
  cache path. Node/npm MAY be reused from `PATH` or installed through the platform package manager.
  The installer MUST ask before privileged or system-wide commands and print the exact install steps
  first
- on immutable Linux systems that use `transactional-update`, the installer MUST combine missing
  package-manager prerequisites it can know up front into one `transactional-update` package command,
  stop after that command succeeds, and tell the operator to reboot and rerun the installer. It MUST
  NOT continue as if newly scheduled packages were already available in the current system snapshot
- if Codex CLI authentication is missing, the installer MUST ask whether the machine can open a
  browser before choosing `codex login` or `codex login --device-auth`
- on native Windows, `setup-local` MUST find tools it starts by bare name, such as `codex`, through
  `PATH` and `PATHEXT` like the Windows shell. It MUST start a `.cmd` or `.bat` match, such as the
  npm `codex.cmd` shim, through `cmd.exe` with each argument unchanged, and MUST fail the launch
  instead of passing an argument that `cmd.exe` would change
- when an interactive setup command's waiting thread is interrupted, it MUST terminate the launched
  process and its descendants and preserve the caller's interrupted status
- `setup-local` is the Java-owned setup/check command for local onboarding
- `setup-local check` MUST validate core prerequisites, Codex auth, Trello credentials and member
  identity when credentials are available, GitHub auth for GitHub-enabled boards, workflow existence
  and parseability, connected-board manifest consistency, configured local server status per board,
  and port conflicts per board without changing Trello or workflow files
- managed local starts and `setup-local check` MUST verify real local HTTP health. A PID file or
  process command line is not sufficient proof that Symphony is managing a board
- local HTTP health MUST compare both the expected workflow path and Trello board id or key before
  reporting that a worker is managing the expected board. The local status endpoint MUST be available
  to loopback clients only because it exposes local workflow paths
- `setup-local repair-port --board NAME` MUST repair only the selected connected local workflow by
  assigning the next free managed HTTP port and updating the workflow plus connected-board manifest
- `setup-local --dry-run` reports planned setup work without changing Trello or workflow files. For a
  connected board whose registered workflow path stays in use, it MUST report that path
- when `--codex-model` is omitted and the installed Codex catalog lists visible models, guided
  `setup-local` MUST offer the numbered model picker from Section 5.3.6, including an other-model
  choice that accepts any non-blank single-line model id
- guided `setup-local` MUST collect and validate an optional `repository.default_url` before Codex,
  GitHub, Trello, credential-persistence, or workflow-write side effects. A blank answer keeps the
  generated workflow repository-general, and dry-run MUST NOT prompt
- setup diagnostics MUST redact both `--repository-url URL` and `--repository-url=URL` forms
- the command shown in a `setup-local` failure report or in `diagnostics` output MUST include every
  option the parsed request carries, under a name the parser accepts, with private values redacted in
  public-safe output. `--endpoint` MAY be omitted when it has its default value. Reported commands
  MUST quote a value that needs it for the shell that started the command, and redaction MUST NOT
  change an option name that contains a private value
- an unexpected setup failure in an interactive terminal MAY offer a local Codex investigation before
  the GitHub issue offer; the investigation MUST be opt-in with a default of no, MUST receive only
  sanitized prompt text, MUST fall back to the issue offer when Codex is unavailable or fails, and
  MUST NOT be offered for expected failures, non-interactive runs, or runs started by a Codex
  investigation
- regeneration performed by `setup-local configure-github` MUST preserve existing raw
  `repository.default_url` and `repository.default_path` values, including environment references
- when `setup-local` chooses a default managed HTTP port, it MUST avoid ports reserved by connected
  workflows and ports already accepting connections on localhost
- setup MUST separate installer-managed app files from user data. Local credentials, workflows,
  connected-board metadata, workspaces, and state/log files are user data
- on generic Linux, macOS, and WSL2 installs, default local paths SHOULD follow the user's XDG-style
  homes: app and workspaces under the data home, config under the config home, state/logs under the
  state home, and dependency caches under the cache home
- installer-managed `setup-local` MUST pass its selected state home to managed worker startup.
  Direct advanced `setup-local --state-home PATH` use MUST store managed worker PID files and logs
  below `PATH`. Setup handoff commands MUST retain an explicit state-home selection. The option
  applies to that command and does not change the installed default. When an installed wrapper
  receives its own installed config directory explicitly,
  it MUST retain the installed workspace and state roots unless the user explicitly overrides them
- until the migration contract tracked by
  [GitHub issue #678](https://github.com/martin-francois/symphony-trello/issues/678) is removed, an
  update MUST inspect both the configured state home and the former config-sibling `state` directory
  for managed worker PID files, stop managed workers tracked in either location, and restart them in
  the configured state home. It MUST NOT silently use the legacy directory for new PID files or logs,
  and it MUST preserve existing legacy logs as historical data. It MUST preserve unrelated processes
  and their state files in the shared legacy directory. A live worker with the selected app-home
  marker MUST also match a workflow in the selected configuration's manifest, which
  `SYMPHONY_TRELLO_MANIFEST` can select. Otherwise,
  the installer MUST refuse the update before stopping workers or replacing application files
- an update MUST download, verify, and unpack the release, or finish the source build, before it
  stops a worker. After the stop it MUST check worker ownership again and MUST take the installed
  app offline before a last check for live workers. It MUST stop only the workers that it recorded,
  and a worker whose PID file appears later MUST keep running and end the update before the
  replacement. When the update fails between the stop and the replacement, the installer MUST put
  the previous app back and start the workers and the card helper that it stopped again. A card
  helper that does not start MUST NOT keep the workers stopped
- only one installer at a time MAY recover, stage, or replace an app. A second one MUST stop with an
  error before it touches the app, its workers, or the card helper, and an installer that was killed
  MUST NOT block the next one. Installers MUST NOT restore, delete, or move files into a set-aside
  or staging directory that no installer created, also when it appears during the update. An
  installer MUST check the app path again after the download or build and MUST NOT mark, move, or
  delete a directory that another program put there meanwhile. A run after an interrupted update
  MUST delete the set-aside app only when the app path holds an app that an installer created, and
  otherwise MUST keep both. Different spellings of one prefix MUST share the lock and the set-aside
  directory. A cleanup of a replaced app that fails or stops halfway MUST NOT fail the update or
  block a later one
- before the first stop, an update MUST record the connected workflows that have a managed PID file
  in `update-restart-workflows.txt` in the config directory, one path per line. It MUST restart
  exactly those workflows, MUST leave boards that were stopped before the update stopped, and MUST
  delete the record once they run, except for entries that belong to another manifest that uses the
  same config directory. A start record that names another workflow MUST take precedence over an
  equal file name, whether or not it also names an env file. A worker that ended MUST be restarted
  also when another program now has its PID, and that program MUST keep running. When the installer
  cannot tell which of several workflows with the same file name a PID file belongs to, it MUST say
  so. A guided run without a recorded workflow starts every connected board. The installer MUST
  refuse a record path that is a directory or a link before the first stop
- a later installer run MUST restart the workflows an interrupted update left in the record and MUST
  restore an app that update had taken offline. It MUST NOT start those workflows before the update
  succeeded. An update that fails after the replacement MUST name each recorded workflow that may
  still be stopped and the command that starts it, and the command for a stopped card helper
- `start` and `stop` MUST remove the workflow they handled from that record after success, so an old
  record never overrides a later choice. A start that imports a recorded workflow MUST add the managed
  copy to the record before it publishes the connection, and MUST remove both only after the worker
  runs. A failure to update the record MUST be reported and MUST NOT fail the command. A stop with
  `SYMPHONY_TRELLO_INSTALLER_UPDATE=stop`, which only the installed systemd service sets, MUST keep
  the record
- on openSUSE MicroOS-like Linux hosts, and on other Linux hosts with the same storage topology,
  where the user's home is on the small root-backed filesystem and `/var` is a separate larger
  mutable filesystem, the POSIX installer SHOULD place heavy Symphony app, workspace, state, config,
  and cache data under a user-owned `/var/lib/symphony-trello/users/<user>` layout unless explicit
  path overrides are supplied
- when the user's home resolves into `/var`, the POSIX installer SHOULD keep the logical XDG paths
  under `$HOME` and MUST NOT reject the install only because a home path component is a symlink that
  resolves under that trusted home
- installer and uninstaller path validation MUST reject broad dangerous paths while allowing safe
  symlinked paths that resolve inside the user's real home or the selected MicroOS data root
- the POSIX installer MUST write an install context outside the app directory, including stable
  default context locations under `$HOME`, so uninstall and update-oriented reruns can rediscover the
  selected app, config, workspace, state, cache, command, and layout paths without requiring the
  original flags
- uninstall MUST preserve the current config, workspaces, and state directories by default and remove
  them only when the matching local-data cleanup scope was explicitly requested
- POSIX uninstall MUST use the install context before falling back to default path resolution and
  SHOULD delete nested btrfs subvolumes under requested cleanup targets before using a plain
  recursive file delete. When a requested cleanup target is itself a btrfs subvolume, POSIX uninstall
  SHOULD delete nested subvolumes deepest first, then delete the target subvolume
- GitHub integration is optional; a missing GitHub account, GitHub CLI, or GitHub auth MUST NOT
  block a non-GitHub local workflow. When a user requests GitHub integration and GitHub CLI is
  missing, setup MUST offer assisted GitHub CLI installation where the platform helper knows a
  command, run `gh auth login`, and verify `gh auth status`
- setup MUST decide GitHub integration before creating or importing a Trello board because the list
  set and workflow prompt depend on that decision
- GitHub-enabled existing-board import MAY create a missing `Merging` list after the user has
  selected or requested GitHub integration. `setup-local configure-github` MUST be able to upgrade
  an existing connected non-GitHub board in place instead of forcing a new board connection
- GitHub-enabled generated boards include `Merging` and PR publication/merge workflow guidance
- non-GitHub generated boards MUST NOT create `Merging`, include it in active states, or require PR
  publication/merging before `Human Review`
- setup MUST write ignored local Trello credentials after the user provides them directly and MUST
  redact secret values in terminal output. Credentials already supplied through real environment
  variables or an existing dotenv file MUST NOT be copied into another dotenv file.
- when setup writes directly provided credentials to a dotenv file whose `TRELLO_API_ENDPOINT`, or
  its absence, would bind them to another endpoint than the `--endpoint` setup used, it MUST write
  `TRELLO_API_ENDPOINT=<that endpoint>` to the same file and say so, so the worker it starts can
  send them there (Section 6.1)
- when standard input and output are an interactive terminal on Linux, setup prompts SHOULD support
  basic line editing, such as moving the cursor with the left and right arrow keys. Other platforms
  keep the JDK default until issue #817 verifies their terminal behavior. Setup MUST keep secret
  input such as the Trello token hidden and out of any recallable input history. Ctrl+C at a prompt
  MUST end setup with exit status 130 and without a stack trace or setup failure report. Redirected
  or piped input MUST be read as plain lines without terminal control handling.
- setup MUST reject local dotenv output paths that are not ignored by this repository's default
  `.env` ignore patterns
- if setup writes credentials to a non-default dotenv file, the managed-run wrapper MUST provide a
  way to start the workflow with that same dotenv file instead of requiring credentials to be copied
  into the default `.env`
- setup MUST allocate filesystem-safe workflow filenames from board-name slugs and choose
  non-conflicting local ports without asking in the simple path
- setup MUST keep Codex's workspace sandbox enabled by default and record explicit additional
  writable roots only when the user opts into extra path access
- setup MUST ask before recording `dangerFullAccess` and explain that it disables Codex's
  command/filesystem sandbox without granting OS privileges
- interactive setup MUST ask for workspace access and `dangerFullAccess` only after the Trello board
  has been created, connected, imported, or selected for upgrade
- setup MUST start the managed local worker in the simple path unless `--no-start` or an equivalent
  explicit skip option is used
- the Java setup command MUST remain the sole owner of the final good-to-go handoff text. Installers
  MUST defer that handoff until managed worker startup, service-manager configuration, lingering
  reporting, and any direct-start fallback have completed successfully
- the final installer handoff MUST be the last user-facing completion block, MUST pair every
  connected Trello board with its normalized workflow path, and MUST end with
  `symphony-trello status` plus one shell-correct `symphony-trello logs --workflow PATH` command for
  each connected workflow. If setup or managed-worker handling leaves the install unsuccessful, the
  installer MUST NOT print the handoff
- before any mutation, `install.sh` and `install.ps1` MUST print one plan that names the detected
  platform, whether the run installs or updates, the source (release version and asset location, or
  repository and ref with credentials redacted), and the app, config, workspace, state/log, and
  command paths, each once
- installer progress MUST be grouped into numbered phases (`[n/N] Title`) whose count the plan fixes
  before the first phase: prerequisites, install or update, guided setup and managed worker start or
  restart when onboarding runs, and managed worker restart when `--no-onboard` updates an install
  with managed workers. Each phase SHOULD print one result line per milestone, and both installers
  MUST use the same phase titles and status words
- installers MUST NOT echo routine low-level commands on success. When a routine command fails, the
  installer MUST name it with credentials redacted. Commands that need approval or terminal input
  MUST still be printed before they run
- when an installer exits with an error inside a phase, it MUST name the failed phase and print a
  recovery step on stderr after the error, MUST keep the error's exit code, and MUST NOT print the
  final handoff or a completion result. When the managed workers were started and only the card helper
  is missing, it MUST exit with status 3 and MUST say so and name the `card-helper start` recovery
  instead of a failed phase
- installer dry-run MUST show the same phases as a real run with `WOULD` lines, MUST NOT change files,
  and MUST NOT report that installation, setup, or startup succeeded
- `--no-onboard` MUST skip the setup phase and end with one installed or updated result plus one
  next-step command
- installer progress output MUST NOT rely on color, animation, emoji, or Unicode symbols to convey
  state, and MUST NOT emit terminal control sequences when output is redirected
- the final good-to-go handoff MUST name the `tutorial` command before its lifecycle commands
  unless setup asks about the guided tutorial right after the handoff
- interactive `setup-local` that creates or connects a board outside installer-deferred completion
  MUST offer the optional guided tutorial after the final handoff with
  `Want to try a guided walkthrough on a temporary Trello board? [y/N]`. A blank answer or end of
  input declines it. Non-interactive setup and installer-deferred setup MUST NOT ask. A tutorial
  failure MUST NOT turn a completed setup into a failed one
- after successful interactive onboarding, both installers MUST offer the tutorial through the
  installed `tutorial --offer` command after managed-worker handling, autostart configuration and
  the completed handoff. This optional question follows the final completion block. Dry-run,
  `--no-onboard` and execution without an interactive terminal MUST NOT offer it
- `tutorial --offer` MUST check for an attached input/output terminal before reading credentials or
  configuration. No, blank input and EOF MUST decline without Trello requests or configuration
  writes. Yes MUST run the existing tutorial and its temporary-board cleanup
- optional tutorial failure MUST preserve a successful install result. Cancellation MUST preserve
  installed files, connected-board configuration and autostart registration; it
  MAY retain the platform's interrupt exit status. Both outcomes MUST NOT report the completed
  worker-start phase as failed. Direct `tutorial` without `--offer` retains its existing behavior
- installer-to-Java completion coordination MUST remain process-local and MUST NOT be written to an
  autostart environment snapshot or inherited by a managed worker. A completion-only Java invocation
  MUST load only the connected board manifest and MUST NOT run prerequisites, prompts, Trello or
  Codex operations, worker starts, health/network checks, or file writes
- the local CLI invoked through the managed-run wrapper MUST provide status, logs, start, and stop
  commands through Java lifecycle services
- the guided `tutorial` command MUST create only one clearly named temporary Trello board with the
  recommended lists for the selected path and one sample card on it. It MUST NOT change connected
  boards, workflow files, the connected-board manifest, credentials, or repositories, and MUST NOT
  start a worker, run Codex, or create a pull request. It plays Symphony's part itself: it moves the
  sample card and writes a `## Codex Workpad` comment that says it is a tutorial demo
- the tutorial MUST cover `Ready for Codex`, dispatch to `In Progress`, the workpad, `Human Review`,
  rework through a new Trello comment plus a move back to `Ready for Codex`, the default of one card
  per board with `agent.max_concurrent_agents`, and the terminal `Done` list. The GitHub path MUST
  also cover the pull request line in the workpad, review on the pull request or the Trello card,
  and `Merging` with resolving addressed review threads where possible. The non-GitHub path MUST
  explain what GitHub integration adds, that setup adds `Merging` only when that integration is
  configured, and print `setup-local configure-github`. `--github` and `--no-github` select the path;
  otherwise the GitHub path runs when a connected board uses GitHub integration, and the setup offer
  uses the integration of the board setup just connected
- the tutorial MUST verify each user action through Trello API state. It MUST check at a bounded,
  gentle interval for a bounded window, then check only on request, and MUST let the user check now,
  have the tutorial perform the step, or stop. A wrong state MUST print the observed state, the
  expected list, card, or comment state, and the board URL
- the tutorial MUST end by asking `Archive the temporary tutorial board now? [Y/n]`, where a blank
  answer or end of input archives. `--no-cleanup` keeps the board without asking. Unless
  `--no-cleanup` is set, the tutorial MUST also archive the board after a failure and when the
  process is interrupted, for example by Ctrl+C. It MUST archive at most once and only the board it
  created in that run
- on Linux hosts with user systemd, setup SHOULD register an installer-managed user service that
  starts connected boards with `start --all` on login or reboot when the host allows user lingering.
  The service MUST accept exit status 3, so that a failed card helper does not stop running workers
- on macOS hosts, setup SHOULD register an installer-managed per-user LaunchAgent that starts
  connected boards with `start --all` when the user session loads. The workers and the card helper
  MUST keep running after that command exits. Install and update MUST start workers directly through
  the installed wrapper and check its result before reporting success;
  `launchctl` returns before the workers have started and does not confirm startup
- on native Windows hosts, setup SHOULD register an installer-managed per-user Scheduled Task that
  starts connected boards with `start --all` at user logon, and MAY fall back to a per-user
  Startup-folder command when task creation is denied
- installer-managed autostart SHOULD preserve prefixed runtime environment variables needed by
  connected workflows without copying them into the user's `.env` credential file
  On Windows, the private snapshot MUST also preserve `PATH` and `JAVA_HOME` from the validated
  installer environment so scheduled tasks use the same toolchain. Updates MUST refresh these values.
  Install and update MUST start workers directly through the installed wrapper and check its result
  before reporting success; scheduled-task submission alone does not confirm startup.
- hosts without supported service-manager autostart MUST keep `start --all` as the manual recovery
  path after restart or login
- local uninstall MUST stop managed processes before deleting installer-managed files
- local uninstall MUST preserve local credentials, workflows, connected-board metadata, workspaces,
  state/logs, Codex auth, GitHub auth, and Trello boards by default
- local uninstall MUST require explicit cleanup scopes such as config, workspaces, state/logs, or
  all local data before deleting user data
- local uninstall MUST NOT treat the installer-managed app confirmation as confirmation to delete
  user data; unattended user-data cleanup MUST require a separate explicit confirmation option
- local uninstall MUST require an installer marker before recursively deleting the app directory.
- deterministic CI MUST verify setup line editing, hidden secrets, input history, Ctrl+C exit status,
  and redirected-input fallback through `StreamTerminalLineEditingTest` on Linux. `SystemConsoleTest`
  MUST verify the platform gate and explicit provider override in child JVMs.
- deterministic CI SHOULD exercise the POSIX installer lifecycle beyond syntax checks by driving
  interactive prompts through a pseudo-terminal, using test doubles for external tools/services,
  verifying install, update, managed start/status, and uninstall cleanup behavior without real Trello,
  GitHub, or Codex side effects
- deterministic tests SHOULD check the installer transcript order for both installers: one plan,
  ordered phases, the handoff once and last, dry-run phases without success results, `--no-onboard`
  completion, and a named failed phase
- deterministic CI SHOULD exercise PowerShell installer smoke, option, and lifecycle paths on a
  native Windows PowerShell runner; local Linux machines MAY use the Microsoft .NET SDK container
  image through `scripts/pwsh-docker.sh` when a local PowerShell check is needed
- deterministic tests MUST compare `-File` with the call operator for both PowerShell scripts, and
  run both scripts through `Invoke-Expression`. On Windows they cover PowerShell 7 and Windows
  PowerShell 5.1
- native Windows CI MUST run a complete release-archive install with a real JDK in Windows PowerShell
  5.1, which the documented install command uses. A program that writes to its error output MUST NOT
  stop a PowerShell script unless it also fails and the script checks its exit status
- deterministic CI SHOULD run the PowerShell installer smoke and option paths through
  `scripts/pwsh-docker.sh` when a pull request changes that wrapper, so an update of the container
  image it pins is exercised before merge

#### 19.4.1 Generated Workflow Body Migration

Generated workflow bodies change between Symphony versions. This section is a permanent generated
workflow compatibility contract; [ADR 0095](docs/adr/0095-generated-workflow-body-migration.md)
records why it uses recorded generated bodies.

Terms:

- The workflow metadata is the YAML front matter from the opening `---` line through the closing
  `---` line. The workflow body is all text after the closing line, split as in Section 5.2.
- The source generated body is the body that the previously installed version generated for a
  workflow. The target generated body is the body that the running version generates for the same
  generation inputs.

Version provenance:

- Whenever setup writes a generated workflow (`setup-local` board creation or import,
  `setup-local configure-github`, `new-board`, and `import-board`), it MUST record the exact
  generated body, the Symphony version that generated it, and the generation inputs in
  `generated-workflows.json` beside the connected-board manifest. A failure to record MUST be
  reported as a warning and MUST NOT undo the finished setup. Before any requests, worker changes,
  or file writes, setup MUST reject a manifest path that resolves to the same file as this store
  and name a valid manifest choice. Setup MUST reserve every capitalization of the store filename
  on all filesystems. This covers normalized paths, symbolic-link aliases even when the target
  does not exist yet, and existing hard links. This validation MUST NOT prevent read-only
  diagnostics or recovery of an older collided manifest.
- The store keeps one record per workflow path: the latest body that Symphony generated, migrated,
  confirmed as already current, or recorded with `--mark-migrated`. Records remain until that
  workflow is regenerated, migrated, or marked again. The store is local user data, like the
  connected-board manifest.
- The JSON store has `formatVersion: 1` and a `workflows` list. Each record has `workflowPath`,
  `symphonyVersion`, `inputs`, and `body`. It keeps one record per absolute workflow path, replacing
  that record when setup regenerates the workflow. Other records, including unknown fields in
  their stored inputs, MUST remain unchanged. Unknown top-level fields MUST also be preserved.
- Readers MUST ignore unknown store, record, and input fields, so supported versions can read
  records written by a newer version. A newer version MUST give missing input fields defaults that
  render the older body. Removing or renaming a stored field is a breaking change; a future
  incompatible format MUST use a new format version and define its migration contract.
- A top-level `boards` member identifies connected-board data, not provenance. The store MUST
  refuse to read or update that file as provenance, including a mixed object already containing
  provenance fields. Migration MUST report the configuration problem before changing the file or
  any workflow; recovery MUST preserve the original data and separate the two file roles explicitly.
  Commands that only read provenance to fill in defaults, such as card commands, MUST treat that
  file as missing provenance.
- A workflow without a record is unversioned. Its inputs MAY be read from its current metadata in
  the shape setup writes, but the result MUST only be used to recognize a body that already
  contains the target generated body or to produce a manual-migration preview. Symphony MUST NOT
  assume that an unversioned workflow was generated by the installed version.

Discovery:

- The command MUST check only connected workflows from the selected config directory's manifest,
  or the one workflow selected with `--board` or `--workflow`. It MUST NOT scan directories for
  other workflow files.
- A workflow path that is a symbolic link, missing, unreadable, or not a regular file MUST be
  classified as needing a manual migration and MUST NOT be written.

Classification, in this order, compares texts after converting CRLF line breaks to LF:

1. No generated body change: the source and target generated bodies are equal. Nothing is shown
   as a migration, even when the body was customized.
2. Already current: the body contains the target generated body exactly once, alone or with other
   text before or after it, and every occurrence of the source generated body lies inside that
   block. The workflow is not changed; Symphony records the target body as the workflow's
   provenance.
3. Unchanged generated body: the whole body equals the source generated body.
4. User prefix and/or suffix: the source generated body occurs exactly once, with other text only
   before it, after it, or both.
5. Manual migration: the source generated body was edited, reordered, partly removed, or occurs
   more than once; old and new generated blocks both occur outside each other; the workflow is
   unversioned and not current; or the file cannot be parsed or safely written.

When one generated body contains the other, for example because a version only appended a section,
an occurrence of the shorter body inside an occurrence of the longer body belongs to that block and
does not count as a separate occurrence.

Interaction:

- The command MUST list every checked workflow with its classification before any write.
- Classes 3 and 4 MAY be migrated only after explicit confirmation, either per workflow or for all
  listed replaceable workflows at once. The explanation MUST state that only the body changes and
  that the migration gives the workflow the target version's workflow fixes and features. Before
  confirming class 4, the command MUST warn that kept additions can conflict with the new body.
- A migration MUST keep the metadata and the text before and after the source generated body byte
  for byte, and MUST write the target generated body in the body's existing line-ending style. A
  body without line breaks takes the style of the whole file. A body that mixes CRLF and LF line
  breaks has no single style, so the target generated body is written with LF.
- For manual migrations, an interactive run MUST write the target generated body next to the
  workflow as `<workflow file>.symphony-<version>-body.txt` when an inputs record or
  metadata-derived inputs are available, explain how to compare and copy it, print a durable link to the matching release
  documentation for release versions, and explain `--mark-migrated`, which records the target
  body as the workflow's provenance without changing the workflow. For a workflow outside the config
  directory, the explanation MUST first give the `start --workflow` command that applies the edited
  file to the managed copy.
- When `--mark-migrated` selects a connection by its external source and the body of the managed copy
  differs from the source, the command MUST fail with `setup_workflow_not_applied` and MUST NOT
  record anything.
- `--dry-run` MUST show the same classifications and proposed actions without writing any file.
- With `--non-interactive`, the command MUST NOT ask, MUST NOT change workflows, and MUST NOT write
  preview files. It reports the classifications and tells the operator to run the command in a
  terminal.
- Before a replacement, the command MUST copy the workflow to
  `<workflow file>.backup-<UTC timestamp>` with its file attributes, write a same-directory
  temporary file that keeps the original attributes where the platform supports it, check that the
  temporary file keeps the metadata and loads with the runtime workflow loader, replace the
  workflow atomically, and check the result again. When the final check fails, it MUST restore the
  backup. Every failure MUST be reported with the backup path and whether the original is in place,
  and the command MUST then fail as an unexpected setup failure that writes a sanitized
  troubleshooting report.
- After a migration, the command MUST print the backup path and explain how to restore it and how
  to return to the previous Symphony version.

Supported downgrades:

- Versions are ordered by Semantic Versioning 2.0.0 precedence, including pre-release identifiers,
  so `1.5.0-rc.10` is newer than `1.5.0-rc.9` and `1.5.0` is newer than both.
- When the source generated body comes from a newer version within the same major version, the
  same classification and confirmation flow applies. The command MUST say that the workflow was
  created for a newer Symphony version. When the operator declines, or only a manual migration is
  possible, it MUST warn that the newer workflow may mention features that the running version does
  not support and can behave unexpectedly.
- When `--from-version` or a recorded source version has a higher major version than the running
  version, the command MUST reject the downgrade, MUST NOT change any workflow, and MUST exit
  nonzero.

Installers:

- On an update of an existing installation, `install.sh` and `install.ps1` MUST run
  `migrate-workflows` with `--from-version` set to the previously installed version when it is
  known, after the new command is installed and before setup or worker restart. Without a usable
  terminal, or with `--no-onboard`, they MUST pass `--non-interactive`. When the installed version
  does not provide the command, they MUST print a note and continue. A nonzero exit from the
  command MUST stop the installer. A failed capability-help invocation MUST also stop the installer
  and retain its diagnostic output; only successful help without the subcommand establishes that
  migration is unsupported.
- Before replacing the app, both installers MUST reject a requested version whose major is older
  than the installed version. A source install MUST read the explicit root project version from
  the fetched ref's `pom.xml` before switching the installed checkout or replacing a release archive.
  Missing or unresolved root project versions MUST stop the source install before replacement.
  A leading UTF-8 BOM MUST NOT prevent reading an otherwise valid root project version.
  Reading a UTF-8 POM MUST NOT depend on the console code page. Temporary encoding changes MUST
  be restored after the read, including when the native command fails.
  The installed source commit MUST be the commit checked during preflight. When replacing an
  archive or installing a new source checkout, the fetched checkout MUST be staged beside its
  destination so the final move stays on the destination filesystem.
  An existing source checkout with staged or unstaged tracked changes MUST stop the update before
  workers stop or files change, so local changes cannot override the checked source version.
  Any tracked path marked `assume-unchanged` or `skip-worktree` MUST also stop preflight, even when
  unchanged. Sparse source checkouts are unsupported. Index-flag inspection failures MUST stop
  preflight, and the installer MUST NOT change those flags automatically.
  Existing installations MUST also stop before worker shutdown or replacement when the installed
  version cannot be read as a supported complete version. Fresh installs have no previous-version
  requirement.
  Source preflight MUST reject untracked and ignored build inputs in `src/`, `.mvn/`,
  `oss-fuzz/corpora/`, bundled `.codex/skills/*/SKILL.md`, root `.env` and `.env-*`, and
  `config/application*.properties`. Maven wrapper distribution caches, `maven-wrapper.jar`,
  generated `tessl__*` and `tessl:*` skills, `target/` output, and the installer marker MUST remain
  allowed. Untracked link ancestors at `config`, `oss-fuzz`, `.codex`, `.codex/skills`, and direct
  non-Tessl skill directories MUST also stop preflight. Other non-input files MUST remain allowed,
  except for the checkout collisions described below.
  This inventory MUST include nested Git repositories and filesystem aliases of fixed input paths.
  Bundled skill include and Tessl exclusion patterns MUST remain case-sensitive, matching Maven.
  Selected inputs MUST retain their exact index spelling; an unrecorded case-only rename MUST stop
  preflight with instructions to restore the recorded spelling. Inventory and Git inspection errors
  MUST stop preflight. Unchanged tracked links remain part of the selected repository's input
  contract. Preflight MUST NOT remove local files. Source builds MUST run from the staged checkout of
  the checked commit, and PowerShell MUST restore the caller's location after the build. Updating an
  existing checkout MUST replace only its packaged app in `target/quarkus-app` and MUST keep other
  untracked local files.
  Source preflight MUST detect, against the checked commit and before workers stop or files
  change, every untracked local path over which Git would refuse the checkout, including file and
  directory collisions. It MUST name a conflicting path and tell the operator to move or back up
  the conflicting paths before retrying. It MUST NOT delete or overwrite them to make the checkout
  succeed. Ignored non-input files at a tracked path MUST remain replaceable, as `git checkout`
  replaces them. Ignored build inputs retain the stricter rejection rule above. When Git cannot
  compare the checkout for another reason, such as a stale `index.lock`,
  preflight MUST stop with Git's message and MUST NOT call that failure a collision. Git before
  2.34 checks only `.gitignore` files in this comparison; when its refusal names a path that is
  ignored through `.git/info/exclude` or `core.excludesFile`, the installer MAY leave the decision
  to the checkout after workers stop and MUST print a note that says so.
- Installer `--dry-run` MUST only say that the workflow check would run after an update. Only
  `migrate-workflows --dry-run` shows classifications and planned workflow changes; classifying
  against a target version requires that version to be installed.

### 19.5 Java Repository Quality Profile

This profile documents build and maintenance rules for this Java repository. These rules are not
runtime conformance requirements for other Symphony-for-Trello implementations.

When this profile is used:

- the repository targets Java 25 LTS
- source formatting accepts unnamed try-with-resources variables and named-local resources
- the Maven wrapper uses Maven 3
- Quarkus manages the JUnit 6 test stack
- Mockito uses the documented Java-agent startup pattern instead of dynamic self-attachment
- `./mvnw verify` runs deterministic tests, the Quarkus package build, Spotless checks, PMD's narrow
  source rule for unnecessary fully qualified Java type names, ArchUnit architecture checks, and the
  JaCoCo coverage gate
- JSpecify annotations SHOULD document nullness contracts on reviewed Java package, type, and
  integration boundaries
- line coverage MUST stay at or above 80 percent
- ArchUnit SHOULD reject circular dependencies between production top-level packages
- Markdown and ADR linting SHOULD run in CI
- Renovate SHOULD keep Maven dependencies, GitHub Actions, and pinned tool versions current
- GitHub Actions SHOULD be pinned to full commit SHAs, with Renovate allowed to update non-major
  action pins after the configured release-age delay
- the release workflow MAY publish the jar, sources jar, Javadoc jar, and POM to Maven Central with
  JReleaser after the GitHub Release is published; that publication MUST NOT build, replace, or
  re-sign the GitHub Release assets, `checksums.txt`, or the release attestation bundle

### 19.6 Branch-Only Pull Request Handoff Profile

This profile is a Java implementation extension. It changes the `Human Review` and `Merging`
expectations of Section 5.6 only for cards that it explicitly selects. Repository work stays
workflow-owned and agent-owned: Java resolves the handoff mode from structured data and renders it
into the prompt, and the generated workflow tells Codex how to commit, push, and merge. Java does not
prepare checkouts, manage branches, or publish branches.

Workflow fields, under the top-level `github` key:

- `pull_request_mode` (string)
  - `create` (default): repository-changing work hands off with a pull request.
  - `branch_only`: repository-changing work hands off with a pushed branch and no pull request.
  - Values are matched ignoring case and surrounding whitespace. An omitted key uses the default;
    an explicit null and other unsupported values are configuration errors.
- `no_pr_label` (string or null)
  - Default: `No PR`.
  - A card that carries this Trello label uses branch-only handoff on a `create` workflow. Label
    matching follows the label normalization in Section 11.3, so it ignores case and repeated
    whitespace.
  - An empty string or null disables the card-level label signal. Non-string values are
    configuration errors.
- An omitted `github` key behaves like the defaults above.

Generated GitHub workflows write `github.pull_request_mode: create` and `github.no_pr_label: "No PR"`
explicitly and include the branch-only handoff instructions. Generated non-GitHub workflows write no
`github` key and keep their local handoff. Setup does not ask about the handoff mode; operators
change it by editing the workflow. Workflow bodies that do not reference `pull_request_handoff`
keep their previous behavior, because the mode reaches Codex only through the prompt.

A board that already uses a Trello label named `No PR` for another purpose gets branch-only handoff
for those cards once its workflow is generated, regenerated, or migrated with the current body. To
keep the old meaning, rename that Trello label, or set `github.no_pr_label` to another name or to
`""`.

The `pull_request_handoff` prompt variable contains:

- `mode`: the effective mode for this run, `create` or `branch_only`.
- `workflow_mode`: the configured `github.pull_request_mode`.
- `selected_by`: `workflow` or `card_label`.
- `no_pr_label_enabled`: whether a card-level label is configured.
- `no_pr_label`: the configured label name, or an empty string when disabled.
- `card_has_no_pr_label`: whether the card carries the configured label.

Effective mode precedence:

1. A `branch_only` workflow is strict. No card on that board creates a pull request, whatever its
   labels or comments say. Creating pull requests requires changing the workflow setting.
2. On a `create` workflow, a Trello comment that explicitly asks Symphony to create a pull request
   and is newer than the latest branch-only handoff selects `create` for that run. Codex applies
   this rule because the request is free text.
3. On a `create` workflow, the configured card label selects `branch_only`.
4. Otherwise the run uses `create`.

Once a pull request exists for the card branch, rework and merging use the pull request flow.

A branch-only handoff MUST:

- commit on a non-default task branch with the commit author policy of pull request work
- run the local checks that would normally gate CI before pushing, keep the card active while
  change-related failures remain, and record unrelated or unavailable checks
- write the proposed pull request title and description to `PR.md` in the task checkout root, or to
  the first unused `PR-<n>.md` name starting at 2 when an unrelated `PR.md` exists
- never stage or commit the proposed description file
- push the branch and create no pull request
- move the card to the review handoff list with a handoff comment that names the branch-only mode
  and its source, the task checkout path, the branch name and pushed head commit, the GitHub branch
  link when available,
  the proposed description file path, and the local check results

The absolute task checkout and proposed description paths are permitted in the successful branch-only
handoff and its workpad entry so the user can find the unmerged work. These two paths are a deliberate
exception to the path-free handoff text used elsewhere. Filesystem blocker comments still follow
Section 19.2. When a workpad is enabled, the handoff MUST update its current status and replace resolved
blockers with completed work and current checks before moving the card to review. Historical ordinary
comments remain intact. Generated instructions require explicit labeled fields and successful evidence
writes before the review transition; disabled move tools leave that transition to a person.
The checkout field uses `Task checkout:` so the informational path does not become an explicit
repository-source declaration. A user-authored `Checkout:` source keeps its existing selection semantics.
When both handoff evidence tools are disabled, the final response MUST ask a person to copy the
complete handoff onto the Trello card before moving it to merge approval. A later merge run reads
Trello workpad or comment evidence, not a prior final response. The final-response fallback satisfies
the general workpad and comment prerequisites for human review. Disabled evidence tools MUST NOT
prevent an available review move or cause repeated implementation after the handoff is ready.
After the review move, the run ends with the complete handoff and copy request. Missing durable input
evidence blocks the later merge. After a verified merge, disabled evidence tools permit final-response
completion evidence and an available completion move. Failed writes from enabled evidence tools
still block handoff; neither fallback enables disabled tools.

For branch-only handoffs with unavailable comment/workpad tools, the Java runner MUST also retain
successful final output outside the task checkout so a person can retrieve it after worker exit,
service restart or terminal workspace cleanup. The private local record lives under
`<workspace.root>/.symphony+final-responses/<workflow-and-board-hash>/<card-id-hash>.json`.
The endpoint part of this namespace MUST use the same endpoint identity as tracker dispatch.
Equivalent endpoint spellings MUST share the current response record; distinct endpoints remain
separate. A new attempt under an equivalent spelling MUST invalidate the previous current response.
The record MUST identify the card, worker, thread and turn and contain the exact non-empty completed final
message only when the matching turn succeeded. Starting another attempt MUST invalidate the previous
current response even if that attempt no longer qualifies for local recording. Eligible attempts MUST
replace the current record with a running state without the previous response; failed or interrupted
attempts MUST NOT expose an older response as current. Partial messages and final messages from rejected worker events MUST NOT become
completed records. This file is human-readable local evidence, not approval input for a later merge.

Local final-response storage MUST use atomic replacement, private POSIX directories/files (0700/0600)
where supported, and inherited permissions elsewhere. It MUST reject symlinks and unsafe ancestors,
including POSIX ancestors owned by neither the process user nor system root. Group-writable or
other-writable POSIX ancestors MUST have verified sticky protection; required owner or mode metadata
that cannot be verified MUST fail storage. It MUST limit a response to 1 MiB and retain at most 128
completed records per workflow/board namespace
without evicting active attempts. Storage failures MUST fail the affected attempt visibly without
logging response contents. This protection does not claim to defend against a concurrent writer
running as the same operating-system user.

Rework continues the same branch and checkout and may update the code and the proposed description
file. When a later run uses `create` for a branch that went through a branch-only handoff, Codex
creates the pull request from the proposed description file, honoring the repository pull request
template. The first heading supplies the title; the body contains the remaining description without
that title heading. Generated instructions require a separate body-only temporary file and a readback
of the published title and body before the review handoff. Template reconciliation still applies.

A branch-only merge requires the latest handoff for the current work after any reopening to record
a pushed repository-changing branch. Work with
nothing to merge retains the completed-work and newer-feedback rules in Section 5.6, including on
a strict branch-only board. Inspect linked and historical pull requests before selecting direct
branch merging. A closed, unmerged pull request remains in the pull request flow and blocks merging
until its state permits it; closing a pull request does not authorize a direct branch merge.

Before a branch-only merge, a human comment newer than the latest branch-only handoff requires a
reply and a return to the configured review handoff list without merging. Codex refreshes the
branch-only handoff before that transition so renewed approval refers to the current work. The
branch merge continues only after renewed approval with no newer feedback.
This refresh follows the complete handoff procedure, including enabled workpad updates and a fresh
ordinary comment containing all labeled handoff fields when the comment tool is available. Its
disabled-tool and manual-transition rules still apply.

Before either the already-merged decision or a branch merge, any fetched card branch tip MUST equal
`Pushed commit` from the latest complete current-work handoff. A mismatch requires validation and a
complete fresh handoff for the new tip, return to the configured review list, and renewed approval.
The ancestry check and merge use the recorded commit. A missing remote card branch permits completion
only when that commit is verified on the target; otherwise the merge blocks.
Failed remote probes, fetches and ref resolution block the merge. Cached refs are not evidence of
successful remote verification; only a confirmed no-match result means the branch is absent.
Use the commits returned by the successful fetches even when configured fetch mappings leave
remote-tracking refs unchanged. Start the merge worktree at the fetched target commit.

When a human moves a branch-only card without a pull request to the merge approval list, Codex merges
the card branch into the target branch named by the card, or into the repository default branch
otherwise, pushes it without force, and moves the card to the configured done list. When the branch
commits are already on the target branch, Codex skips the merge and moves the card to the done list.
The completion comment names the merged branch and target, or why no merge was needed. Review-thread
resolution does not apply without a pull request. A rejected merge or push moves the card to the
blocked destination.

When a later run in the merge approval list uses `create`, the latest handoff for the current work
after any reopening records a pushed branch, and that branch still has no pull request, for example because a human removed the label
and moved the card straight to the merge approval list, Codex does not merge the branch directly. It
creates the pull request from the proposed description file first, keeps the card in the merge
approval list, and then follows the pull request merge flow.

### 19.7 Pre-Handoff Codex Review Loop Profile

This Java repository can ask the coding agent to run bounded Codex review rounds before it hands off
repository changes, so a person sees an already reviewed change. The loop runs by default; a
workflow turns it off by setting the round limit to `0`.

Fields:

- `repository.codex_review_max_rounds` (non-negative integer)
  - Default: `3`
  - `0` turns the review loop off.
  - Negative, fractional, and non-numeric values MUST fail configuration with `config_value_error`.
- `repository.codex_review_extended_max_rounds` (non-negative integer)
  - Default: `5`, or `repository.codex_review_max_rounds` when that is higher
  - The hard round limit. Rounds beyond `repository.codex_review_max_rounds` are allowed only while
    a `blocker` or `should` finding about security, authentication, permissions, data loss, or
    concurrency stays open with evidence.
  - Negative, fractional, and non-numeric values, and values below
    `repository.codex_review_max_rounds`, MUST fail configuration with `config_value_error`.
- `repository.codex_review_timeout_ms` (positive integer)
  - Default: `3600000` (1 hour)
  - The time budget for the whole loop. Each separate `codex review` run gets the time left in the
    budget. The section renders the budget in whole seconds, rounded up. A round MUST NOT start
    when no whole second of the budget is left, because `timeout 0s` runs without a limit.
  - Zero, negative, fractional, and non-numeric values MUST fail configuration with
    `config_value_error`, even while the loop is off.
- `repository.codex_review_model` (string, optional)
- `repository.codex_review_reasoning_effort` (string, optional)
  - Default: unset. Unset or blank values use `codex.model` and `codex.reasoning_effort`.
  - The section passes them to the reviewer as `-c 'model="<model>"'` and
    `-c 'model_reasoning_effort="<effort>"'`. A value that is not one word of letters, digits, and
    `. _ : / @ + -` characters MUST fail configuration with `config_value_error`. A workflow
    `codex.model` or `codex.reasoning_effort` that is not such a word is left out of the command,
    and the reviewer uses its own Codex default.

All fields follow normal dynamic reload: the next dispatched run uses the current values without a
restart. The review runs inside a coding-agent turn. `codex.turn_timeout_ms` limits only the time
without app-server output (Section 5.3.6), so a long review does not end the turn while the
app-server keeps streaming, for example the command output of a separate review run. A review
command that prints nothing for the whole interval ends the turn with `turn_timeout` only when the
app-server writes nothing else to stdout or stderr during that interval.

A workflow that omits the fields runs the loop with the defaults. Workflows written before this
profile existed therefore get the loop without regeneration; such a workflow keeps the earlier
prompt only after it sets `repository.codex_review_max_rounds: 0`.

When this profile is used:

- when `repository.codex_review_max_rounds` is `0`, the runtime MUST NOT change the prompt sent to
  the coding agent
- otherwise, the runtime MUST append a final `Codex Review Before Handoff` section after the
  repository source context of Section 19.2. That section MUST be authoritative for the review loop
  and supersede earlier workflow or skill text that orders validation, push, pull request, or
  handoff steps differently. Because the runtime appends it, generated, older, and hand-written
  workflows get the loop without regeneration
- the section applies to repository-changing work, including rework after review feedback. It does
  not apply to repository-independent work, API-only actions, read-only investigation, or blocked
  handoffs that hand over no candidate change
- the section MUST require this order: finish and locally commit the implementation candidate, run
  the review loop without pushing, run the required local validation once on the reviewed
  candidate, then push, create or update the pull request or no-PR handoff artifact, and move the
  card to the review handoff list. Local validation includes the CI-equivalent local checks used
  when CI is unavailable, cannot run, or does not apply because the handoff has no pull request
- before the first round the agent MUST record the loop start time, the base commit, the diff
  commands (round 1 reviews the full change against the base, later rounds add the change since the
  commit the previous round reviewed, and an uncommitted candidate gets the full diff in every
  round), and a findings ledger with a stable id, a severity, and an outcome
  (fixed, disagree with evidence, or declined) per finding. The severities are `blocker`, `should`,
  and `nit`
- each round SHOULD use a separate `codex review -` run that reads a review-only brief on stdin. The
  brief names the base commit, the diff command, the card's intent, what is out of scope, and the
  checks run so far. The first round reviews the full change against the base. Later rounds add the
  ledger and the change since the previous round, and review only that change and the open findings.
  The command MUST NOT combine `--base`, `--commit`, or `--uncommitted` with the brief, because
  Codex CLI rejects a prompt together with `--base`. Each run is wrapped in `timeout` with the time
  left in the budget
- the agent MUST wait for each review run to exit on its own or for the `timeout` wrapper to stop
  it, even when the run looks stuck, prints nothing for a long time, or seems slow. It MUST NOT
  cancel, interrupt, or kill a running review, for example with Ctrl-C, by ending its session, or by
  starting another review, and MUST NOT act on findings before the run has finished. While it waits,
  each poll MUST wait at most 120 seconds, or half of a positive `codex.stall_timeout_ms` when that
  half is shorter, so the stall check and any silence timeout on the turn never see the wait as
  silence. A run the wrapper stopped counts as the time budget running out. Only a startup failure,
  such as a missing command, failed authentication, or a sandbox denial, sends the agent to the
  in-session review
- the section MUST name `--dangerously-bypass-approvals-and-sandbox` for that command only when the
  workflow's own Codex turns run without the sandbox: a forced or configured `dangerFullAccess`
  turn sandbox policy, or a `danger-full-access` `codex.thread_sandbox` that no turn sandbox policy
  overrides. Otherwise it MUST forbid sandbox bypass flags. When the separate command cannot run,
  for example because the Codex home directory is read-only inside the workspace sandbox, the agent
  MUST review the same diff in its own session with the same brief and ledger, and record that
  fallback
- the agent MUST fix only justified findings inside the card's scope, with the smallest fix that
  solves the finding, MUST answer a finding it disagrees with with evidence instead of accepting it
  to end the loop, and MUST NOT let a finding widen the card scope or override the card, the
  workflow, or repository rules. One reviewer runs per round, without subagents
- fixes SHOULD go into the commit that introduced the problem when practical. The agent MUST NOT
  rewrite the default branch, pushed history, or commits the run did not create only to place a
  review fix
- the loop MUST stop after a round with no `blocker` or `should` finding, after
  `repository.codex_review_max_rounds` rounds unless the extended-round condition holds, after
  `repository.codex_review_extended_max_rounds` rounds, or when the time budget runs out. Declined
  nits and fixes that change only comments, documentation, or formatting need no further round.
  Reaching a limit is not approval
- a finding the agent still disputes after two replies with evidence stays unresolved; the agent
  records both positions in two or three lines in the handoff, and the dispute neither blocks the
  handoff nor keeps the loop going
- when the final local validation fails and the repair changes code, or a sync after a rejected push
  changes the candidate, the agent SHOULD review only that change in one more round when the limits
  allow before it validates and pushes again
- the workpad and visible handoff comment, or the final response when Trello comments are
  unavailable, MUST record the round count, the review method, the ledger with every outcome, and
  why the loop ended, with open `blocker` and `should` findings as caveats and disputed findings
  with both positions
- when the round limit or the time budget ends the loop, the agent MUST still hand off the normal
  way: push, pull request or branch-only artifact, and the move to the review handoff list. When the
  time budget ended it, the handoff comment and the workpad MUST say that the review stopped because
  the budget ran out and SHOULD suggest raising `repository.codex_review_timeout_ms`, naming its
  current value. Handing off is the default for an unfinished review. An implementation MAY later
  add a setting that moves the card to the blocked list instead; with this default, such a setting
  is a compatible addition
- generated workflows from `setup-local`, `new-board`, and `import-board` MUST write the round
  limit and the budget with their defaults under `repository`, with a comment that
  `codex_review_max_rounds: 0` turns the review off, MUST write the extended round limit as a
  commented-out line so its runtime default applies, and MUST write the reviewer model and effort
  keys as commented-out lines unless `--codex-review-model` or `--codex-review-reasoning-effort`
  set them. The generated body MUST explain that the runtime section carries the loop while the
  round limit is above `0`. Setup regeneration MUST preserve existing values the same way it
  preserves `repository.default_url` and `repository.default_path`
- guided `setup-local` MUST ask whether Codex reviews changes before handoff, defaulting to the
  current setting. Yes on a workflow with the loop off writes the default round limit and raises
  `repository.codex_review_extended_max_rounds` to it when that value is lower, No writes `0`, and an
  empty answer keeps the workflow unchanged
- the shipped `commit`, `push-pr`, and `trello-handoff` skills MUST defer to the runtime section
  when it is present: the candidate is committed before the review loop, the loop runs before local
  checks and push, a push retry after a sync that changed the candidate reviews that change again,
  and the handoff records the loop outcome

This profile keeps repository actions agent-owned. Java does not run `codex review`, inspect review
findings, or block a push. See ADR 0121 for the alternatives that were considered.

### 19.8 Board Card Command Profile

This profile is a Java implementation extension. It lets an agent outside a worker run read and
change cards on a connected board through local CLI commands, without handling Trello credentials.
It does not change scheduling, the worker tools of Section 10.5, or the `trello_tools` contract
of Section 5.3.7. [ADR 0134](docs/adr/0134-manage-board-cards-through-cli-commands-and-a-codex-skill.md)
records why the profile uses CLI commands and a skill instead of an agent session with its own tool
server.

Commands:

- `card list [--list LIST]` prints the open lists of the board with their roles, whether moves and
  new cards are allowed there, and the open cards in each list. `--list` limits the output to one
  list, or to every open list that has the named role.
- `card show CARD` prints one card with its list, archived state, labels, description, checklists,
  attachments, and comments, newest comment first.
- `card create --title TITLE [--description TEXT] --list LIST` creates a card at the bottom of a
  list.
- `card move CARD --to LIST` moves a card.
- `card comment CARD --text TEXT` adds a comment that ends with the `Written by Symphony` footer of
  Section 10.5, like `trello_add_comment`.
- `card archive CARD --confirm-title TITLE` archives a card.

Every command accepts `--board SELECTOR`, `--workflow PATH`, `--config-dir PATH`, `--state-home PATH`, and `--json`.

Board selection:

- `--board` accepts a connected board name, Trello board id, short link, or board URL. `--workflow`
  selects the board of the workflow at `PATH`. The two options MUST NOT be combined. Selection
  follows the lifecycle commands `start`, `stop`, `status`, and `logs`.
- With no selector and one connected board, the command MUST use that board. With no selector and
  several connected boards, it MUST fail with the lifecycle commands' selection error.
- `--workflow` MUST name the workflow of a connected-board manifest row. Unlike `start`, a card
  command MUST fail with `setup_worker_board_not_found` for any other workflow, before it reads
  credentials. Original source paths of managed imports remain valid selector aliases.
- The selected workflow's `tracker.board_id` MUST name the selected board, by the id, short link, or
  board URL the manifest row records. Otherwise the command MUST fail with
  `setup_workflow_board_mismatch` before any Trello request.
- The trusted helper MUST read the selected board's Trello credentials the same way a worker start does,
  including the board's `.env` file and the workflow's credential settings. It MUST NOT print the
  key, the token, or a credential file's content, including in failure output.
- The command MUST send the key and token only to the endpoint they are bound to (Section 6.1),
  exactly as `start`, the worker, and the setup commands do; it has no endpoint rule of its own. A
  workflow whose `tracker.endpoint` is not that endpoint MUST fail with
  `setup_credentials_endpoint_mismatch` before any Trello request. The connected-workflows rule
  above limits which boards an agent may change; it does not decide where the credentials go.

Credential boundary and lifecycle:

- The CLI MUST submit only a typed card operation to a separately running helper. The helper MUST
  accept only the six operations above, resolve credentials and policy from its fixed installation,
  and reject unknown fields, stale requests, links, special files and oversized frames.
- The helper MUST work while board workers are stopped. Trusted `start` starts it; stopping workers
  MUST NOT stop it. Trusted `card-helper stop` and uninstall stop it. Updates stop it before replacing
  the installed code and restart it afterwards when it had been initialized. Nothing restarts a
  crashed helper automatically.
- The helper MUST refresh its readiness record at least every 5 seconds while it runs, independently
  of the card operation it is executing. A client MUST treat a record older than 30 seconds as an
  unavailable helper, both before submitting a request and while waiting for its reply, and MUST
  withdraw a request the helper has not claimed when it stops waiting. A claimed request without a
  reply keeps the uncertain outcome. An interrupt after the request is published
  follows the same rule: it MUST report `setup_card_helper_outcome_unknown` when the request is
  claimed, because the helper may already execute it.
- Restricted external agents MUST use the operator-generated profile before starting their session.
  It grants writes only to the installation's request directory beneath a sibling of runtime state
  named `<state-directory-name>-card-requests`, and keeps installation files read-only. It denies
  credentials, config and all runtime state, including worker logs and every helper's private state.
  Of the helper files, it lets the agent read only the selected installation's request directory and
  its replies directory, which holds readiness and responses beside the request directory. The replies
  directory MUST be outside runtime state, because a Codex sandbox does not reopen a readable
  directory beneath a denied one. The profile MUST also deny the queues and replies of the other
  helpers that exist when it is generated, and generation MUST fail when the installation or its
  wrappers are inside runtime state. Both restricted worker
  and external profiles MUST protect the installed wrapper directory and canonical launch-path
  aliases, including wrappers installed outside the application directory. Profile generation MUST fail
  when resolving a configured protected path crosses a link in the agent workspace that the agent can
  replace, and on Linux when
  protected workspace metadata is itself a link. It need not search the workspace for other links. The operator MUST launch
  the external agent without credential-bearing environment variables, keep its workspace outside
  protected directories, and regenerate the profile when credential sources change. A CLI child
  cannot retrofit restrictions onto its parent agent.
- Worker profiles MUST deny helper access so a worker's current-card tools do not gain board-wide
  command authority. The helper MUST NOT expose lifecycle, arbitrary filesystem or HTTP operations.
- A claimed request MUST NOT execute again after a helper restart. Timeout or uncertain completion
  MUST NOT trigger an automatic write retry. The caller inspects the board before deciding to retry.
- Helper shutdown MUST retain exclusive installation ownership until an active card operation ends.
  Disconnect and policy edits MUST share the connection transaction with card execution.
  When a live recorded worker's command arguments are unavailable, lifecycle operations MUST
  retain its PID record and connection, refuse signalling it, and report the inspection failure.

Card and list arguments:

- `CARD` is a Trello card id, a card short link, or a `https://trello.com/c/` URL. A card on another
  board MUST fail with `setup_card_not_on_board` before any write. A write to an archived card MUST
  fail with `setup_card_archived`.
- `LIST` is an open list name or a list role. An exact list name wins over a role name. Roles are
  `active` (active lists other than the in-progress and merging lists), `in-progress`,
  `human-review`, `blocked`, `merging`, and `terminal`. When the workflow sets `active_list_ids` or
  `terminal_list_ids`, the active or terminal role follows those list ids, as dispatch does, so a
  list that only shares the name gets no role. The human-review and merging roles come from
  the inputs setup recorded for the generated workflow, or from the generated workflow's metadata
  when no record exists. A role that names several open lists MUST fail for a write and list every
  matching list for `card list --list`. A list name that matches several open lists MUST fail closed.

Write permissions:

- Every write MUST go through the same checks as the worker's Trello tools:
  `trello_tools.enabled` and `trello_tools.allow_writes` MUST both be true.
- `card move` MUST accept only a destination that the move allowlist of Section 5.3.7 allows, with
  the same duplicate-name refusal as `trello_move_current_card`.
- `card create` MUST accept a list that the move allowlist allows, or a list that is neither active
  nor terminal. Title and description limits follow `trello_create_follow_up_card`
  (Section 11.7). A leading issue reference such as `#42:` in the description MUST be escaped so
  Trello does not render it as a heading.
- `card comment` MUST also require `trello_tools.allow_comments`.
- `card archive` MUST require only `trello_tools.enabled` and `trello_tools.allow_writes`. Trello
  keeps archived cards and can restore them, so archiving is not a destructive operation under
  `trello_tools.allow_destructive_operations`. The command MUST refuse with
  `setup_card_archive_title_mismatch`, before any write, when `--confirm-title` differs from the
  card's current title.
- `card list` and `card show` only read and MUST NOT depend on `trello_tools`.

Output:

- Default output is readable text. Names, titles, comment text, short links, and URLs from Trello
  or the manifest MUST be escaped so they cannot add lines or terminal control sequences. A card
  that Trello lists or reads without a short link is named and linked by its card id.
- `--json` prints one JSON object with snake_case field names. Reads report `status: "ok"`; writes
  report `card_created`, `card_moved`, `comment_added`, or `card_archived`. Every object has `board`
  with `name`, `id`, `url`, and `workflow`.
- A failure prints `setup_failed code=CODE message=MESSAGE` and exits with status 2. List failures
  use the `setup_card_*` codes; selector failures share lifecycle codes. Policy refusals keep the
  worker tool codes, such as `trello_writes_disabled` or `trello_move_not_allowed`. A stopped,
  crashed or never-started helper returns `setup_card_helper_unavailable`. These failures are expected setup failures
  and MUST NOT write a troubleshooting report. Diagnostics MUST redact every argument after
  `card SUBCOMMAND` that is not an option name: the `CARD` argument and every option value, such as
  titles, descriptions, comment text, and board and list names.

Codex skill:

- The repository ships `.codex/skills/symphony-trello-board-cards/SKILL.md`. Both installers MUST
  copy it to `$CODEX_HOME/skills/symphony-trello-board-cards`, or to
  `~/.codex/skills/symphony-trello-board-cards` (`%USERPROFILE%\.codex\skills\...` on Windows)
  when `CODEX_HOME` is unset, and MUST write an installer marker into that directory. An existing
  directory without the marker, a link, or a directory whose marker or `SKILL.md` is a link MUST be
  left unchanged, and a dry run MUST report the same skip. A failure to write the skill, including a
  `CODEX_HOME` on a drive that does not exist, MUST NOT fail the install. The install context
  records the skill directory.
- Both uninstallers MUST remove the skill directory only when it carries the installer marker as a
  regular file. They take the directory from the install context and fall back to the current
  `CODEX_HOME` or the user profile when the context has none.
- Workspace skill installation (Section 19.1) MUST NOT copy this skill into card workspaces. A worker
  run handles its own card through the worker's Trello tools.

### 19.9 Installation Telemetry Profile (OPTIONAL)

This Java repository ships optional installation usage reporting so the maintainer can see how many
installations report, which releases and platforms are in use, and whether the board import and
create flows are used. It is not a runtime conformance requirement for other implementations.

When this profile is used:

- reporting is enabled by default for installed copies and MUST be persistently switched off by
  `telemetry disable`; the choice MUST survive updates and restarts
- there MUST be exactly one event type, `installation_heartbeat`, delivered as one HTTPS `POST` to
  the dedicated PostHog EU project endpoint with the body fields `api_key`, `event`, `distinct_id`,
  `uuid`, and `timestamp`, and a `properties` object containing exactly
  `telemetry_schema_version`, `registered_on`, `app_version`, `os_family`, `os_release`,
  `linux_distribution`, `runtime_arch`, `install_overrides`, `connected_board_count`,
  `board_imports_total`, `board_creations_total`, `$geoip_disable`, and `$process_person_profile`.
  No other event type,
  property, SDK metadata, identifier, name, path, credential, prompt, or error text MAY be sent, in
  plain or hashed form
- `install_overrides` MUST be the list of install-location inputs the installer recorded by name
  at install time, from the fixed list `SYMPHONY_HOME`, `SYMPHONY_TRELLO_CONFIG_DIR`,
  `SYMPHONY_TRELLO_WORKSPACE_ROOT`, `SYMPHONY_TRELLO_STATE_HOME`, `--symphony-home`, `--prefix`,
  `--bin-dir`, and `microos-var` for an automatically chosen MicroOS `/var` layout, in that order;
  values and paths MUST NOT be sent, and names outside the list MUST be dropped, never guessed. An
  installer run through the command wrapper MUST NOT count the variables the wrapper sets for
  itself. An update that keeps the recorded locations MUST keep the recorded names; an install that
  resolves the locations again MUST record the current inputs. A missing record MUST be reported as
  `null`, and the field MUST pass the same stored-report re-validation as the platform fields
- when automated erasure is configured, `distinct_id` MUST contain an issuer-selected random
  installation UUID, a dot, and a locally generated random reporting-period UUID. The client MUST
  persist its ownership credential before the first heartbeat. Lost issuance responses MAY be
  abandoned before reporting. Unconfigured and pre-existing installations retain the original
  locally generated UUID profile. Neither identity MAY be derived from hardware, hostname,
  user name, machine identifiers, or Trello identity. Workers MUST share the stored identity.
  Help, status, privacy, preview and disabled runs MUST NOT create an identity
- `registered_on` MUST be the UTC date the identity was created and MUST be repeated in every
  report. `app_version` MUST come from the installer's `install-context.properties` in the state
  home and MUST be `null` when that value is not a plain release. `connected_board_count` MUST be
  the number of distinct boards in a readable manifest and `null` otherwise. The counters MUST
  count only successful import or create operations that register a board that was not connected
  before, MUST be frozen while reporting is disabled, and MUST NOT decrease on disconnect.
  A `start --workflow` import MUST count only after successful connection publication. Re-importing
  the same board or starting its managed snapshot MUST NOT increment the import counter
- `os_family` MUST be one of `windows`, `macos`, `linux`, `other`, `unknown`; `os_release` MUST be
  a coarse product release (`10`, `11`, `server_YYYY`; the macOS major release; a support-relevant
  Linux release or `rolling`) or `unknown`; `linux_distribution` MUST be an allowlisted ID,
  `other`, or `unknown` on Linux and `null` elsewhere; `runtime_arch` MUST be `x64`, `arm64`,
  `x86`, `other`, or `unknown`. Detection failures MUST degrade to `unknown` and MUST NOT affect
  startup
- a short notice MUST be printed during guided setup, before a direct `new-board` or `import-board`
  operation, and by the first ready worker; the shared five-minute first-report deadline MUST start
  once at the first ready worker, MUST be persisted, and MUST NOT be reset by later restarts. No
  report MAY be sent before that deadline. `telemetry enable` MUST print the notice, MUST remove
  the need for a new grace period, and MUST NOT send anything itself
- workers MUST check on readiness and about once per minute, MUST accept at most one report per
  active UTC calendar day for the installation, MUST keep at most one immutable pending report
  whose UUID, timestamp, and properties are reused on retries, MUST retry transient failures with
  bounded backoff and honor a bounded `Retry-After`, MUST NOT retry permanent failures or
  quota-limited responses before the next UTC day, MUST record only a documented success response
  as an accepted report, MUST bound every delivery attempt in time and response size including the
  response body, MUST keep at most one delivery attempt in flight per worker, MUST replace a
  pending report from an earlier UTC day with a fresh observation, MUST NOT send a second report
  for a day already covered when the clock moves backwards, and MUST NOT send at shutdown, backfill
  missed days, or run a process only for reporting
- state MUST live in `telemetry.json` next to a stable `telemetry.lock` in the state home. Changes
  MUST be short transactions under an OS file lock plus a same-process lock, followed by atomic
  replacement. The lock MUST NOT be held across a network request or a console prompt. A report
  MUST be claimed with an expiring owner entry carrying a per-attempt token, sent asynchronously,
  and recorded only when the claim, its attempt token, and the preference revision still match.
  Claiming a report MUST persist its UTC dispatch date separately from pending work. That date
  MUST survive preference changes so an in-flight success cannot be followed by a new report for
  the same day after disabling and re-enabling. Retries of the same pending event remain allowed.
  Waiting for either lock MUST share one bounded time budget. Unreadable, corrupt, newer-format, or
  inconsistent state (an id without a registration date, negative counters, a claim without its
  pending report, or a pending report outside the field contract) MUST turn reporting off without
  regenerating an identity or re-enabling reporting, and MUST leave the file untouched. The
  `$geoip_disable` and `$process_person_profile` flags are not stored state: reading a pending
  report MUST ignore them, and every sent body MUST set both to `true`
- `SYMPHONY_TRELLO_TELEMETRY_DISABLED` MUST turn off reporting and counting for the inheriting
  process and MUST NOT be defeated by `telemetry enable`; `SYMPHONY_TRELLO_TELEMETRY_DEBUG` MUST
  switch the inheriting process to local-only mode and MUST NOT override a stored disable;
  `SYMPHONY_TRELLO_TELEMETRY_LOG` MUST affect output only. `status` MUST show both the stored and
  the effective mode when they differ. `enable`, `disable`, and `debug` MUST change nothing outside
  an installed context, and `debug` MUST refuse to replace a stored disable
- `preview` MUST print the complete pretty-printed body built by the same serializer as transmission
  and MUST NOT send, create an identity, or change any preference, counter, or deadline. `debug` MUST
  persistently switch the installation to local-only mode and print a preview; debug workers MUST
  print a preview at startup and on a meaningful change, and MUST NOT send or queue anything
- in an interactive terminal, `disable` without `--yes` MUST show the complete report body and ask
  `Disable telemetry? [yes/No/privacy]`, accepting full words and `y`, `n`, `p`. Enter, `no`, end
  of input, and any exit before confirmation MUST leave the stored preference unchanged; `privacy`
  MUST print the bundled text and return to the same question without a change; `yes` MUST
  atomically store the disabled mode, increment the preference revision, and discard pending work.
  Non-interactive input and `--yes` MUST disable directly. An already disabled installation MUST
  succeed without a review. A failed write MUST be reported as an error. The outcome printed after
  No or cancellation MUST describe the mode that applies at that moment, including a concurrent
  change or an environment override
- the application MUST preserve the installation ID, registration date and counters across disable
  and enable. Ordinary disable/enable MUST preserve the reporting period. `telemetry erase` MUST
  persistently disable reporting and save the erasure operation before network IO. It MUST wait for
  a dispatched heartbeat's drain deadline plus one hour for provider ingestion before its first
  profile lookup. Disable MUST preserve that deadline. A delayed delivery MUST NOT start without
  enough remaining time for its bounded transport attempt. The ownership HMAC MUST bind action,
  audience, installation, reporting period, operation and a bounded validity window. Known
  installation IDs, capture events and mutable person properties MUST NOT authorize erasure.
- `telemetry erase-status` and existing workers MUST retry pending requests with the same period and
  operation. Workers MUST space these retries by half the time since the request, at least one
  minute and at most six hours; `erase-status` MAY check at once after that wait. Failed credential
  issuance MUST use the heartbeat retry backoff. A webhook receipt MUST NOT mean accepted or
  complete. Acceptance requires a matching provider deletion record. Status retries MUST recover an
  outstanding profile deletion when event deletion was queued but profile deletion failed.
  Completion requires provider-verified event deletion, profile absence and a fresh uncached
  query proving no retained events under the period's analytics ID or its bound person UUID, or
  that query alone when no profile exists. A provider-verified deletion that still leaves events
  MUST be reported as `incomplete`, a final state: the client MUST present it as still being
  processed, with the data deleted within 30 days of the request, MUST NOT claim completion, and
  MUST NOT acknowledge it, so the status flag stays for maintainer monitoring. User-facing text
  MUST promise only that the data is deleted within 30 days of the request. A period that never
  dispatched a heartbeat MAY complete locally without contacting the service, and `telemetry
  erase` before any identity exists MUST disable reporting and succeed without a request.
  Missing, invalid or unavailable status MUST preserve the disabled state. Once complete,
  incomplete or refused, explicit `telemetry enable` MUST create a new reporting period with the
  same installation credential; a refused period's data remains for maintainer-assisted erasure,
  and an incomplete period's remaining data is deleted within 30 days of the request. The erased
  distinct ID MUST NOT be reused
  by that state. Existing credentials remain valid independently of event retention. Multi-ID
  persons MUST be refused. The merge filter and pre-delete check mitigate, but do not eliminate, the
  accepted merge race.
- server status MUST use HMAC-derived opaque feature flag keys and management-only writes. Public
  flag evaluation MUST expose no credential or installation ID. Private metadata MUST bind the
  target person UUID before deletion. An empty result's private name MUST carry its analytics ID so
  cleanup can count its events again. Acknowledgment MUST retain empty-result flags until the
  maintainer's delayed fresh count finds no events. A `status` request whose flag is missing MUST
  recreate the result as `erase` does, so archiving a settled flag never strands a client. Maintainer tooling
  MUST archive only empty or complete results and MUST report late events, incomplete, refused
  and stale operations. After saving completion, the client SHOULD request flag cleanup; failed cleanup
  retains the flag for an operator to archive after verification. Flag and API quotas MUST fail
  without authorizing additional deletion. Local state backups MUST be protected as credentials.
  Restoring one taken before erasure is unsupported: the client cannot detect it and would report
  under the erased ID again, so it needs maintainer-assisted erasure.
- legacy installations without credentials MUST use maintainer-assisted erasure. The public issuer
  MUST NOT claim their existing IDs. No disabled period is backfilled and no discarded report is
  replayed. Production erasure is enabled through the managed deployment configuration with valid
  project-scoped credentials and versioned master keys. Provider completion and the two-period
  hosted observation MUST NOT block merge, release or activation. Hosted verification MUST retain
  its actual result and handler identity; pending work MUST NOT be reported as passed. A reporting
  period passes the observation on correct handling of either provider outcome: after the provider
  reports its deletion verified, the public status is `complete` with no event left, or `incomplete`
  with events left and its flag retained. Tests MUST cover lost-response retries, acknowledgment,
  reporting-period replay isolation and canary survival. Deployment verification MUST compare the
  enabled handler and identity merge filter with the canonical configuration. Packaging MUST refuse
  an erasure audience for any project other than the committed production project.
- reports MAY leave the machine only when the state home contains the installer-written
  `install-context.properties` and the build carries a configured project token. Source
  checkouts, tests, CI, and development runs MUST NOT send production telemetry, and tests MUST use
  a local endpoint
- telemetry failures MUST NOT fail setup, worker startup, or any Trello or Codex operation

## Appendix A. SSH Worker Extension (OPTIONAL)

This appendix describes a common extension profile in which Symphony keeps one central orchestrator
but executes worker runs on one or more remote hosts over SSH.

Extension config:

- `worker.ssh_hosts` (list of SSH host strings, OPTIONAL)
  - When omitted, work runs locally.
- `worker.max_concurrent_agents_per_host` (positive integer, OPTIONAL)
  - Shared per-host cap applied across configured SSH hosts.

### A.1 Execution Model

- The orchestrator remains the single source of truth for polling, claims, retries, and
  reconciliation.
- `worker.ssh_hosts` provides the candidate SSH destinations for remote execution.
- Each worker run is assigned to one host at a time, and that host becomes part of the run's
  effective execution identity along with the card workspace.
- `workspace.root` is interpreted on the remote host, not on the orchestrator host.
- The coding-agent app-server is launched over SSH stdio instead of as a local subprocess, so the
  orchestrator still owns the session lifecycle even though commands execute remotely.
- Continuation turns inside one worker lifetime SHOULD stay on the same host and workspace.
- A remote host SHOULD satisfy the same basic contract as a local worker environment: reachable
  shell, writable workspace root, coding-agent executable, and any required auth or repository
  prerequisites.

### A.2 Scheduling Notes

- SSH hosts MAY be treated as a pool for dispatch.
- Implementations MAY prefer the previously used host on retries when that host is still available.
- `worker.max_concurrent_agents_per_host` is an OPTIONAL shared per-host cap across configured SSH
  hosts.
- When all SSH hosts are at capacity, dispatch SHOULD wait rather than silently falling back to a
  different execution mode.
- Implementations MAY fail over to another host when the original host is unavailable before work
  has meaningfully started.
- Once a run has already produced side effects, a transparent rerun on another host SHOULD be
  treated as a new attempt, not as invisible failover.

### A.3 Problems to Consider

- Remote environment drift:
  - Each host needs the expected shell environment, coding-agent executable, auth, and repository
    prerequisites.
- Workspace locality:
  - Workspaces are usually host-local, so moving a card to a different host is typically a cold
    restart unless shared storage exists.
- Path and command safety:
  - Remote path resolution, shell quoting, and workspace-boundary checks matter more once execution
    crosses a machine boundary.
- Startup and failover semantics:
  - Implementations SHOULD distinguish host-connectivity/startup failures from in-workspace agent
    failures so the same card is not accidentally re-executed on multiple hosts.
- Host health and saturation:
  - A dead or overloaded host SHOULD reduce available capacity, not cause duplicate execution or an
    accidental fallback to local work.
- Cleanup and observability:
  - Operators need to know which host owns a run, where its workspace lives, and whether cleanup
    happened on the right machine.
