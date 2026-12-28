# Symphony for Trello

[![OpenSSF Scorecard](https://api.scorecard.dev/projects/github.com/martin-francois/symphony-trello/badge)](https://scorecard.dev/viewer/?uri=github.com/martin-francois/symphony-trello)
[![OpenSSF Best Practices](https://www.bestpractices.dev/projects/13602/badge)](https://www.bestpractices.dev/projects/13602)

Symphony for Trello lets Codex work from Trello cards. Use it when prompts and terminal history are
not enough, and you want a clear board that shows what Codex should do, what is running, and what is
ready for review.

<!-- readme-demo-video -->
https://github.com/user-attachments/assets/3a9b6c7f-04df-4b54-96fc-ad26e0a17ab5

Use it when you want to:

- Plan Codex work in Trello.
- Reuse an existing engineering board.
- Create a simple board just for Codex tasks.
- Let Codex pick up ready cards without starting each one by hand.
- Keep each card in its own local workspace.
- Have Codex comment on the card and move it to review when it is done.
- Check running and retrying work with `symphony-trello status` or the local status page.

Trello is still where you plan and review work. Codex still writes the code. Symphony connects them
so the same workflow can run again and again.

You can use it with one board, or run it for several boards at the same time.

Symphony for Trello is a variant of [OpenAI's Symphony](https://github.com/openai/symphony) adapted
for Trello. The original Symphony spec uses Linear; this project keeps the same orchestration idea
and maps it to Trello boards, lists, and cards. In Trello, a list is the board column that contains
cards, for example `Ready for Codex` or `In Progress`.

Symphony for Trello is an independent project. It is not affiliated with, endorsed by, or sponsored
by OpenAI, Atlassian, or Trello.

Symphony for Trello is preview automation for trusted environments. Start with a disposable board or
a small low-risk project, then expand once the workflow matches how you review and merge work.

## Quick Start

Use the installer for the shortest path to a working local board. It installs Symphony for Trello,
checks the required tools, runs guided setup, and starts the local worker.

macOS, Linux, and Windows through WSL2:

```bash
curl -fsSL https://symphony-trello.fmartin.ch/install.sh | bash
```

For Windows, WSL2 is recommended. Run the Linux installer inside WSL2.
Native Windows PowerShell is best effort; see [Installer Reference](#installer-reference).

Follow the prompts. When setup finishes, create a Trello card and move it to `Ready for Codex`.
Symphony should move the card to `In Progress`, add or update one `## Codex Workpad` Trello comment
with what Codex is doing, then move the card to the next review, blocked, merge, or done list when
the workflow says to.

If the card does not move or the workpad comment does not appear, run `symphony-trello status` and
`symphony-trello logs`. For issue reports, see [Operations](#operations).

To practice the card flow first, run `symphony-trello tutorial`. It uses a temporary Trello board
and archives it at the end. See [Guided Tutorial](#guided-tutorial).

## How It Works

1. You put a Trello card in a configured active list such as `Ready for Codex`.
2. Symphony polls the board, claims the next eligible card, and creates a local workspace for it.
3. Symphony starts the Codex CLI in app-server mode inside that workspace.
4. Codex receives the `WORKFLOW.md` prompt with the card title, description, comments, and routing
   rules.
5. Codex works in the workspace, keeps one `## Codex Workpad` comment current, and moves the card to
   `In Progress`, `Human Review`, `Blocked`, `Merging`, or `Done` when the workflow says to.
6. Symphony keeps the same Codex session going while the card remains active, then stops when the
   card reaches a review, blocked, terminal, or otherwise inactive list.
7. You check running and retrying cards with `symphony-trello status`, the local status page, or
   JSON API.

## Table of Contents

- [Quick Start](#quick-start)
- [How It Works](#how-it-works)
- [What You Get](#what-you-get)
- [Trello Setup](#trello-setup)
- [Using Symphony Day To Day](#using-symphony-day-to-day)
- [Installer Reference](#installer-reference)
- [Advanced Setup](#advanced-setup)
- [Workflow Contract](#workflow-contract)
- [Advanced Configuration](#advanced-configuration)
- [Operations](#operations)
- [Safety Posture](#safety-posture)
- [Building 1.0.0 by the Numbers](#building-100-by-the-numbers)
- [Contributing and Security](#contributing-and-security)

## What You Get

All Symphony for Trello features work with Trello's Free plan.

- Guided local setup that can create a Trello board for you or connect an existing board.
- An optional [guided tutorial](#guided-tutorial) that lets you practice the card flow on a
  temporary Trello board.
- A repeatable Trello flow from `Ready for Codex` to active work, human review, blocked, merge, and
  done lists.
- One local workspace per Trello card so Codex work is separated by task.
- Optional GitHub pull request flow for repository-changing work.
- Trello comments that show progress, blockers, validation, and handoff notes on the card.
- Scoped Trello tools let Codex comment on, update, and move its current Trello card without access
  to the Trello API credentials. Symphony performs permitted Trello operations on Codex's behalf
  and enforces the configured write controls.
- Optional follow-up cards: Codex can file useful out-of-scope work as a separate, linked Trello card
  instead of growing the current card.
- A local worker status page and JSON API for running, retrying, blocked, and finished work.
- Configurable workflow files for board lists, workspace paths, Codex settings, concurrency, and
  safe local file access.

## Trello Setup

Trello has three concepts that matter for Symphony:

- A **Workspace** groups boards and is also where Trello lets you create a custom Power-Up for API
  access.
- A **Board** is the project or queue Symphony polls.
- **Lists** are the board columns that contain cards. `WORKFLOW.md` and tool fields use names
  like `active_list_ids`, `allowed_move_list_names`, `list_id`, and `list_name`.

Symphony reads cards, creates local Codex workspaces, and runs Codex. When GitHub integration is
configured, the generated workflow tells Codex to commit the change, create or update a pull request,
leave a Trello handoff comment, and move the card to `Human Review` when the PR is ready for a
person. Without GitHub integration, the workflow stays local/non-GitHub and does not create the
GitHub-specific `Merging` list.
When several active Trello lists have cards, Symphony handles later workflow lists first, such as
`Merging` before `In Progress` before `Ready for Codex`, then uses priority labels and Trello card
position within the same list.

Start with the browser setup below. Those steps create the Trello credentials used by both board
setup paths.

### One-Time Browser Setup: Workspace, API Key, Token

Complete these browser steps once. The installer's guided setup links here when it asks for the
Trello API key. If you create or import a board with the commands in the next sections, complete
these steps first. Symphony can set up everything for you, but Trello requires you to create the
Workspace and authorize the API token in the browser.

1. Sign in to Trello in your browser.
2. [Create a Workspace](https://support.atlassian.com/trello/docs/creating-a-new-workspace/) if you
   do not already have one that you want to use with Symphony.

   The Workspace owns the Trello app/admin entry that provides the API key. If you create a new
   board with Symphony, the board is created in this Workspace. If you import an existing board, the
   token you generate here must be able to access that board. It is fine to use a Workspace that also
   contains non-Symphony boards; Symphony only polls the board configured in `WORKFLOW.md`. Create a
   separate Workspace when you want cleaner separation of automation credentials, collaborators, or
   boards.

3. Open the [Trello apps administration page](https://trello.com/power-ups/admin).
4. If Trello asks you to accept or complete a developer agreement before creating an app, complete
   that browser flow.
5. Click `New` to create a new app/admin entry for the Workspace.
6. Fill the required fields with clear, recognizable values:

   - `Name`: `Symphony for Trello Automation`
   - `Workspace`: the Workspace you created or chose above
   - `Email` / `Support Contact`: an email you control
   - `Author`: your name or your team name
   - `iframe Connector URL`: leave this blank. Symphony only needs REST API credentials and does not
     need a board-enabled Power-Up UI.

7. Create the app/admin entry.
8. Open its `API Key` tab and choose `Generate a new API Key`.
9. If Trello warns that generating a key replaces the API key used for Personal Data Storage and
   GDPR compliance, continue when this is the new `Symphony for Trello Automation` app/admin entry.
   For an existing app already used elsewhere, rotating the key means those uses must be updated.
10. Copy the API key somewhere temporary. The API key identifies the app and is not sensitive.
11. On the same API key page, click the `Token` link. The link is just a linked word inside a paragraph
    next to the key. The token is the sensitive credential.
12. Review the authorization screen. Confirm it shows `Symphony for Trello Automation`, your Trello
    account, and permissions to make comments and create or update cards, lists, boards, and
    Workspaces.
13. Click `Allow`.
14. Copy the generated token. Treat it like a password: it grants access as your Trello account to
    boards and Workspaces your account can access.
15. Give both values to Symphony. Choose the way that matches how you are setting it up:

    - With the installer or guided setup, go back to the terminal where guided setup is waiting.
      The installer starts guided setup for you. Later you can start it yourself with the
      `symphony-trello setup-local` command. Paste the API key at the `Trello API key:` prompt and
      press Enter. Paste the token at the `Trello token:` prompt and press Enter. Setup asks only
      for values it does not already have, so you may see only one of these prompts. The terminal
      does not show the token while you paste it. Setup saves the values for you, so you do not
      need to edit a `.env` file.
    - With commands that do not ask for credentials, such as `new-board` and `start` from
      [Fast Path: Create The Recommended Board](#fast-path-create-the-recommended-board) or
      `import-board` from [Fast Path: Import An Existing Board](#fast-path-import-an-existing-board),
      save both values in the `.env` file read by the command you will run:

      - Fresh installed `symphony-trello` command on normal Linux, macOS, or WSL2:
        `$HOME/.config/symphony-trello/.env`
      - Existing default installs upgraded from the older single-home layout keep using the path
        from their install context, usually `$HOME/.local/share/symphony-trello/config/.env`
      - Custom installs use the selected `SYMPHONY_HOME` or `SYMPHONY_TRELLO_CONFIG_DIR` config
        path.
      - Installed `symphony-trello` command on MicroOS-like systems where the installer chose the
        `/var` layout: `/var/lib/symphony-trello/users/<user>/config/.env`
      - Source checkout with Maven: the project-root `.env` file

      ```properties
      TRELLO_API_KEY=replace-with-generated-key
      TRELLO_API_TOKEN=replace-with-generated-token
      ```

      Symphony sends the key and token of an `.env` file only to `https://api.trello.com/1`. If a
      workflow uses another Trello API, for example a local test server, add
      `TRELLO_API_ENDPOINT=<that endpoint>` to the same file. The same holds for `TRELLO_API_KEY`
      and `TRELLO_API_TOKEN` exported in the shell: export `TRELLO_API_ENDPOINT` next to them.
      A start, setup, or card command that would send the credentials elsewhere stops and prints
      the line to add.

### Fast Path: Create The Recommended Board

Use this path when you are new to Trello or want Symphony to create a clean `Inbox` -> `Ready for
Codex` -> `In Progress` -> `Blocked` -> `Human Review` -> `Merging` -> `Done` board for you. One
command creates the board, creates the recommended lists, and writes a workflow file for that
board. This direct command keeps the GitHub PR flow enabled by default. Use `setup-local` or pass
`--no-github` when you want a local/non-GitHub workflow without `Merging`.

Now create the board and workflow:

```bash
symphony-trello new-board --name "Symphony Work Queue"
```

When this board is for one repository, save its clone URL during setup:

```bash
symphony-trello new-board --name "Symphony Work Queue" \
  --repository-url https://github.com/OWNER/REPO.git
```

For a non-GitHub board:

```bash
symphony-trello new-board --name "Symphony Work Queue" --no-github
```

If your token can access exactly one Workspace, Symphony uses it automatically. If your token can
access multiple Workspaces, the command stops and asks for `--workspace-id`. Show the available ids:

```bash
symphony-trello list-workspaces
symphony-trello new-board --name "Symphony Work Queue" --workspace-id workspace-id-from-list-workspaces
```

The command creates this Trello board layout:

1. `Inbox`
2. `Ready for Codex`
3. `In Progress`
4. `Blocked`
5. `Human Review`
6. `Merging`
7. `Done`

It also writes a workflow that:

- Dispatches from `Ready for Codex`, `In Progress`, and `Merging`.
- Treats `Done` as the terminal list.
- Lets Codex move cards to `In Progress`, `Human Review`, `Blocked`, and `Done`.
- Uses a `workspaces` directory beside config storage, or beside the source checkout when config
  is inside it. Installed wrappers supply their configured workspace directory.
- Chooses a stable HTTP status port.
- Sets `max_concurrent_agents: 1`, so Symphony starts one card at a time from this board.

With `--no-github`, `Merging` is not created. The active lists are `Ready for Codex` and
`In Progress`, and the workflow does not require PR publication or merging.
During guided `setup-local`, `--no-in-progress` can create a local board without `In Progress`; in
that case picked-up cards stay in the active list until they move to review or blocked.

Starting an external file with `start --workflow PATH` now imports a managed snapshot and connects
its board before launch. Use `start --workflow PATH` again to import later source edits. Starting
the managed path keeps the existing snapshot. Relative file references retain their original base
directory. If the board already has another workflow, the new file replaces it. If their contents
differ, Symphony keeps the previous one as `<workflow file name>.backup-<UTC time>` in the config
directory and prints its path.
Status, logs, stop, disconnect and diagnostics accept the managed path or its original
source alias, including after a workflow or credential file becomes unreadable. Run connection and
policy administration from a trusted terminal. Restricted agents use the card helper instead.

Before you start a workflow from version 1.x with 2.0.0 or later, check its `workspace.root`. Codex
can no longer write in the config directory or the application directory, so workspaces there are
refused with `cannot grant workspace access`. Source setups and the example workflow of version 1.x
used `./workspaces`, which can be in one of them. If yours is, stop the worker, move the directory
out of both, set `workspace.root` to its new path, and run `start --workflow PATH` again. If no board
is connected to the workflow, stop its worker before you update, because `stop` of version 2.0.0
finds only connected workflows. The default paths of the installers are not affected.

The first run writes `WORKFLOW.md`. If that file already exists and you did not pass `--workflow`,
Symphony keeps the existing file and writes a board-specific file instead. For a board named
`My Project`, the next file is `WORKFLOW.my-project.md`. If that file also exists, Symphony adds a
number, such as `WORKFLOW.my-project-2.md`. It also skips the file name of a connected board whose
workflow file is missing, so that board stays connected and works again once you restore the file.
Very long board-name slugs are shortened with a stable hash so the generated workflow file name stays
filesystem-safe. Symphony also chooses the first unused status port from `18080`, `18081`, `18082`,
and so on by checking other workflow files in the same folder and the ports of your connected
boards. Use `--server-port` when you want to choose the port yourself.

`import-board` does not pick another name. It stops when `WORKFLOW.md` exists or belongs to another
connected board, even if that board's file is missing. Pass `--workflow PATH` to use another file.

Pass `--force` only when you intentionally want to replace the selected workflow file:

```bash
symphony-trello new-board --name "Symphony Work Queue" --force
```

Start Symphony with the command printed under `Next` after the file is generated. It looks like
this:

```bash
symphony-trello start --env .env --workflow WORKFLOW.md
```

Use the generated board like this:

1. Put raw ideas or incomplete tasks in `Inbox`.
2. Move only cards that are ready for agent work into `Ready for Codex`.
3. Symphony starts Codex for cards in `Ready for Codex`.
4. Symphony moves the card to `In Progress` before Codex starts, so the board shows active work.
5. Codex works in a local workspace, creates or updates a pull request for repository-changing work,
   adds a Trello comment with its summary and verification notes, and moves the card to
   `Human Review` when the PR is ready for human review.
6. If PR checks fail because of the card's changes or current branch, Codex keeps the card in
   `In Progress`, reruns the failing check or closest local equivalent, fixes reproducible failures,
   pushes again, and repeats the review sweep. If the related CI failure passes locally and looks
   flaky, Codex can move the card to `Human Review` with that caveat. If CI cannot run, Codex runs
   equivalent local CI checks. If CI fails for a clearly unrelated reason, Codex does not try to
   reproduce that unrelated failure locally; it explains why the failure is unrelated in the Trello
   comment.
7. If Codex cannot safely finish the work, it adds a blocker comment and moves the card to
   `Blocked` so the problem is visible from the board.
8. If changes are needed, a human moves the card from `Human Review` back to `Ready for Codex`.
   Codex treats that as rework: it rereads the updated card, new Trello comments, the existing
   workpad, and linked PR feedback before changing code again. It normally updates the existing PR
   instead of starting over.
9. If the work is accepted and should be merged by Codex, a human moves the card to `Merging`.
   Codex treats `Merging` as the approval signal, runs the merge helper skill, checks PR feedback and CI,
   resolves addressed GitHub review threads when GitHub allows it, follows the repository's merge
   policy, and moves successfully merged work to `Done`.
10. If you merge outside Codex instead, move the card to `Done` yourself after the work is accepted and
   merged.
11. If there is nothing to merge, such as a question-only card or local-only work, move the card from
   `Human Review` straight to `Done` after review. Codex says so in its handoff comment.

### Fast Path: Import An Existing Board

Use this path when you already have a Trello board and want Symphony to write a starter
[`WORKFLOW.md`](#workflow-contract) for that board.

1. Copy the board short link from the board URL.
   In `https://trello.com/b/SYNTH001/my-board`, use `SYNTH001`.
2. Run the import command:

```bash
symphony-trello import-board --board SYNTH001 --active "Ready for Codex" --in-progress "In Progress" --terminal Done --blocked Blocked
```

Add `--repository-url URL` when every card handled by the imported workflow normally belongs to the
same repository. Omit it to keep the workflow repository-general.

Add `--no-github` when the imported board should not use GitHub PR publication or merging:

```bash
symphony-trello import-board --board SYNTH001 --active "Ready for Codex" --in-progress "In Progress" --terminal Done --blocked Blocked --no-github
```

You may omit list options when the board already uses the default list names:

- Omit `--active` when the board has `Ready for Codex`.
- Omit `--in-progress` when the board has `In Progress`.
- Omit `--terminal` when the board has `Done`.
- Omit `--blocked` when the board has `Blocked`.

If your board has no in-progress list, Codex leaves picked-up cards in the active list until it moves
them to review or blocked. If your board has no blocked list, import falls back to the review handoff
list, so blocked cards still leave the active list. Create a blocked list or pass `--blocked` when
you want blocked work separated from reviewable work.

For an existing team board, be deliberate about `--active`: every open card in that list is eligible
for Codex work. A conservative import starts with a new list named `Ready for Codex` and only moves
cards there after they have a clear title, useful description, and acceptance criteria.

When the imported board has a list named `Human Review`, the starter workflow allows Codex to move
reviewable work there after it has created or updated a PR for repository-changing work. Boards that
still use a `Review` list remain supported when `Human Review` is absent. If there is no obvious
review list, the generated workflow keeps Trello writes disabled until you choose one. Do not run a
write-disabled workflow with blocked cards left in `Ready for Codex` unless you plan to move them
manually; they can be picked up again.

When the imported board has a list named `Merging` and a terminal list such as `Done`, the
starter workflow treats `Merging` as the human approval list for merging and allows Codex to move
merged work to the terminal list. Boards without `Merging`, or without a terminal list, still
work for implementation and human review; merging stays a manual step unless you add both lists to
the workflow.

Common setup command options:

- `--workflow PATH`: write the generated workflow file somewhere other than `WORKFLOW.md`. Use this
  when you want to choose the exact file name yourself. If that file exists, Symphony stops unless
  you also pass `--force`. If the path belongs to another connected board, the new connection replaces
  that board's connection, and setup prints which board it replaced.
- `--workspace-root PATH`: choose where Symphony creates the local work directory for each Trello
  card. Source setup defaults to a `workspaces` directory outside config storage and the application
  checkout. Choose an absolute path to use another disk; restricted workers require it to remain
  outside protected directories.
- `--repository-url URL`: save the workflow's usual clone source in `repository.default_url`.
  `setup-local`, `new-board`, and `import-board` accept credential-free HTTP(S), username-only
  `ssh://`, SCP-style SSH, and `file://` URLs without query strings or fragments. Setup validates
  the URL format locally; it does not contact the repository.
- `--server-port PORT`: choose the HTTP status port written into the generated workflow. Use a port
  from `1024` through `65535`. If you omit it, Symphony uses the first unused workflow port starting
  at `18080`. Setup refuses a port that belongs to another connected board, even while that board is
  stopped. If you choose an existing board at the prompt, setup checks the port only after you name
  the board, because a connected board can keep its own port. An interactive `--dry-run` without
  `--board`, `--board-name`, or `--workflow` does not check the port.
- `--max-agents N`: choose how many cards from this board are processed concurrently. Guided setup
  asks about this when you do not pass the option. Keep `1` until your machine can run several Codex
  sessions, builds, tests, package installs, and network calls at once. If cards depend on other
  cards, add prerequisite checklist items before moving them into `Ready for Codex`.
- `--codex-model MODEL`: write a Codex model into generated workflows without prompting. Any model
  ID is accepted, including one the installed Codex CLI does not list. Omit it during guided setup to
  pick a model from the installed Codex model list or to enter another model ID.
- `--codex-reasoning-effort EFFORT`: write a Codex reasoning effort into generated workflows
  without prompting. When the selected model advertises supported efforts, the value must exactly
  match one of them; setup reports the accepted values when it rejects a choice. If the model does
  not advertise an effort list, the value remains a pass-through Codex setting.
- `--codex-review-model MODEL` and `--codex-review-reasoning-effort EFFORT`: set the model and
  reasoning effort for the review Codex runs before handoff. Without them the review uses the
  workflow's own Codex model and effort, and the workflow shows both keys as commented-out lines.
- `--force`: replace an existing workflow file. Use this only when you are fine losing the current
  generated workflow content. With `new-board` and `import-board`, this can also replace the connected
  board that uses the file. Guided setup without `--workflow` never does that.
- `--key` and `--token`: pass Trello credentials directly for this one command instead of reading
  them from `.env` or environment variables. An empty value, for example from an unset shell
  variable, is an error.
- `--workspace-id ID`: choose the Trello Workspace for a new board when your token can access more
  than one Workspace.
- `--active NAME`: during `import-board`, choose an exact Trello list name that Symphony may poll
  for ready work. Repeat `--active` for multiple active lists.
- `--terminal NAME`: during `import-board`, choose an exact Trello list name that means work is done.
  Repeat `--terminal` for multiple terminal lists.
- `--in-progress NAME`: during `import-board`, choose the Trello list where Codex should move a
  card immediately after it is picked up. If you omit it, import uses `In Progress` when the board has
  that list. If no in-progress list is configured, the card stays in the active list while
  Codex works.
- `--no-in-progress`: during guided `setup-local` or `import-board`, do not configure pickup moves
  even when the board has an `In Progress` list. For a new guided local board, the `In Progress` list
  is not created.
- `--blocked NAME`: during `import-board`, choose the Trello list where Codex should move cards it
  cannot safely finish. If you omit it, import uses a list named `Blocked` when the board has one.

## Using Symphony Day To Day

This section explains the board features you use after setup. It does not cover every configuration
possibility; use [Advanced Configuration](#advanced-configuration) when you need to change how the
workflow is wired.

The recommended board gives you a simple flow:

- `Inbox`: collect ideas, rough tasks, and notes that are not ready for Codex yet.
- `Ready for Codex`: put cards here when they have enough context for Codex to start.
- `In Progress`: Symphony moves a card here when Codex is actively working on it.
- `Blocked`: Codex moves a card here when it cannot safely continue without a human or environment
  fix.
- `Human Review`: Codex moves work here when it is ready for a person to review. If you find
  something that needs more work, comment on the Trello card or on the linked PR, then move the card
  back to `Ready for Codex`.
- `Merging`: move a reviewed card here when you want Codex to do final checks and merge the pull
  request.
- `Done`: finished work. For PR-based work, Codex moves the card here after you move it to
  `Merging` and the PR merges successfully. For work that does not need a PR, move it here after
  human review is complete.

For a normal coding task, write the Trello card like you would write a clear issue or a prompt you
would normally send to a coding agent. Include the goal, important constraints, what should not
change, and how you expect the result to be verified. Then move the card to `Ready for Codex`.
Symphony picks it up, moves it to `In Progress`, gives Codex the card title, description, comments,
and workflow instructions, and keeps the card visible on the board while work is running.

Codex keeps one Trello comment named `## Codex Workpad` up to date. The workpad is the best place to
look while a card is running: it should say what Codex is doing, what it has learned, what remains,
and whether it is blocked. Symphony updates that same comment instead of creating a long stream of
progress comments.

Every comment Symphony writes on a card ends with a small italic `Written by Symphony` line. That
includes the workpad, handoff and blocker comments from Codex, the blocker-recheck status, and the
prerequisite waiting comment. Comments you write yourself never get that line, so you can tell them
apart even when Symphony posts through your Trello account. Older Symphony comments get the line the
next time Symphony changes them. Existing `Managed by Symphony` footers remain recognized; their
wording changes on the next content update without a bulk rewrite.

Use normal Trello checklists when one card must wait for another. Add a checklist such as
`Must finish first`; the checklist name is only for people. Put one bare Trello card reference in
each prerequisite item, for example `https://trello.com/c/abc123`. Symphony waits until each linked
card is in a list that this workflow treats as finished, such as `Done`. It keeps the checklist
checkmarks in sync and keeps one waiting comment on the blocked Trello card.

Keep related Trello card links out of prerequisite checklists, or write them as Markdown links such
as `related to [the API card](https://trello.com/c/abc123)`. A bare Trello card link with extra text,
such as `Wait for https://trello.com/c/abc123`, is unclear and blocks until someone fixes the
checklist. Links in descriptions, Trello comments, attachments, and Markdown checklist links are
given to Codex as context. Codex can use them to notice likely missing prerequisites before it edits,
but those links do not block scheduling by themselves.

Use priority labels when one ready card should run before another. The default labels are `p1`,
`p2`, `p3`, `p4`, `priority: critical`, `priority: high`, `priority: medium`, and `priority: low`.
Within the same active Trello list, higher-priority cards run first. When priority is the same,
Trello card order decides. Configure this with
[`tracker.priority_labels`](#dispatch-controls).

With the default concurrency, Symphony works on one card per board at a time. That keeps review and
dependency ordering easy to understand. You can run several boards at once; each connected board has
its own workflow and worker. If you later raise per-board concurrency, make sure your machine can run
several Codex sessions and project test suites at the same time, and make sure the cards do not rely
on each other being completed in a specific order. Configure this with
[`agent.max_concurrent_agents`](#dispatch-controls) and
[`agent.max_concurrent_agents_by_state`](#dispatch-controls).

If setup found an authenticated GitHub CLI, your workflow can include GitHub support automatically.
For repository-changing work, Codex can then create or update a pull request. `Human Review` means a
person should review the Trello result and the PR. If review feedback needs more work, write the
finding on the Trello card or, when there is a linked PR, on the PR. Then move the card back to
`Ready for Codex`. Codex treats that as rework, rereads the card, comments, workpad, PR feedback,
and checks, and normally updates the existing PR instead of starting over.

To get a pushed branch without a PR for one card, add the Trello label `No PR` to the card. Codex
then runs the repository's local checks, pushes the branch, writes a proposed PR title and
description to an untracked `PR.md` file in the task checkout, and moves the card to `Human Review`.
The handoff comment names the checkout path, the branch, the branch link on GitHub, and the `PR.md`
path. See [Branch-Only Handoff](#branch-only-handoff) for the details, how to ask for a PR later,
and how to make a whole board branch-only.

### Guided Tutorial

The guided tutorial lets you practice the card flow before you use your own board. It creates a
temporary Trello board named `Symphony for Trello tutorial (temporary)` with the recommended lists
and one sample card. You move the card in Trello. The tutorial checks the board through the Trello
API, and when the card is not where it should be, it prints the expected state and the board URL.

Guided `setup-local` asks whether you want to try it right after setup. An interactive installer
asks after setup, worker startup and autostart are complete. No, Enter and EOF decline the offer.
Non-interactive setup prints the command. You can run it any time:

```bash
symphony-trello tutorial
```

The walkthrough covers:

- Moving a card to `Ready for Codex`.
- Symphony moving the card to `In Progress` and writing the `## Codex Workpad` comment.
- The handoff to `Human Review`.
- Rework: you add a Trello comment and move the card back to `Ready for Codex`.
- The default of one card per board at a time and `agent.max_concurrent_agents`.
- `Done`, or `Merging` and the merge step when GitHub integration is configured.

The tutorial plays Symphony's part itself. It does not connect the board to a worker, so no Codex
work runs and no pull request is created. It does not change your connected boards, workflow files,
or repositories.

Each step checks the board every 5 seconds for up to 3 minutes. Press Enter to check right away, type
`s` to let the tutorial do the step for you, or type `q` to stop. After 3 minutes, the tutorial checks
only when you press Enter.

At the end, the tutorial asks `Archive the temporary tutorial board now? [Y/n]`. Archiving is the
default. The tutorial also archives the board when it stops because of an error or when you press
Ctrl+C. It only archives the board it created in that run.

Options:

- `--offer` asks before starting and returns without prompting when no terminal is attached.
  Declining does not read credentials or board configuration.
- `--github` includes the GitHub pull request part and `--no-github` leaves it out. Without either
  option, the tutorial includes it when one of your connected boards uses GitHub integration.
- `--no-cleanup` keeps the temporary board instead of asking whether to archive it.
- `--workspace-id ID` picks the Trello Workspace for the temporary board. Without it, the tutorial
  uses your only Workspace or asks which one to use.

### One Workflow For One Repository

When every card in a workflow belongs to the same repository, set the workflow repository
default once. Then cards do not need to repeat the repository URL.

Guided `setup-local` asks:

```text
If this board is for one Git repository, enter its clone URL; press Enter for a general-purpose board:
```

Enter the clone URL to save it as `repository.default_url`, or press Enter to keep the workflow
repository-general. Non-interactive setup and the direct `new-board` and `import-board` commands use
`--repository-url URL`. Setup output names the generated workflow file where you can add or change
`repository.default_url` later; manual editing remains available for advanced cases.

In the workflow file front matter, set `repository.default_url`:

```yaml
repository:
  default_url: https://github.com/OWNER/REPO.git
  default_path: null
```

Use the normal clone URL for the project. Generic Git remotes supported by the workflow contract are
valid too; the repository does not have to be hosted on GitHub. Do not include credentials, query
strings, or fragments.

`repository.default_path` is an advanced setting for reusing a local checkout. Leave it `null` for
the common one-repository setup described above; see [Advanced Setup](#advanced-setup) for details.

With this setting, Symphony gives Codex fallback repository context for cards handled by the
workflow. A card can override the workflow default when it clearly identifies a different
repository. A labelled source line is the most explicit form:

```text
Repository URL: https://github.com/OTHER-OWNER/OTHER-REPO.git
```

The effective order is: explicit card repository source, then one unambiguous repository identity
in ordinary card task context, then `repository.default_url`, then `repository.default_path`, then
no repository. For local repositories, use `repository.default_path` instead of
`repository.default_url`.

A selected source provides repository context. It does not make every card a repository-changing
task, and Codex should not create a checkout unless the card needs repository files. A fully
qualified GitHub issue or pull request URL remains its own direct API target, even when it names a
different repository. A full repository, issue, pull-request, or file URL, `owner/repository`, or
equivalent unambiguous card context supplies repository identity without requiring a special label.
Codex derives the normal credential-free clone URL from that identity only when the requested work
needs repository files. A selected remote URL also includes repository identity. For a selected local path
or `file://` source, Codex uses a repository-relative issue or pull request reference only when
read-only inspection finds exactly one explicit, unambiguous compatible remote. Otherwise, Codex
blocks and requests a fully qualified repository URL together with the issue or pull request number.
It does not derive identity from the local path, directory name, or branch.

Codex validates an explicit selected source with a read-only probe before it works on the card. A
workflow default is validated only when the card does not identify another repository. Validation does
not create a checkout or write to the selected source. A malformed, unavailable, unreadable, or
uncheckoutable selected source blocks the card even when the requested work would otherwise be
repository-independent. When no source is selected, repository-independent work and direct fully
qualified API targets can proceed. Codex must not infer repository identity from unrelated checkouts,
earlier cards, or files left in the workspace.

If `repository.default_url` remains malformed after compatibility normalization, exactly one
unambiguous card repository identity overrides that unused fallback. Full issue and pull-request URLs
remain checkout-free for API-only work; repository-changing work may use a full repository, issue,
pull-request, or file URL, `owner/repository`, or equivalent single identity. With no card identity,
the malformed workflow URL blocks unconditionally, including for repository-independent work. With
conflicting card identities, Codex blocks rather than choosing one. A lower-priority
`repository.default_path` never supplies identity or replaces the malformed selected URL; after one
card identity overrides the URL, the path is only a checkout candidate whose Git remotes must match
that identity.

When a task needs repository files, Codex prepares the checkout only after selecting one repository
identity. A configured `repository.default_path` remains a candidate when the selected identity is a
remote, including an explicit card remote, but it is used first only after read-only inspection proves
its Git remotes match that identity. The configured path never establishes identity, and Codex does
not assume it matches merely because it was configured with a workflow URL. An explicitly selected
local path is already the selected checkout and does not receive a second configured path candidate.
Otherwise, Codex searches accessible local checkouts and compares their Git remotes with the selected
identity; one matching checkout is reused without cloning, while an ambiguous match blocks. Codex
clones only when no matching local repository exists. For either a reused or new repository, it
fetches the remote default branch before creating a separate task worktree from that freshly fetched
branch. A card that
explicitly requests another branch, ref, base, or checkout arrangement overrides this default. Local
directory names, current branches, earlier cards, and workspace residue never establish repository
identity.

Existing workflow files keep compatibility for `repository.default_url` values wrapped like prose
tokens or followed by prose punctuation. Symphony removes that outer punctuation before validation.
A default URL that is valid after this normalization is a selected source, not a malformed one.
Existing persisted `WORKFLOW.md` files also do not need regeneration for repository-need
classification. Symphony appends a final authoritative runtime repository-source context after the
workflow prompt. When that context reports no selected source, it explicitly supersedes legacy
instructions that blocked unconditionally on a missing source and requires the current task to be
classified first. "No selected source" does not mean "no repository": Codex still uses a single
unambiguous repository identity in ordinary card context.

Move a card to `Merging` when you have reviewed it and want Codex to merge the PR. `Merging` tells
Codex to do final checks, review PR comments and checks, follow the repository's merge policy, and
move the card to `Done` when the PR merges successfully. If there is exact feedback that was already
on the PR before the card entered `Merging`, Codex can make that fix first and then merge after
clean checks. If the feedback needs a broader change or is unclear, Codex should move the card back
to `Human Review` with the reason. If merging is blocked by an unresolved review, required approval,
failing check, auth problem, or repository rule, Codex should move the card to `Blocked` with the
next human action.

`Merging` is for pull requests and branch-only work. If a reviewed card with nothing to merge lands in `Merging`
anyway, Codex checks the latest review handoff for the current work after any reopening. If a human
comment is newer than that handoff, Codex replies and returns the card to `Human Review`. With no
new feedback, it records that no merge was needed and moves the card to `Done`. A card with no PR
and no review handoff for its current work goes to `Blocked`, so an old handoff cannot close a
reopened card.
Codex can tell which list a card is in because generated workflow prompts include the line
`Current Trello list: {{ card.state }}`. A hand-written or older workflow file without that line
makes Codex treat a `Merging` card like new work and return it to `Human Review`. Add the line under
the card title, or regenerate the workflow with `--force` if you have no local edits to keep.

`Blocked` is for work that needs attention before Codex can continue. Common examples are missing
credentials, missing allowed file access, unclear requirements, failing external services, or a PR
state that cannot be resolved automatically. After fixing the problem, move the card back to
`Ready for Codex` so Codex can continue with the new context. When the newest ordinary Trello
comment is an explicit `Blocked:` or `Blocked by ...` handoff, the generated workflow keeps one
managed blocker-recheck status. Because the rendered prompt contains only recent comments, Codex
first calls the status tool to classify the deep comment window. A no-blocker result creates no
comment. When a blocker qualifies, the `Blocked:` comment is the comment being rechecked and stays
unchanged. The tool creates or updates a separate managed comment to show that the blocker is being
checked. It says that work resumed only after Codex confirms the old blocker no longer applies. The
managed comment ends with a readable Symphony label and a link to the comment being rechecked;
Symphony uses that exact footer to recognize the comment it may safely update.
If the initial status call fails, the run stops without another Trello write and retries the initial
check on the next dispatch rather than publishing an unsafe later handoff.

Each card gets its own local workspace. That separation makes it easier to inspect the files for one
task, avoids mixing unrelated changes, and lets Symphony clean up terminal work later. By default,
Codex can write in the card workspace. If a card needs another local repository or shared folder,
allow that path during setup or in the workflow before asking Codex to edit it. Keep broad filesystem
access for trusted boards and machines only. Configure extra write access with
[`codex.additional_writable_roots`](#allowed-host-paths-and-sandbox), and prepare workspaces with
[`hooks.after_create`](#workspace-hooks) or [`hooks.before_run`](#workspace-hooks) when needed.

You can connect more than one Trello board. This is useful when different projects or teams should
have separate queues, workspace roots, GitHub behavior, or status ports. The installer and lifecycle
commands understand connected boards, so you can check, start, stop, inspect logs, and run diagnostics
for all boards or for one selected board. To add another board after the first setup, run
`symphony-trello setup-local` again and choose to connect another board, or use `new-board` or
`import-board` directly.

If your workflow has required labels, Symphony only starts cards that have those labels. For
example, a card in `Ready for Codex` will wait until it has every required label. This is useful on
team boards where many cards are visible but only some are meant for automation. If a required label
is removed from a running or retrying card, Symphony stops treating that card as ready until the
label comes back. Configure this with [`tracker.required_labels`](#dispatch-controls).

Symphony tries again automatically after short waits when a problem is likely temporary. A card may
pause briefly if Codex exits, Trello is temporarily unavailable, a rate limit is hit, or a worker
appears stalled. `symphony-trello status` and the worker's local status page show running and
retrying cards so you can distinguish "still working" from "needs human attention". Configure the
maximum wait with
[`agent.max_retry_backoff_ms`](#dispatch-controls).

When Codex reports its structured usage-limit error, Symphony pauses new card pickup for the whole
workflow until Codex's reported reset time, when one card rechecks availability. A repeated limit
extends the pause. If no usable reset is available, Symphony waits for
`agent.max_retry_backoff_ms`. Already-running cards continue. The affected card's `## Codex
Workpad` shows the clean Codex message and next attempt when Trello comment writes are enabled, and
the status page shows the active `CODEX_USAGE_LIMIT` pause. Concurrent cards launched by the same
configured `codex.command` share the latest sparse rate-limit snapshot, so a reset reported to one
worker remains available when another worker reports the limit. Available account metadata is also
retained without letting absent or null fields erase an earlier value, but only events accepted from
a current worker enter that shared snapshot. Typed usage-limit event summaries expose only the clean
message, not raw provider or account details. A valid change to `codex.command` stops the old
command's pause from gating the new command; late results and events remain attributed to the command
that launched them. Late typed usage results and stale callbacks cannot change the new command's
pause, while normal card lifecycle may create an ordinary retry under the new command when the
Trello target is unchanged. Invalid workflow reloads keep the existing command scope unchanged.

### Queueing Work For Later Capacity

You do not have to babysit the CLI to make good use of a Codex usage window. Add clear, ready cards
to an active list such as `Ready for Codex` whenever you have them, even if there are more queued
cards than the current concurrency setting can run at once. Symphony works through that queue
according to workflow state, priority labels, prerequisite checklists, and
`agent.max_concurrent_agents`, so Symphony starts ready cards as capacity becomes available without
you starting each one by hand.

If capacity is temporarily unavailable, such as during a Codex usage-limit pause, queued cards wait
in their active list instead of failing. Symphony resumes dispatching them automatically when
capacity returns. A queue prepared ahead of time therefore continues across a reset period without
requiring you to retrigger each card by hand. This queueing behavior does not bypass Codex usage
limits or grant extra capacity.

Diagnostics are safe to paste into public issues by default. They summarize local setup, connected
boards, workflow files, health probes, and recent logs while hiding secrets and private context. Use
`symphony-trello diagnostics` when asking for help. Use `--deep` when a maintainer needs deeper
public-safe checks. Use `--show-private-context` only locally when you need to map diagnostics hashes
back to your own board, workflow, log file, or PID/state file. Add `--lookup <token>` when you only
need one mapping. Do not paste private-context output into public issues.

When a setup or lifecycle command fails in an unexpected way, it writes a sanitized troubleshooting
report and, in an interactive terminal with GitHub CLI signed in, offers to post it as a GitHub
issue. Failures you can fix yourself, such as missing credentials, print a next step instead. If
Codex CLI is installed and signed in, the command first asks whether Codex should investigate the
failure on your machine. The answer defaults to no. Codex gets the Symphony for Trello version, the
command name and how it was started, the error code, and the sanitized report with its location. It
runs locally, so it can read your files and sees local paths through its working directory and
writable directories. Apart from temporary files, it can change files only in the Symphony config
directory and, for a source install, the source checkout. After you agree, Symphony creates the
config directory if it is missing. If that fails, it offers the issue prompt without starting Codex
or granting another writable directory. Codex does not commit, push, or post anything. Afterwards the command shows the cause Codex found, the files it changed, and the
validation it ran. A local configuration problem gets a next step, followed by an optional issue
prompt that defaults to no. The issue draft includes the finding if you choose to post. Codex
investigation does not need GitHub CLI authentication; posting an issue does. After a validated fix
of a Symphony for Trello bug, you can post an issue that describes the failure and the fix. Only
sanitized text goes into that issue draft, and you see the full draft before you confirm. If Codex
is missing, signed out, times out after 15 minutes, or fails, the command offers the usual issue
instead. `--non-interactive` runs never start Codex.

### Manage Cards From An Agent

You can ask Codex, or another agent that runs shell commands, to work with the cards on a connected
board: "what is waiting for review?", "file a card for the flaky login test", "move the docs card to
Done". The agent uses the `symphony-trello card` commands:

```bash
symphony-trello card list --board "Symphony Work Queue"
symphony-trello card show abc12345
symphony-trello card create --title "Fix the login redirect" --description "Steps to reproduce..." --list Inbox
symphony-trello card move abc12345 --to human-review
symphony-trello card comment abc12345 --text "Waiting for the API key."
symphony-trello card archive abc12345 --confirm-title "Fix the login redirect"
```

Each command sends a typed request to a trusted local helper. The helper reads the board's Trello
key and token, applies its workflow policy, and returns the result without the credentials. Name a card by its id, its short link, or its
`https://trello.com/c/` URL. Name a list by its name or by its role in the workflow: `active`,
`in-progress`, `human-review`, `blocked`, `merging`, or `terminal`. With one connected board you can
leave out `--board`. With several, pass the board name, id, short link, or URL, or pass
`--workflow PATH` with the workflow of a connected board. Add `--json` for output that a script or
agent can read. The commands send the key and token only to the endpoint the credentials are bound
to, like every other command (see the `.env` note under [Trello Setup](#trello-setup)), so a
workflow with another `tracker.endpoint` fails before any request.

The helper works while board workers are stopped. From a trusted terminal, run
`symphony-trello card-helper start`, then `symphony-trello card-helper profile --agent-workspace PATH`.
Use the external agent's project directory as `PATH`; omitting the option selects the current directory. Merge the printed
TOML into the external agent's Codex configuration and select its printed `default_permissions`
profile before starting the agent. If the config directory is reached through a link, the TOML also sets its
real path in `shell_environment_policy.set`, because the agent may be unable to resolve the link. Generate the
profile again after changing the link. The generated profile denies reads of config, credentials and
runtime state, which includes worker logs and the private files of every helper. It permits writes to
that project and the selected helper's request queue, and keeps that helper's responses and installed
code read-only. Changing the agent's working directory does not grant additional writes. Start the agent
without Trello credentials or aliases in its environment. Keep its working directory outside the
installation, config and runtime directories. Regenerate the profile after changing credential
sources, upgrading the helper, or starting a helper for another manifest or config directory that
shares the runtime state. Until then, on Linux and macOS, the agent can read the requests and
responses of that new helper, but not its private files. Requests and responses live beneath a sibling of runtime state named
`<state-directory-name>-card-requests`; keep runtime state outside the installation and wrapper
folders, and those folders outside runtime state, so that their rules do not overlap. The selected project and the
shared request-storage directory must also be separate: neither may contain the other. Profile
generation rejects overlaps, including filesystem aliases. It also fails when a config, credential or
installation path that Symphony is set up to use goes through a link in the project that the
agent can replace; use the real path instead.
It does not search the project for other links. On Linux it also rejects a project whose `.git`, `.agents`, `.codex` or `.aws` is a link. An already-running parent
agent cannot be confined by a CLI command it launches.

`symphony-trello start` also starts the helper, after the board workers. If only the helper fails, the
workers keep running and `start` exits with status 3 and `setup_card_helper_start_failed`. Fix the reported
problem and run `symphony-trello card-helper start`. Any other failed `start` exits with status 2. `stop` stops board workers only;
`card-helper stop` stops card access. If setup used `--manifest`, set
`SYMPHONY_TRELLO_MANIFEST` to that path for subsequent lifecycle and card commands.

Updates stop and restart all initialized helpers for the installation, including custom manifests. If a
helper does not restart, the update still restarts the workers and then exits with status 3.
`card-helper start --all` and `card-helper stop --all` perform those lifecycle operations from a trusted
terminal. Uninstall stops helpers before removing installed code. `setup_card_helper_unavailable` means a trusted terminal must start
the helper. After `setup_card_helper_outcome_unknown`, inspect the board before retrying a write.
The helper never retries it automatically.

Writes follow the board's workflow, like the worker's Trello tools in
[Trello Write Controls](#trello-write-controls). The commands write only when
`trello_tools.enabled` and `trello_tools.allow_writes` are true. A card moves only to a list in the
move allowlist; on the recommended board that is `In Progress`, `Blocked`, `Human Review`, and
`Done`. A new card starts in a list from the move allowlist or in a list that is neither active nor
terminal, such as `Inbox`. `Ready for Codex` is in neither group, so the agent cannot queue work for
Codex unless you add that list to the allowlist. `In Progress` is an active list, so a card that the
agent moves or creates there gets picked up like any other active card. Comments need
`trello_tools.allow_comments`. Archiving needs no extra setting: Trello keeps archived cards, and you
can restore them from **Archived items** in the board menu. `card archive` asks for the card title in
`--confirm-title` and refuses a title that differs from the card's, so a typo or a wrong card id
cannot archive the wrong card. The command cannot tell whether you saw the card: an agent can read
the title with `card show` and pass it. The installed skill tells Codex to confirm the exact title
with you first, and that rule is the only check that you agreed. `card list` and `card show` only
read and work with any `trello_tools` settings. A command that fails prints `setup_failed code=... message=...`
and exits with status 2.

These failure codes have a fix on your side:

- `setup_worker_board_not_found`: the selector does not identify a connected board. From a trusted
  terminal, run `symphony-trello start --workflow PATH` to connect it, or select an existing board.
- `setup_credentials_endpoint_mismatch`: the workflow's `tracker.endpoint` is not the endpoint the
  board's credentials are bound to. From a trusted terminal, set `TRELLO_API_ENDPOINT` in the credential source to the intended
  endpoint, or restore the workflow endpoint.
- `setup_workflow_board_mismatch`: the workflow's `tracker.board_id` names another board than
  the connected one. Fix the setting, or connect the board again.
- `setup_worker_missing_trello_credentials`, `setup_worker_missing_api_key`,
  `setup_worker_missing_api_token`, or `trello_auth_failed`: the board's Trello key or token is
  missing or rejected. Inspect the credential source from a trusted terminal.
- `trello_tools_disabled`, `trello_writes_disabled`, `trello_comments_disabled`,
  `trello_move_not_allowed`, `trello_move_allowlist_required`, or `trello_create_list_not_allowed`:
  a `trello_tools` setting refused the write. The error code identifies the rule. Inspect the
  managed workflow from a trusted terminal.

The installer puts a Codex skill named `symphony-trello-board-cards` into
`~/.codex/skills`, or into `$CODEX_HOME/skills` when you set `CODEX_HOME`, so Codex knows these
commands. The skill tells Codex to start with `card list`, to ask for `--board` when selection is ambiguous, to add `--json` when it reads the output, never to read the credential
files, to ask you which list to use when the request names none that fits, and to ask you before it
archives a card. If that
directory already holds a skill with the same name that the installer did not create, the installer
leaves it alone. The uninstaller removes only the copy the installer made. The skill is not copied
into card workspaces: a Codex run that works on a card uses its own Trello tools.

## Installer Reference

The installer downloads the latest GitHub Release archive and checks its SHA3-256 checksum. When
GitHub CLI is installed, it also checks the release signature. Then it unpacks the archive into the
local app directory. It installs or updates Symphony for Trello, then runs guided
setup and starts the managed local worker unless you pass `--no-onboard`. Updates also run the
[generated workflow check](#migrate-generated-workflows) before setup or worker restart.

For Windows, WSL2 is the recommended setup path. Run the Linux installer inside WSL2, keep Codex CLI
and Git on the WSL2 `PATH`, and use Linux paths for allowed local files and folders. Native Windows
PowerShell is implemented as best effort.

Supported local platforms:

| Platform | Status |
| --- | --- |
| macOS arm64/amd64 | Supported |
| Linux arm64/amd64 | Supported |
| WSL2 on Windows | Supported through the Linux installer |
| Windows amd64 PowerShell | Best effort |
| Windows arm64 PowerShell | Best effort |

Native Windows PowerShell:

```powershell
powershell -c "irm https://symphony-trello.fmartin.ch/install.ps1 | iex"
```

The installer checks a Java 25+ JDK, Codex CLI auth, Trello credentials, and optional GitHub CLI
auth. It checks Git only when you install from a source checkout. When a required local tool is
missing, the installer offers a concrete install command before it continues.

On immutable Linux systems that use `transactional-update`, such as openSUSE MicroOS, Leap Micro,
Aeon, or Kalpa, package installs only become active after a reboot. If Git, Java, or Node.js/npm is
missing, the installer combines the missing OS packages into one `transactional-update` command,
stops, and tells you to reboot and rerun the installer.

GitHub is not required unless you want Symphony to create and merge GitHub pull requests. If GitHub is
not configured, setup creates a Trello board without the GitHub-specific `Merging` list and writes a
non-GitHub starter workflow. If you enable GitHub while importing an existing board, setup creates
the missing `Merging` list when needed.

With WSL2, browser login may open in Windows; if that is awkward, choose device login when setup asks
whether the machine can open a browser. The managed `start`, `stop`, `status`, and `logs` commands
are the public lifecycle controls for connected boards. `status` reports whether each selected
workflow is currently responding as the expected local Symphony worker; use `logs` when a worker is
not responding. It does not inspect autostart configuration or say whether a worker will start after
login or reboot. Installer-managed autostart remains supported and can be investigated through setup
checks, installer output, logs, or native platform tools when needed. On Linux hosts with user systemd, the
installer registers a user service that runs `symphony-trello start --all` for connected boards on
login or reboot when user lingering can be enabled. On macOS it registers a per-user LaunchAgent. On
Windows it creates a per-user Scheduled Task, falling back to a Startup-folder command if task
creation is denied. If the host does not support managed autostart, run
`symphony-trello start --all` after a system restart or login.

The installer first prints one plan: whether this run installs or updates, the release version or
Git repository and ref, and the app, config, workspace, state/log, and command paths. It then works
through numbered phases such as `[1/4] Checking prerequisites`, `[2/4] Installing Symphony`,
`[3/4] Running setup`, and `[4/4] Starting managed workers`, with one `OK` line per finished step.
Routine commands run without being echoed. Commands that need your approval are shown before they
run. If a step fails, the installer prints the error, the phase it stopped in, and what to do next.
`--dry-run` prints the same phases with `WOULD` lines and changes nothing. With `--no-onboard`, the
run ends with `Symphony for Trello installed.` or `Symphony for Trello updated.` and the next command
to run.

An update downloads and verifies the new version, or builds it, while your boards keep running. Only
then does it stop them, replace the app, and start the boards that were running before. Boards you
had stopped stay stopped; guided setup starts every connected board only if none was running. If the
update fails before the app is replaced, the installer starts the previous version again. If it
fails later or is interrupted, rerun the installer: it remembers which boards to start in
`update-restart-workflows.txt` in the config directory. The error output also lists the command that
starts each of them. An update also stops the card helper and starts it again. Only one installer
can update an app at a time. If another program puts a directory where the app belongs, the
installer leaves it alone, stops, and names the directory to move away. An update replaces the whole
app directory that the installer created, so keep your own files elsewhere.

The installer prints its final good-to-go handoff only after worker startup, autostart setup,
lingering notes, and any direct-start fallback have finished successfully. The handoff names each
connected Trello board with its normalized workflow path and ends with useful checks:
`symphony-trello status` plus one shell-quoted `symphony-trello logs --workflow PATH` command for
each connected workflow. Before those checks, it names `symphony-trello tutorial`, which starts the
[guided tutorial](#guided-tutorial). If setup or managed worker startup fails, the installer exits
without printing that completion block.

After that handoff, an interactive installer asks whether you want to try the guided tutorial.
The default is No. Tutorial failure or Ctrl+C leaves the completed installation and autostart
configuration intact. Dry-run, `--no-onboard` and non-interactive runs do not ask.

Setup saves Trello credentials that you type or pass directly. If credentials already come from real
environment variables or an existing `.env` file, setup uses them without copying them into another
file for setup. For managed autostart, the installer writes a private autostart environment snapshot
with Symphony/Trello/Codex/GitHub/OpenAI/Anthropic/Quarkus-prefixed variables from the installer
session, then removes that snapshot during uninstall. Windows also preserves `PATH` and `JAVA_HOME`
so scheduled tasks use the validated toolchain. Install and update start workers directly before
returning; the scheduled task starts them at future logins. Rerun the installer after changing
toolchain locations. A Windows update refuses migration when another configuration has a live worker
sharing the application and legacy state directory. Stop that worker through its own configuration,
then retry the update.

On normal Linux, macOS, and WSL2 installs, Symphony uses XDG-style user-local paths by default:
config in `$HOME/.config/symphony-trello`, app and workspaces in
`$HOME/.local/share/symphony-trello`, state and logs in `$HOME/.local/state/symphony-trello`, and
cache/dependency data in `$HOME/.cache/symphony-trello`.

On openSUSE MicroOS-like hosts, and on other Linux hosts with the same storage topology, the POSIX
installer checks whether `$HOME` is on a small root-backed filesystem while `/var` is the larger
mutable filesystem. If so, it stores Symphony's app, config, workspaces, state, and cache under
`/var/lib/symphony-trello/users/<user>/` and keeps the command shim in `$HOME/.local/bin`. If
`$HOME` already resolves into `/var`, for example through a symlinked or bind-mounted home, the
installer keeps the normal logical XDG paths under `$HOME`. Explicit path overrides such as
`SYMPHONY_HOME`, `SYMPHONY_TRELLO_CONFIG_DIR`, `SYMPHONY_TRELLO_WORKSPACE_ROOT`,
`SYMPHONY_TRELLO_STATE_HOME`, `--prefix`, and `--bin-dir` still win.

For a direct advanced setup, `symphony-trello setup-local --state-home PATH` selects the directory
that stores managed worker PID files and logs. Installer-managed setup supplies this option from the
chosen install layout, so normal users do not need to set it or remember it for later commands.
A direct command override does not change the installed default. Repeat `--state-home PATH` for
later lifecycle commands that use that custom root, or select the state home during installation.

Updates temporarily recognize managed workers whose PID files were written to the former
config-sibling `state` directory. The updater stops those workers and restarts them in the configured
state home; existing log files remain where they were as history. This migration is tracked in
[issue #678](https://github.com/martin-francois/symphony-trello/issues/678) and will be reconsidered
by August 30, 2027, or at the next breaking release, whichever comes first.

The installer writes an install context in the selected config and state directories, plus stable
default context locations under `$HOME`, so future updates and uninstall can find the selected paths
without the original flags. Durable data is config and state/logs. Large generated data is app
files, workspaces, and cache/dependency stores.

An update that introduces usage reporting (see [Safety Posture](#safety-posture)) shows the notice on
the next setup run and in the first worker log; `symphony-trello telemetry disable` turns it off.

The installer writes the command to `$HOME/.local/bin/symphony-trello` on macOS, Linux, and WSL2, or
`$HOME\.local\bin\symphony-trello.ps1` on native Windows PowerShell. If that directory is not on
`PATH`, the installer updates the shell profile or current user PATH when it can. Pass
`--no-update-path` if you want to manage `PATH` yourself. Open a new terminal after PATH setup. If
`symphony-trello` is still not found, add the printed directory to `PATH` manually.

Pass `--version 0.x.y` to install a specific release. Pass `--from-source --repo URL --ref REF` only
when you are developing or testing from a Git checkout instead of the published release archive.

During setup, you can keep the default Codex workspace access or allow extra local files/folders.
Extra paths are opt-in because Trello cards should not make Codex read or edit unrelated files by
accident. You can also opt into `danger-full-access`, but setup asks for confirmation because that
disables Codex's command/filesystem sandbox for that workflow.

To inspect the installer first:

```bash
curl -fsSL https://symphony-trello.fmartin.ch/install.sh -o install.sh
less install.sh
bash install.sh
```

```powershell
irm https://symphony-trello.fmartin.ch/install.ps1 -OutFile install.ps1
notepad install.ps1
powershell -ExecutionPolicy Bypass -File .\install.ps1
```

Pass installer flags like this:

```bash
curl -fsSL https://symphony-trello.fmartin.ch/install.sh | bash -s -- --dry-run
```

```powershell
powershell -c "& ([scriptblock]::Create((irm https://symphony-trello.fmartin.ch/install.ps1))) --dry-run --no-onboard"
```

The installer and uninstaller color headings and status words such as `OK`, `NOTE`, and `RUN` when
they write to a terminal. Redirected output, CI logs, and `TERM=dumb` terminals get plain text. Set
`NO_COLOR=1` or `CLICOLOR=0` to turn color off, or `CLICOLOR_FORCE=1` to keep it when you pipe the
output, for example `curl -fsSL https://symphony-trello.fmartin.ch/install.sh | NO_COLOR=1 bash`.

Useful commands after install:

```bash
symphony-trello tutorial
symphony-trello setup-local check
symphony-trello setup-local repair-port --board "My Board Name"
symphony-trello status --board "My Board Name"
symphony-trello logs --board "My Board Name"
symphony-trello diagnostics --board "My Board Name" --output diagnostics.txt
symphony-trello diagnostics --workflow WORKFLOW.md --output diagnostics.txt
symphony-trello diagnostics --show-private-context
symphony-trello migrate-workflows --dry-run
symphony-trello stop --board "My Board Name"
```

Use `setup-local repair-port --board "My Board Name"` when `setup-local check` reports that a board's
local HTTP port is already used by another process, or after intentionally changing `server.port` as
described in [Find And Edit Workflow Files](#find-and-edit-workflow-files).

Uninstall removes the installer-managed command and app checkout by default. On Linux and macOS,
`uninstall.sh` also removes the `PATH` block that the installer added to your shell profiles. On
Windows, the user `PATH` entry stays. Uninstall preserves local `.env` files, workflows,
connected-board metadata, workspaces, logs/state, Codex auth, GitHub auth, and Trello boards.

```bash
curl -fsSL https://symphony-trello.fmartin.ch/uninstall.sh | bash
```

```powershell
powershell -c "irm https://symphony-trello.fmartin.ch/uninstall.ps1 | iex"
```

To inspect uninstall first or pass cleanup scopes:

```bash
curl -fsSL https://symphony-trello.fmartin.ch/uninstall.sh -o uninstall.sh
less uninstall.sh
bash uninstall.sh --dry-run
bash uninstall.sh --remove-config --remove-workspaces --remove-state
bash uninstall.sh --yes --yes-local-data --remove-all-local-data
```

`--yes` only skips the prompt for installer-managed app files. Add `--yes-local-data` only when you
also want unattended deletion of local `.env` files, workflows, workspaces, state, and logs.

### Migrate generated workflows

New Symphony for Trello versions can change the generated workflow prompt, the text after the
closing `---` line of a workflow file. Run `symphony-trello migrate-workflows` after an update
to check your connected workflows and bring their prompt up to date. It never changes the YAML metadata
at the top of the file, and it never recreates your Trello board.

Setup remembers which version generated each workflow prompt in `generated-workflows.json`, next
to the connected-board manifest in the config directory. The check compares each workflow with
that recorded text and shows one result per workflow before it changes anything:

| Result | Meaning | What happens |
| --- | --- | --- |
| `OK` | The new version generates the same prompt. | Nothing. |
| `CURRENT` | The workflow already contains the new prompt. | Nothing. |
| `MIGRATE` | The workflow has the old prompt unchanged, maybe with your own text before or after it. | Symphony asks before replacing the old prompt. Your own text stays exactly as it is. |
| `MANUAL` | The old prompt was edited inside, appears twice, is unknown, or the file cannot be read safely. | Symphony writes the new prompt to a preview file and explains how to merge it. |
| `REJECTED` | The workflow comes from a newer major version. | Nothing; reinstall that major version. |

Symphony asks once for all `MIGRATE` workflows (`all`, `each`, or `none`) or once for a single
workflow. If you kept your own text before or after the prompt, it warns you first: that text can
conflict with the new prompt, so read it again after the update.

Before it replaces a prompt, Symphony copies the workflow to
`WORKFLOW.<name>.md.backup-<UTC time>` in the same folder and keeps the file permissions. It checks
the new file before and after the replacement and restores the backup if a check fails. To undo a
migration, copy the backup over the workflow. If the new version causes problems, also reinstall the
previous version with `--version`. The new prompt uses the line endings (LF or CRLF) of the text
after the closing `---` line. If that text mixes both, the new prompt is written with LF.

For a `MANUAL` result, Symphony writes the new prompt to `WORKFLOW.<name>.md.symphony-<version>-body.txt`.
Keep everything up to and including the closing `---` line, compare the text after it with the
preview, and copy over the parts you want. Then record that you migrated it, so later updates
compare against the new prompt:

```bash
symphony-trello migrate-workflows --workflow /path/to/WORKFLOW.my-board.md --mark-migrated
```

If you keep the workflow outside the config directory, Symphony runs its own copy. Apply your changes
before you record them, otherwise `--mark-migrated` stops with `setup_workflow_not_applied`:

```bash
symphony-trello start --workflow /path/to/project/WORKFLOW.md
symphony-trello migrate-workflows --workflow /path/to/project/WORKFLOW.md --mark-migrated
```

Workflows created before this check existed have no recorded prompt. Symphony recognizes them only
when they already contain the current prompt; otherwise they show `MANUAL`.

You can run the check yourself at any time:

```bash
symphony-trello migrate-workflows --dry-run
symphony-trello migrate-workflows
symphony-trello migrate-workflows --board "My Board Name"
```

`migrate-workflows --dry-run` shows classifications and planned changes without writing files.
The installer's own `--dry-run` only says that this check would run after an update; it does not
classify workflows before the target version is installed. Updates with `--no-onboard` pass
`--non-interactive` to the command.
Without a terminal, or with `--non-interactive`, the command only reports, leaves every workflow
unchanged, and writes no preview files. It still records `CURRENT`
workflows in `generated-workflows.json`, so later checks compare against the prompt they already
have.

Setup reserves every capitalization of `generated-workflows.json` for provenance, even on
case-sensitive Linux filesystems. It also rejects symbolic links to the reserved file, even
before the target exists, and existing hard-link aliases. If you used a name such as
`Generated-Workflows.json`, follow the recovery steps below and update `--manifest` to use
`connected-boards.json` or another distinct filename.

If an older setup used the reserved name, migration stops instead of adding provenance fields to
that connected-board file. To recover:

1. Stop the affected workers and back up the collided JSON file and its workflows before editing.
2. Copy the connected-board data into a separate manifest, normally `connected-boards.json`. Do not
   overwrite another manifest. If the collided file already has `formatVersion` or `workflows`, keep
   those fields in the backup and include only the `boards` object member in the recovered manifest.
3. Move the original collided file to a backup name outside `generated-workflows.json`. Keep the
   backup until the recovered setup and workflows have been verified.
4. Run `symphony-trello setup-local check --config-dir /path/to/config --manifest /path/to/config/connected-boards.json`
   against the recovered manifest. Read-only checks can also inspect the original reserved path.
5. Run `symphony-trello migrate-workflows --config-dir /path/to/config --workflow /path/to/WORKFLOW.my-board.md --dry-run`
   for each affected workflow. Review the result, then rerun without `--dry-run`. Current bodies get
   fresh provenance; follow the manual migration instructions above for other bodies.

Downgrading to an older release of the same major version runs the same check in reverse. Symphony
says that the workflow was made for a newer version. If you keep the newer prompt, it warns that the
prompt may mention features the older version does not support, which can cause unexpected
behavior. The command rejects a workflow or `--from-version` from a newer major version without changing any workflow.
Both installers reject a major-version downgrade before replacing the app. For source installs,
they read the root project version from the fetched ref's `pom.xml` and install that checked commit.
A missing or unresolved source project version stops the install before replacing the app.
Source updates also stop when tracked files have local changes. Commit those changes on a separate
branch, or save a patch and restore the files, before rerunning the installer.
Tracked files marked `assume-unchanged` or `skip-worktree` also block updates, even without edits,
because those flags hide changes from Git status. Sparse source checkouts are unsupported.
Back up local edits first. For each flagged path, clear the flags with
`git update-index --no-assume-unchanged -- path/to/file` and
`git update-index --no-skip-worktree -- path/to/file`. If sparse checkout is enabled, run
`git sparse-checkout disable`. Review `git diff` and `git diff --cached`, then save or restore the
changes before retrying. The installer never changes these index flags for you.
Updates also stop when the installed version cannot be read. Repair Java or restore the existing
app's runnable classes, confirm that its `--version` command reports a supported version, then
retry. The installer leaves workers and the app untouched when this preflight check fails.

Source updates reject untracked files, including ignored files, in `src/`, `.mvn/`,
`oss-fuzz/corpora/`, bundled `.codex/skills/*/SKILL.md`, root `.env` and `.env-*`, and
`config/application*.properties`. Move local additions outside the app checkout before updating.
Untracked links at `config`, `oss-fuzz`, `.codex`, `.codex/skills`, or a direct non-Tessl skill
directory also block the update. The installer never deletes them. Build output under `target/`,
the installer marker, Maven wrapper caches under `.mvn/wrapper/dists/`,
`.mvn/wrapper/maven-wrapper.jar`, and generated `tessl__*` or `tessl:*` skills remain allowed.
The check includes files inside nested Git repositories. On case-insensitive filesystems, it also
checks configuration aliases such as `.ENV`. Bundled skill names still follow Maven's case-sensitive
patterns: `SKILL.md` is an input, `skill.md` is not, and `TESSL__*` is not an exemption.
Selected inputs must have their exact recorded Git spelling. Restore that spelling before retrying
if a case-only rename was not recorded in Git. The build runs from the app directory, so
configuration in the caller's directory no longer changes it. A failed migration help check now
stops the update and shows the failure; only successful help that lacks the migration command
permits the unsupported version note and continuation.

Other untracked files can stay in the app checkout. The installer refuses the update, before it
stops workers, when the requested version tracks the same path as one of your untracked files, or
needs a file where you have a directory, or the other way around. It names the conflicting path
and leaves your files in place. Move or back up that path outside the app checkout and rerun the installer.
Git names one path per run, so a rerun can name another. Ignored files at a path that the requested
version tracks are not protected: the update replaces them, as `git checkout` does. With Git older
than 2.34, a file ignored only through `.git/info/exclude` or `core.excludesFile` can keep the
installer from checking for conflicts first. It then prints a note, and the checkout after the
worker stop reports any conflict.

### Verify Release Downloads

The release workflow signs every release asset, including the installer scripts and archives. The
signature is a GitHub artifact attestation signed through Sigstore with a short-lived certificate for
that workflow run, so there is no long-lived signing key. Each release publishes the signature bundle
as `symphony-trello-<version>.intoto.jsonl` next to `checksums.txt`. Releases before 1.2.0 are not
signed.

The installer always checks the archive's SHA3-256 hash against `checksums.txt`. That catches broken
or mismatched downloads. If GitHub CLI (`gh`) 2.65 or newer is installed, the installer also checks
the archive's signature, which proves that this repository's release workflow on `main` built it.
You do not need to log in to GitHub CLI for this check. Without GitHub CLI, the installer prints a
note and continues with the checksum check.

If the signature check fails, the installer stops before it unpacks the archive. When the `gh` lines
in the error say that it could not reach Sigstore, fix the network or proxy access and rerun the
installer. If you cannot allow access to Sigstore, run the installer in a shell where `gh` is not on
`PATH`. It then checks only the SHA3-256 checksum, as it does for users without GitHub CLI. When the
error is not about the network, do not install that download, and report it through
[private vulnerability reporting](https://github.com/martin-francois/symphony-trello/security/advisories/new).

To check a file yourself, for example the installer script before you run it, download it together
with the signature bundle of the same release and run `gh attestation verify`:

```bash
version=1.2.0
base="https://github.com/martin-francois/symphony-trello/releases/download/v$version"
curl -fsSLO "$base/install.sh" &&
curl -fsSLO "$base/symphony-trello-$version.intoto.jsonl" &&
gh attestation verify install.sh --bundle "symphony-trello-$version.intoto.jsonl" \
  --repo martin-francois/symphony-trello \
  --cert-identity https://github.com/martin-francois/symphony-trello/.github/workflows/release-please.yml@refs/heads/main &&
bash install.sh
```

```powershell
& {
  $ErrorActionPreference = "Stop"
  $version = "1.2.0"
  $base = "https://github.com/martin-francois/symphony-trello/releases/download/v$version"
  Invoke-WebRequest "$base/install.ps1" -OutFile install.ps1 -ErrorAction Stop
  Invoke-WebRequest "$base/symphony-trello-$version.intoto.jsonl" -OutFile "symphony-trello-$version.intoto.jsonl" -ErrorAction Stop
  gh attestation verify install.ps1 --bundle "symphony-trello-$version.intoto.jsonl" `
    --repo martin-francois/symphony-trello `
    --cert-identity https://github.com/martin-francois/symphony-trello/.github/workflows/release-please.yml@refs/heads/main
  if ($LASTEXITCODE -ne 0) { throw "Release signature verification failed. Do not run this installer." }
  powershell -ExecutionPolicy Bypass -File .\install.ps1
}
```

Replace `1.2.0` with the release you want. A versioned `install.sh` or `install.ps1` installs its own
release by default. The same command works for the archives and `checksums.txt`. With cosign 3 or
newer, check the same identity and the GitHub Actions certificate issuer:

```bash
cosign verify-blob-attestation --bundle "symphony-trello-$version.intoto.jsonl" \
  --type slsaprovenance1 \
  --certificate-identity https://github.com/martin-francois/symphony-trello/.github/workflows/release-please.yml@refs/heads/main \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com \
  install.sh
```

## Advanced Setup

Use this section only when the guided setup, `new-board`, or `import-board` commands do not fit how
you want to connect a board. Most first-time local installs can skip it.

### Option A: Reuse An Existing Board

Use this manual path when your team already has a Trello board for engineering work and you prefer to
write [`WORKFLOW.md`](#workflow-contract) yourself.

1. Pick the board Symphony should poll.
2. Choose one or two list names that mean "Codex may work on this now".
   A low-risk default is a single list named `Ready for Codex`.
3. Choose an optional in-progress list, such as `In Progress`, if you want Trello to show when
   Codex has picked up a card.
4. Choose terminal list names that mean "never run Codex for this card again".
   A common default is `Done`.
5. Choose a non-active list for blocked work, such as `Blocked`. If your board does not have one,
   use your review list so blocked cards still leave the active list.
6. Copy the board short link from the board URL.
   In `https://trello.com/b/SYNTH001/my-board`, the `board_id` value can be `SYNTH001`.
7. Create [`WORKFLOW.md`](#workflow-contract) and set `tracker.board_id`, `tracker.active_states`,
   `tracker.in_progress_state`, `tracker.terminal_states`, and the handoff list names to match
   your board.

For a hand-written workflow, start from [`WORKFLOW.example.md`](WORKFLOW.example.md) and adjust the
front matter to match your board. The setup commands generate the current full prompt body, so the
README shows only the key fields:

```yaml
tracker:
  board_id: SYNTH001
  active_states:
    - Ready for Codex
    - In Progress
  in_progress_state: In Progress
  terminal_states:
    - Done
workspace:
  root: ../workspaces
repository:
  default_url: https://github.com/OWNER/REPO.git
  default_path: null
```

Use `repository.default_url` when every card in this workflow belongs to the same Git repository.
Use `repository.default_path` when every card should use the same local repository checkout. When no
higher-priority source is present, the path is selected directly. One explicit, unambiguous compatible
Git remote found by read-only inspection supplies repository identity. When a remote selected from a
card or `repository.default_url` already supplies identity, the path is only a checkout candidate and
is reused only when its Git remote matches that identity.

Operationally, use the board like this:

1. Put new ideas wherever your team normally triages work.
2. Move a card to `Ready for Codex` only when the title and description are clear enough for an
   engineer to start.
3. Check that the card moves to `In Progress` after Codex picks it up.
4. Open Symphony at `http://127.0.0.1:18080/`; see [Operations](#operations) for the available
   status endpoints.
5. Review the card after Codex moves it to `Human Review` or `Blocked`.
6. Move the card out of active lists if you want to pause or prevent further retries.
7. Move the card to `Done` when the generated work has been reviewed and accepted.

### Option B: Create A New Beginner-Friendly Board

Use this manual path when you want a clean board designed for Symphony from the start but do not want
the setup command to create it for you.

Create a board named `Symphony Work Queue` and add these lists in this order:

1. `Inbox`
2. `Ready for Codex`
3. `In Progress`
4. `Blocked`
5. `Human Review`
6. `Merging`
7. `Done`

Recommended meaning:

- `Inbox`: rough tasks, ideas, or incomplete cards. Symphony ignores this list.
- `Ready for Codex`: cards that are ready to run. Symphony polls this list.
- `In Progress`: active Codex work. If an attempt fails and waits for a retry, Symphony moves the
  card back to the queue list when it can.
- `Blocked`: cards Codex could not safely finish. Symphony ignores this list.
- `Human Review`: work produced by Codex that needs human review. Symphony ignores this list.
- `Merging`: human-approved work that is ready for the merge flow.
- `Done`: finished cards. Symphony treats this as terminal.

For each task card, use a title that reads like a pull request title, then put the useful details in
the description:

```markdown
Goal:
- What should change?

Acceptance criteria:
- What must be true when this is done?

Verification:
- Which command or manual check should pass?

Notes:
- Links, constraints, or gotchas.
```

Codex treats card-written `Validation`, `Test Plan`, and `Testing` sections as required. For bugs or
behavior changes, include the current behavior you expect Codex to reproduce or capture before it
edits code. If a required check needs credentials, files, or tools that are not available to the
deployed service, Codex should move the card to `Blocked` instead of `Human Review`.

If a card already has a pull request or branch, put the PR URL or branch name in the description or a
Trello comment. Codex will use that link to sweep PR comments, inline review feedback, Codex review
comments, and checks before it moves the card to `Human Review`.

If the card implements a GitHub issue in the repository it changes, put the issue URL,
`owner/repository#123`, or a bare `#123` in the title, description, or a Trello comment. A bare
`#123` works only when Codex already knows the card's repository. With GitHub integration enabled,
Codex assigns that issue to the authenticated GitHub account before it starts, so others can see the
work is taken. When the assignment fails, for example because the account lacks permission, Codex
keeps working and notes the reason in the workpad, or in its final response when the Trello handoff
tools are disabled.

The setup commands normally write the current full `WORKFLOW.md` prompt for you. If you create the
board manually, copy [`WORKFLOW.example.md`](WORKFLOW.example.md), set `tracker.board_id`, and adjust
the list names to match the board.

If all cards on this board belong to one Git repository, also set `repository.default_url` in that
workflow file. See [One Workflow For One Repository](#one-workflow-for-one-repository).

Start with `max_concurrent_agents: 1`. If two cards are in an active list such as `Ready for Codex`,
that default makes Symphony run one card and leave the other waiting until a slot is free. Raising
the value to `2` lets two cards from the same configured board run at the same time; raising it to
`N` allows up to `N` simultaneous Codex sessions for that process. Raise it only after
one-card-at-a-time runs are routine and predictable.

Within the available slots, Symphony starts cards in a predictable order. Priority labels run first
when you use them. Otherwise, it follows the configured active-list order, then the order of cards
in the Trello list from top to bottom. If there is still a tie, older cards run first.

List routing for the recommended board:

- `Inbox`: rough ideas or incomplete tasks. Symphony ignores this list.
- `Ready for Codex`: queued work. Symphony dispatches from here and moves the card to
  `In Progress`.
- `In Progress`: work currently running in Codex. If an attempt is waiting for retry or no
  concurrency slot is available, Symphony moves the card back to the queue list when it can.
- `Blocked`: work that needs a human or environment fix. Symphony ignores it until a human moves it
  back to an active list.
- `Human Review`: work ready for a person. Symphony does not code from this list.
- `Merging`: human approval for merging. Codex can merge only from this list when it is configured
  as active.
- `Done`: terminal work. Symphony treats it as complete and removes matching workspaces during
  terminal cleanup.

Each running card keeps one Codex app-server session while it remains active. After a successful
turn, Symphony refreshes the Trello card. If the card is still in an active list and the worker has
not reached `agent.max_turns`, Symphony sends a short continuation prompt to the same Codex thread.
If the card moved to `Human Review`, `Blocked`, `Done`, or another non-active list, that worker
stops.

## Workflow Contract

Symphony reads `WORKFLOW.md` from the working directory unless `SYMPHONY_WORKFLOW_PATH` points to a
different file. Each running process uses one workflow file. For Trello, that workflow contains one
`tracker.board_id`, so one process polls one Trello board.

For multiple boards or projects, create one workflow per board and start one process per workflow.
Give each process its own workflow path and HTTP port. The setup commands write a stable
`server.port` for generated workflows and choose the next port automatically when other workflow
files in the same folder or other connected boards already use earlier ports. A stopped board keeps
its port, even while its workflow file is missing. If another local Symphony process is already
using the same resolved workflow file, startup takes a workflow-local operating-system lock and fails
before polling Trello. If that lock cannot be created, startup fails instead of using a weaker
process-local fallback.

### Find And Edit Workflow Files

By default, installer-managed `setup-local` writes each generated workflow in the active Symphony
config directory. Without `--workflow`, the file is named from the Trello board, for example
`WORKFLOW.my-board.md`. Unless `--force` is set, setup adds a number such as
`WORKFLOW.my-board-2.md` when that file already exists. It always adds a number when another
connected board uses that name, also with `--force`. Connecting a board again with `--force` rewrites
that board's own workflow file. `--workflow PATH` overrides generated naming; a relative path resolves
from the active config directory. `--force` permits overwriting the selected path.

The default workflow directory is:

- `$XDG_CONFIG_HOME/symphony-trello` when `XDG_CONFIG_HOME` is set on Linux, macOS, or WSL2;
  otherwise `$HOME/.config/symphony-trello`.
- `/var/lib/symphony-trello/users/<user>/config` when the installer selects the MicroOS-style
  `/var` layout.
- `$env:LOCALAPPDATA\SymphonyTrello\config` for a native Windows PowerShell install.
- A custom active directory selected by setup's `--config-dir`, `SYMPHONY_TRELLO_CONFIG_DIR`, an
  installer `SYMPHONY_HOME` or PowerShell `-SymphonyHome`, or a saved install context.

Do not guess the final file name from the Trello board name. Guided setup prints the full path on its
`Workflow written:` line, and the direct `new-board` and `import-board` commands print it on their
`Wrote workflow:` line. Run this command later to inspect the recorded workflow paths; it lists each
valid entry and warns about invalid ones:

```bash
symphony-trello setup-local check
```

`setup-local check` reads the selected connected-board manifest rather than scanning the config
directory for `WORKFLOW*.md`. Its output has a `Workflow:` row for each valid connected workflow and
warns about recorded paths that are missing or invalid. Add `--board "My Board Name"` to select one
board, or omit `--board` to check every manifest entry. Extra workflow files on disk are not
automatically treated as connected boards. If several connected boards have the same name, select
one with its Trello id or short link instead.

To also enumerate conventionally named workflow files that are disconnected, hand-created, or
orphaned, search the active config directory on disk. Replace the example path with the active
directory described above:

```bash
find "/path/to/active/config" \( -type f -o -type l \) -name 'WORKFLOW*.md' -print
```

In PowerShell:

```powershell
Get-ChildItem -LiteralPath 'C:\path\to\active\config' -Filter 'WORKFLOW*.md' -File -Recurse |
  Select-Object -ExpandProperty FullName
```

This filesystem list does not say which files have connected managed workers. Compare it with the
unfiltered `setup-local check` output. A custom `--workflow` path outside the active config directory,
or a nonconventional file name, is not found by this search; use the exact path printed by setup. The
selected manifest records that path while the board is connected.

Each connected Trello board records one workflow path and one local HTTP status port. The workflow
selects one `tracker.board_id`; when the board is started, one managed Symphony worker process loads
that file and listens on its port. Connecting another Trello board creates another workflow and
worker configuration with its own port. Raising
`agent.max_concurrent_agents` can start several Codex sessions inside that worker; it does not change
the one-workflow-per-board mapping.

Open the exact path printed by `setup-local check` in a text editor and save changes to the same
file. No reload command is needed for that file. If you keep the workflow elsewhere and imported it
with `start --workflow PATH`, the worker uses a managed copy, so run that command again after you
edit your own file. When available, a filesystem watcher requests a refresh when
the file changes, and every scheduler tick also checks the file in case a watch event was missed or
watching is unavailable. The fallback delay is the current workflow's `polling.interval_ms`;
generated workflows set it to 5000 ms.

<!--
Keep this paragraph aligned with SPEC.md section 6.2 and `RunningEntry.launchConfig`. In-flight
tracker reconciliation and stall handling use launch-time configuration, not later reloads.
-->
A valid reload affects later scheduler decisions and newly started Codex work. It does not rewrite or
restart an in-flight Codex session. Each running session continues to use the effective workflow
configuration captured when it started for tracker reconciliation and stall handling. Normal
reconciliation can still cancel it if the Trello card becomes ineligible under that launch-time
configuration or if its launch-time stall timeout expires. If the edited file is invalid, Symphony
logs `outcome=reload_failed` and continues with the last valid workflow. Fix and save the same file
to try the reload again.

`server.port` is restart-bound: editing it does not move the HTTP listener of a running worker and
can leave the connected-board manifest with the old port. To choose a specific available port, stop
the managed worker, edit `server.port`, start the board, then run `repair-port` to copy the healthy
workflow port into the manifest:

```bash
symphony-trello stop --board "My Board Name"
# Edit server.port in the workflow file.
symphony-trello start --board "My Board Name"
symphony-trello setup-local repair-port --board "My Board Name"
symphony-trello setup-local check --board "My Board Name"
```

When `setup-local check` reports a port conflict, run `repair-port` without editing the workflow. It
selects an available port, updates both the workflow and connected-board metadata, and restarts a
running managed worker.

When setup changes a setting in an existing workflow file, it keeps your comments and all other
lines as they are.

If `SYMPHONY_HTTP_PORT` or `QUARKUS_HTTP_PORT` is set in the board environment or service
environment, that value takes precedence over `server.port`, and `repair-port` refuses to run while
the override is defined. Remove it before using `repair-port`. To keep managing the port through the
override instead, change the override and restart the worker without running `repair-port`.

[`WORKFLOW.example.md`](WORKFLOW.example.md) contains a complete starter. YAML front matter
configures runtime behavior. The Markdown body becomes the prompt template for the card.

The front matter may use YAML anchors and aliases (`&name` and `*name`) to repeat a value. The
loader rejects merge keys (`<<: *name`) and a key that appears twice in the same map, and names the
key in the error; write the merged keys out instead. Empty front matter, or front matter with only
comments, means no settings. `SPEC.md` section 5.2 lists the exact rules.

When upgrading to the Quarkus 4 build, use ordinary newlines between YAML entries. The new
reader treats Unicode next-line (U+0085), line (U+2028) and paragraph (U+2029) separators as text.
Write an empty mapping key explicitly as `""`. Give anchors a value and quote a literal dash in a
flow sequence, for example `["-"]`. Settings such as `enabled: yes` and `timeout_ms: 1_000` keep their previous types.

Remove a standalone YAML directive such as `%YAML 1.2` if no document follows it. The previous
reader treated directives alone as an empty map. A directive followed by `--- # settings` and a
mapping still works.

Front matter must contain a single YAML document. An inner `--- # comment` starts another document;
older releases silently ignored its settings. Remove inner document markers and combine those
settings into one map before upgrading. A final `...` is allowed when only whitespace or comments
follow it. Text inside an indented scalar block remains ordinary text.

Minimum example:

```markdown
---
tracker:
  kind: trello
  api_key: $TRELLO_API_KEY
  api_token: $TRELLO_API_TOKEN
  board_id: your-board-id-or-shortlink
  active_states: [Todo, In Progress]
  in_progress_state: In Progress
  terminal_states: [Done, Archived, ArchivedList, ArchivedBoard, Deleted]
workspace:
  root: ../workspaces
server:
  port: 18080
polling:
  interval_ms: 5000
codex:
  command: codex app-server
  model: gpt-5.5
  reasoning_effort: medium
---
\# Task

Work on Trello card {{ card.identifier }}: {{ card.title }}.
```

Unknown template variables fail the affected attempt, then the orchestrator applies normal retry
behavior. This is intentional; typo-tolerant prompts hide broken automation.

## Advanced Configuration

### Dispatch Controls

Use dispatch controls when a board has more than one kind of card, when your machine cannot run many
Codex sessions at once, or when some cards need an explicit readiness signal.

`tracker.active_states` names the Trello lists Symphony may dispatch from. Generated GitHub workflows
use `Ready for Codex`, `In Progress`, and `Merging`. Generated non-GitHub workflows use
`Ready for Codex` and `In Progress`. Keep draft ideas, human review, blocked work, and completed
work out of active lists.

`tracker.active_list_ids` is the ID-based version of `tracker.active_states`. Use it when list names
are duplicated or likely to be renamed. When it is set, open Trello cards are matched by list ID
instead of list name.

`tracker.in_progress_state` is the visible pickup list. When it is configured, Symphony moves a card
there after it decides to run the card and before Codex starts. If the card is waiting for retry or a
concurrency slot, Symphony moves it back to the queue list when it can so `In Progress` represents
work that is actually running. If multiple open lists match the pickup name, configure exactly one of
those list IDs in `tracker.active_list_ids` or rename the duplicates. Otherwise a card that has to
move there does not start, and Symphony reports the ambiguous pickup name. Closed lists with the same
name do not count.

`tracker.blocker_enforced_states` names active Trello lists where dependency blockers prevent
dispatch. The default covers `Todo` and `Ready for Codex`. Leave review, blocked, and terminal lists
out of this setting because Symphony does not dispatch from those lists.

`tracker.blocked_state` is the Trello list the generated prompt tells Codex to use when it cannot
safely finish. Symphony does not dispatch from this list. Use a separate blocked list so unresolved
work is visible and does not keep getting picked up.

`tracker.terminal_states` names Trello lists or special states that mean the card is done for this
workflow. Generated workflows use `Done`, `Archived`, `ArchivedList`, `ArchivedBoard`, and
`Deleted`.

`tracker.terminal_list_ids` is the ID-based version of `tracker.terminal_states` for open cards in
Trello lists. Use it when terminal list names are duplicated or likely to be renamed. Special states
such as `Archived`, `ArchivedList`, `ArchivedBoard`, and `Deleted` still come from
`tracker.terminal_states`.

`tracker.required_labels` is an optional dispatch gate. A card must have every configured Trello
label before Symphony dispatches it. The default is an empty list, so labels are not required.
Configured labels and Trello card labels are matched after trimming surrounding whitespace and
ignoring case. Multiple configured labels are all required. A blank configured label matches no card,
so it blocks every card until the workflow is fixed.

Example:

```yaml
tracker:
  required_labels:
    - Ready for automation
    - backend
```

If a running or retrying card no longer has every required label, Symphony releases or requeues it
instead of continuing to dispatch it.

`tracker.priority_labels` lets selected labels run before other cards in the same active list. Lower
numbers run first. The default recognizes `p1` through `p4` and
`priority: critical`, `priority: high`, `priority: medium`, and `priority: low`.

Example:

```yaml
tracker:
  priority_labels:
    p1: 1
    p2: 2
    customer escalation: 1
```

`agent.max_concurrent_agents` controls how many cards from one workflow are processed concurrently.
Generated workflows use `1`. Guided setup asks for this value and keeps the current value when you
press Enter. Raise it only when the machine can run that many Codex sessions and their build/test
commands in parallel. If cards depend on other cards, use prerequisite checklist items before moving
the dependent cards into an active Trello list.

`agent.max_turns` limits how many Codex turns one worker session may take before Symphony stops that
session and schedules normal continuation handling. Increase it only when long cards need more
Codex turns and the extra runtime is acceptable.

`agent.max_concurrent_agents_by_state` can put a narrower per-list cap on an active state. Use it
when one active list, such as `Merging`, should run with lower concurrency than normal coding work.

`agent.max_retry_backoff_ms` caps the exponential retry delay after worker failures, timeouts, or
stalls. Generated workflows keep the default five-minute cap. Lower it only when quick retries are
more important than reducing load; raise it when repeated failures are noisy or expensive. It is
also the fallback duration for a structured Codex usage limit that has no valid future reset time;
non-positive values use a one-second safety floor for that pause.

### Allowed Host Paths And Sandbox

Each Trello card runs in its own workspace. By default, Codex can write there and cannot freely edit
unrelated host files. Keep that default until a card needs another local file or folder.

During guided setup, you can add allowed host paths. In `WORKFLOW.md`, those become
`codex.additional_writable_roots`. Relative paths retain the source workflow directory for imported
workflows. The runtime adds these roots to its protected named permission profile unless the
workflow explicitly uses `dangerFullAccess`. Generated workflows use `workspaceWrite` so Codex can write inside each card's
workspace, and they set `networkAccess: true` so selected repository URLs can be cloned while
keeping the filesystem sandbox enabled.

`--add-path <checkout>` gives Codex filesystem access to that checkout as an additional writable
root. It may be enough for source-file edits, but it does not by itself guarantee that direct work in
a Git checkout can create commits. Direct commits also need writable Git metadata for that checkout.
If you need direct checkout commits, use a deployment policy that grants both the checkout files and
Git metadata, or let Codex clone into the per-card workspace and commit there.

Example:

```yaml
codex:
  additional_writable_roots:
    - ../shared-library
    - /opt/symphony-fixtures
```

Use `danger-full-access` only for a trusted board and machine. It disables Codex's command and
filesystem sandbox for that workflow, so Trello cards can ask Codex to read or edit much more than
the card workspace.

### Workspace Hooks

Workspace hooks let operators prepare or clean up the per-card workspace with shell snippets in
`WORKFLOW.md`.

- `hooks.after_create`: runs once after Symphony creates a new card workspace. Use it to clone a
  repository, install project-local files, or prepare a checkout.
- `hooks.before_run`: runs before each Codex attempt. Use it for lightweight sync or validation that
  must happen before Codex starts.
- `hooks.after_run`: runs after each Codex attempt. Use it for best-effort cleanup or log capture.
- `hooks.before_remove`: runs before Symphony removes a workspace for terminal cleanup or after a
  failed `after_create`, so it can meet a partly prepared workspace.
- `hooks.timeout_ms`: limits each hook run.

`after_create` and `before_run` failures abort the current attempt. `after_run` and `before_remove`
failures are logged and cleanup continues where possible.

If `after_create` fails or times out and hook shutdown is confirmed, Symphony removes only the
workspace it just created so the retry runs setup again. As before every removal, it runs
`before_remove` first. A successful setup still runs once per workspace. If rollback cannot finish,
Symphony refuses to reuse that incomplete workspace while the service is running. If Symphony
itself stops during setup, the incomplete directory may remain and be mistaken for a previously
prepared workspace on restart. Confirm all hook processes have exited, then inspect and remove
the incomplete workspace before restarting or resuming the card. Unconfirmed shutdown retains
the workspace and its claim; do not remove it until process exit is confirmed.

Example:

```yaml
hooks:
  after_create: |
    git clone https://github.com/example/project.git .
  before_run: |
    git status --short
  timeout_ms: 60000
```

### Polling Interval

Generated workflows poll Trello every 5 seconds:

```yaml
polling:
  interval_ms: 5000
```

Increase `polling.interval_ms` in [`WORKFLOW.md`](#workflow-contract) if Trello rate-limit warnings
repeat in the logs. Deployments above roughly 5-10 boards sharing the same Trello token should
consider a higher value, such as `10000` or `30000`.

To check for rate limits, search the service logs for `Trello rate limit reached`. Occasional
warnings can happen during bursts; repeated warnings mean the interval is too aggressive for the
current board count and token.

`polling.interval_ms` is the shortest wait between polls. When Trello answers with a rate limit, the
worker polls less often on its own, up to every 30 seconds, and returns to `polling.interval_ms`
after a few quiet minutes. Polls also get up to 10 percent random jitter on top, so boards sharing a
token do not poll at the same moment. At the 30-second limit, a wait can reach 33 seconds. The
status page and `/api/v1/state` show the configured and the current interval; see
[Trello rate limits](docs/operations.md#trello-rate-limits).

### Codex Command

A generated Codex section can look like this when Terra is available:

```yaml
codex:
  command: codex app-server
  model: gpt-5.6-terra
```

When the selected catalog entry has a non-blank reasoning recommendation, setup also writes
`reasoning_effort` with that exact value. It omits the field when the selected entry has no
recommendation.

Symphony runs `codex.command` with `bash -c` from the card workspace. It is not a login shell:
Symphony removes credential variables from the Codex environment, and a login shell would source
profile files that could export them again. Any command is acceptable if it starts a Codex
app-server on stdio for the same OS user that runs Symphony. Examples include an absolute path such
as `/opt/codex/bin/codex app-server` or a small wrapper script that sets up the environment before
starting `codex app-server`. The installed launcher puts the Symphony command directory and the
managed Codex install on `PATH`, so a plain `codex app-server` resolves without profile files.

Generated workflows also make model selection explicit. During setup, Symphony calls the installed
Codex CLI's `model/list` method for the available models, each model's recommended reasoning effort,
and its advertised `supportedReasoningEfforts`. For a new workflow without a model override, setup
first prefers an exact visible `gpt-5.6-terra` entry. If Terra is absent or hidden, it uses the first
visible model marked `isDefault`; if no visible model is marked as the default, it uses the first
visible usable model in catalog order. `gpt-5.6-sol` has no special fallback rule. It can be selected
explicitly, preserved from an existing workflow, or selected through the same generic catalog rules
as any other model. Explicit setup choices and existing workflow values still take precedence over
this new-workflow recommendation.

Guided setup shows the visible models from that list as numbered choices, in the order Codex returns
them, followed by an `Other model ID` choice:

```text
Codex model
Models listed by the installed Codex CLI:
  1. gpt-6.1-sol
  2. gpt-5.6-terra (recommended)
  3. gpt-daybreak-blue-latest - Daybreak Blue
  4. Other model ID
Press Enter to keep 2, type another number, or type a model ID.
Model [2]:
```

Press Enter to keep the preselected model, type a number to pick another one, or type any model ID
at the same prompt. `Other model ID` asks for the ID on the next line, so a model that the installed
Codex CLI does not list, such as a newly released one, never blocks setup. When you regenerate a
workflow, setup preselects the model already in it and marks it `current`; a workflow model that
Codex does not list gets its own choice. Picking a different model switches the reasoning-effort
recommendation to that model's catalog entry. If the model list has no visible models, setup shows
the plain `Model [...]:` prompt instead, which also accepts any model ID. If the installed Codex CLI
is missing or cannot answer `model/list`, setup follows the unsupported-discovery rules below and
shows that plain prompt only when you pass `--codex-reasoning-effort`.

Guided setup prints the exact ordered efforts and descriptions advertised for the selected model;
for example, `xhigh`, `max`, and `ultra` appear when that catalog entry supports them. It marks the
model's advertised default and the effective current setup or workflow value. These markers are
derived from the model default and current selection; they are not a fixed property of an effort
name. Press Enter to keep the current value, or type another advertised value. An explicit
`--codex-reasoning-effort` takes precedence, followed by an existing workflow value and then the
exact selected model's recommendation. If supported discovery returns a usable catalog but the
selected model is absent or has no `defaultReasoningEffort`, and neither an explicit effort nor an
existing workflow effort has higher precedence, guided setup shows `Reasoning effort:` without a
bracketed recommendation. Press Enter in that case to leave `reasoning_effort` unset.
Non-interactive setup also omits the field instead of reusing another model's recommendation. A
workflow that already omits `reasoning_effort` keeps that omission during forced regeneration unless
you explicitly change the model or effort. A newly selected effort outside a non-empty advertised
list is rejected with the accepted values.
Symphony does not maintain a separate fixed effort list or display-name table. If the selected model
does not advertise an effort list, guided setup says so and setup permits a non-blank pass-through
value for compatibility with custom or older catalogs. Discovery retains hidden catalog entries so
an explicitly selected or preserved model still gets its own choices, but setup never chooses a
hidden model as the guided default.
To preserve its no-write guarantee, `setup-local --dry-run` does not launch Codex solely to discover
the model catalog. It still validates input that is available without discovery; a real setup run
performs model-specific effort validation before changing Trello or writing workflow files.
For a new workflow without an explicit or preserved model, supported discovery that returns an empty
catalog or no visible usable model id writes the deterministic compatibility fallback `gpt-5.5`. It
also writes `medium` when no explicit or preserved effort takes precedence; an explicit effort
replaces `medium` without replacing the fallback model. This supported-empty or unusable catalog
fallback is separate from a miss for an explicit or preserved model: that model still needs its own
recommendation, or setup omits `reasoning_effort` when no explicit or preserved effort takes
precedence.
If the installed Codex app-server cannot answer the model-list request at all, setup omits the
first-class model fields when the operator requested neither a model nor a reasoning effort. For
compatibility with that older discovery path, an explicit model without an explicit or preserved
effort uses the fallback `medium` effort.

`codex.model` maps to the app-server `model` request field. `codex.reasoning_effort` maps to the
app-server turn `effort` field. Edit those workflow values to choose a different model or reasoning
level. Catalog validation applies when setup selects a new reasoning effort; runtime workflow values
remain pass-through Codex settings. Existing workflow values remain the source of truth for that
Trello board; setup preserves them when regenerating a workflow unless you pass `--codex-model`,
pass `--codex-reasoning-effort`, or edit the workflow value. If either field is omitted, the
installed Codex CLI/app-server default or `codex.command` configuration decides the value.

`codex.turn_timeout_ms` is how long a running Codex turn may go without any app-server output. Every
output line resets it, so a turn that keeps producing output isn't cut off after an hour; the
timeout fires only when the app-server stays silent for that long. `codex.read_timeout_ms` limits
app-server startup and request/response reads. Starting a sandboxed session gets at least 60
seconds, even with a lower value, because Codex first checks the files it must protect.
`codex.stall_timeout_ms` controls how long Symphony waits without Codex events before killing the
worker and scheduling a retry. Set `stall_timeout_ms` to `0` only when you intentionally want to
disable stall detection for that workflow.

### Workspace-Local Skills

The generated workflow points Codex to small procedure files in `.codex/skills/symphony-trello-*`.
When a workflow references those paths, Symphony installs the files into each per-card workspace
after workspace sync hooks and before Codex starts, so they are available even when the target
repository does not provide its own skills. They keep the workflow prompt readable while still
spelling out repeated work such as committing, pushing a PR, sweeping review comments, updating the
Trello workpad, and handling Trello handoff.

The most common skills are:

- `.codex/skills/symphony-trello-trello-workpad/SKILL.md`: keep the single `## Codex Workpad`
  comment current.
- `.codex/skills/symphony-trello-trello-handoff/SKILL.md`: move the current card through pickup,
  review, blocked, merge, and done handoff.
- `.codex/skills/symphony-trello-review-sweep/SKILL.md`: check PR comments, inline review feedback,
  GitHub review threads, and checks before handoff.
- `.codex/skills/symphony-trello-commit/SKILL.md`: commit focused changes, follow the target
  repository's commit message convention, and, for PR-bound work, reuse a workflow-verified
  checkout-local commit author or configure one from the authenticated GitHub account before
  committing.
- `.codex/skills/symphony-trello-push-pr/SKILL.md`: push the branch, check PR-bound commit authors,
  and create or update the pull request. Repository-changing work creates a ready-for-review PR by
  default, and PR bodies preserve the target repository's pull request template when one exists.
  Cards that need a draft PR must ask for one explicitly.
- `.codex/skills/symphony-trello-land/SKILL.md`: merge approved work only from `Merging`, resolve
  addressed review threads when possible, then move successful work to the configured completion list
  or blocked merge attempts to `Blocked`.
- `.codex/skills/symphony-trello-debug/SKILL.md`: diagnose stuck, retrying, blocked, or failed runs.

These files are instructions for Codex. Symphony copies them into the workspace but does not execute
them directly. When the workspace is a Git checkout root, Symphony adds the namespaced skill
directories to that checkout's local Git exclude file so they do not appear as task changes.

For GitHub pull requests, Codex first checks the task checkout's local `git config user.name`,
`git config user.email`, and `git config symphony-trello.github-author-verified`. If the author is
complete and marked verified, it reuses that author and avoids another GitHub API lookup. Otherwise,
Codex uses the GitHub CLI account that publishes the PR as the commit author and stores the verified
author in the checkout-local Git config. If that account has no public email, Codex fetches the
account's actual GitHub noreply email through `gh api user/emails`, which needs the `user:email`
GitHub CLI scope. If that email is not accessible, PR-bound work must stop before committing. If
commits show the wrong author, check `gh auth status`, `gh api user`, `gh api user/emails`, and the
repository's local `git config user.name`, `git config user.email`, and
`git config symphony-trello.github-author-verified` inside the task checkout.

Before Codex pushes, it changes the author of wrong-author commits on the card's own branch. It never
changes the author of commits on a pull request that someone else opened, or of commits that GitHub
links to another account. It stops and reports those commits instead.

### Codex Review Before Handoff

Codex reviews its own changes before it hands them off, so a change is already reviewed when you
look at it, and cards don't have to ask for it. These keys in the workflow file control the loop:

```yaml
repository:
  # Codex reviews repository changes before handoff. codex_review_max_rounds: 0 turns the review off.
  codex_review_max_rounds: 3
  codex_review_timeout_ms: 3600000
  # Hard round limit while a finding about security, authentication, permissions, data loss, or concurrency stays open.
  # Unset, it is 5 or codex_review_max_rounds if higher.
  # codex_review_extended_max_rounds: 5
  # Reviewer model and effort. Unset, the review uses codex.model and codex.reasoning_effort.
  # codex_review_model: gpt-5.5
  # codex_review_reasoning_effort: high
```

- `codex_review_max_rounds` is the usual number of review rounds per handoff. The default is `3`.
  Set it to `0` to turn the loop off for that board. Guided `setup-local` asks about this; Enter
  keeps the current setting.
- `codex_review_extended_max_rounds` is the hard limit, `5` by default, or the round limit when
  you set that higher. Codex goes past `codex_review_max_rounds` only while a serious finding
  about security, authentication, permissions, data loss, or concurrency is still open.
  It can't be lower than `codex_review_max_rounds`.
- `codex_review_timeout_ms` is the time for the whole loop, one hour by default. Each review run
  gets whatever time is left.
- `codex_review_model` and `codex_review_reasoning_effort` pick the reviewer. Leave them unset to
  review with the workflow's `codex.model` and `codex.reasoning_effort`. Model names differ between
  Codex accounts and go out of date, so setup doesn't pick one for you; pass
  `--codex-review-model` or `--codex-review-reasoning-effort` to setup, or uncomment the lines.

The next card that starts uses the new values; no restart is needed. Setup keeps edited values when
it regenerates the workflow. The loop also runs for boards whose workflow doesn't have these keys
yet, because Symphony uses the defaults when a key is missing. Add `codex_review_max_rounds: 0`
under `repository` to turn it off there.

While the round limit is above `0`, Symphony adds a `Codex Review Before Handoff` section at the end
of the prompt for every card. For cards that change a repository, Codex then works in this order:

1. Finish the change and commit it locally. Nothing is pushed until the review is done.
2. Review the change. The first round reviews the whole change against its base branch. Each later
   round reviews only what changed since the previous round, plus the findings that are still open.
   Codex fixes justified findings that are inside the card's scope and stops when a round finds
   nothing above a nit, or when the round limit or the time budget is reached.
3. Run the repository's local checks once on the reviewed result. This includes the CI-equivalent
   checks Codex runs when CI is not available.
4. Push, create or update the pull request, or write the branch-only handoff, then move the card to
   `Human Review`.

The review sorts findings into `blocker`, `should`, and `nit`. Codex keeps a list of findings in the
workpad, each with an id and an outcome: fixed, disagreed with evidence, or declined. It makes the
smallest fix that solves a finding and argues back with evidence instead of accepting a finding it
thinks is wrong. If Codex and the reviewer still disagree after two replies, the handoff comment
shows both sides in a few lines and the card still moves to review. A loop that ends at the round
limit or the time budget isn't an approval; open `blocker` and `should` findings are listed as
caveats in the handoff. The card still moves to review the usual way. When the time budget runs out,
the handoff comment and the workpad say so and suggest raising `repository.codex_review_timeout_ms`,
with its current value.

A `codex review` run can print nothing for many minutes. Codex waits for it to finish and never
stops it itself; only the `timeout` wrapper ends a run early, and that counts as the budget running
out.

Codex puts review fixes into the commit that caused the problem when that is safe. It does not
rewrite pushed history or the default branch for a review fix.

Codex first tries a separate `codex review -` run that reads a short brief on stdin: the base
commit, the diff to review, the card's goal, what is out of scope, and the checks that already ran.
Inside the default `workspaceWrite` sandbox that command usually fails because it can't write to the
Codex home directory. Codex then reviews the same diff in its own session and says so in the
handoff. The separate review uses `--dangerously-bypass-approvals-and-sandbox` only when the
workflow already runs Codex without its sandbox (`dangerFullAccess`). Otherwise the prompt tells
Codex not to bypass the sandbox.

While a review run is going, Codex checks on it at least every two minutes, or every half of
`codex.stall_timeout_ms` when that is shorter, so the stall check never mistakes the wait for a
stuck turn.

The review runs inside the Codex turn. `codex.turn_timeout_ms` only ends a turn after that long
without app-server output, so a review that runs for a long time doesn't end the turn while the
app-server keeps streaming updates, such as the output of the review command. A review command that
prints nothing for the whole hour ends the turn only when the app-server writes nothing else during
that hour.

Cards that only investigate, call an API, or need no repository change skip the loop.

### Trello Write Controls

The recommended workflow gives Codex four scoped Trello handoff tools:

- `trello_add_comment`: add a comment to the current card.
- `trello_upsert_workpad`: create or update the single `## Codex Workpad` comment on the current
  card.
- `trello_update_blocker_recheck_status`: reuse one managed status while Codex checks a stale
  blocker handoff, then mark work as resumed only after the recheck succeeds.
- `trello_move_current_card`: move the current card to a configured board-local list such as
  `In Progress`, `Human Review`, or `Blocked`.

Hand-authored workflows can enable two more current-card tools:

- `trello_upsert_checklist_item`: create or update one checklist item when
  `trello_tools.allow_checklists=true`.
- `trello_add_url_attachment`: attach one HTTP or HTTPS URL without credentials, query string, or
  fragment when `trello_tools.allow_url_attachments=true`.

The move tool uses argument names such as `list_name` and `list_id` because Trello calls these board
columns lists.

Symphony advertises those tools when `trello_tools.enabled=true` and
`trello_tools.allow_writes=true`; each write type is controlled by its own allow flag. The generated
workflow keeps checklist and URL attachment tools disabled unless you edit those flags. For a
read-only scheduler deployment, set `trello_tools.allow_writes: false` and move cards manually.

If the API token is read-only or Trello rejects writes, Codex still runs, but handoff tool calls fail
and the failures are visible in the Codex session events.

Each tool checks its arguments against the JSON Schema it advertises to Codex before it contacts
Trello. A call that leaves out a required argument, sends the wrong type or `null`, sends an empty string or a whitespace-only required string, uses a value the schema does not list, or adds an argument the schema does
not declare fails with `invalid_tool_arguments`. The message names the argument and the broken rule
but not the value Codex sent.

To move cards to workflow lists with different names, set `trello_tools.allowed_move_list_names` to
those allowed list names and update the pickup and final handoff instructions in
[`WORKFLOW.md`](#workflow-contract) to match them. Do not tell Codex to leave blocked cards in an
active list such as `Ready for Codex` or `In Progress`; Symphony may treat the card as still
eligible and run it again.

If a destination list name matches more than one open Trello list, Symphony refuses the name-based
move instead of guessing. Rename the duplicate lists or configure `trello_tools.allowed_move_list_ids`
and tell Codex to move with `list_id`.

The standardized generic `trello_rest` dynamic tool extension is documented in [SPEC.md](SPEC.md).
This Java implementation advertises the narrower handoff tools above.

### Follow-Up Cards For Out-Of-Scope Work

Codex sometimes finds useful work that the current card did not ask for. Instead of growing the
current card, Codex can file that work as its own Trello card so you can prioritize it later. This
is off by default because it lets Codex create cards on your board. Guided setup asks whether to
allow it when creating, importing, or reconfiguring a board. Enter selects No for a new workflow
and preserves the current choice when reconfiguring the same board. The explanation names the configured
destination, Inbox by default. Creating a card does not start work on it.

Yes enables the feature and its required Trello permissions. No disables only follow-up creation;
other features keep their permissions. Non-interactive setup preserves the same board's choice and
leaves new configurations disabled. Limits, destination settings, and allowed move lists stay as
configured. Forced regeneration for a different board starts follow-up creation disabled. It also
starts disabled if the previous board identity cannot be resolved. The full board ID and its short
link identify the same board. After switching boards, review any configured list IDs: setup keeps
them, and the tool refuses a destination outside the selected board before writing.

You can also enable it in `WORKFLOW.md`:

```yaml
trello_tools:
  enabled: true
  allow_writes: true
  allow_comments: true
  allow_url_attachments: true
  allow_checklists: true
  follow_up_cards:
    enabled: true
```

Symphony then offers Codex the `trello_create_follow_up_card` tool. The tool needs
`allow_url_attachments` and `allow_comments`. The two "must finish first" relationships also need
`allow_checklists`. Codex gives a title, a
description, acceptance criteria, and how the new card relates to the current one. Symphony does the
rest:

- It creates the card at the bottom of `Inbox`. Set `follow_up_cards.list_name` or `list_id` to use
  another list. Symphony refuses active and done lists, so a person always decides when follow-up
  work starts.
- It adds the `follow-up` label, creating it on the board if needed. Set `follow_up_cards.label` to
  another name, or to `""` to add no label. `relationship_labels` can add one more label per
  relationship, for example `current_waits_for_follow_up: Must finish first`.
- It attaches each card to the other, so both cards show a visible link.
- It writes a managed `Follow-ups` section in the current card's workpad, with the new card's title
  and a reciprocal `Written by Symphony` relationship footer. Later workpad and usage updates
  preserve that section.
- It ends the new card's description with a `Written by Symphony` line that names the source card
  and the relationship. Symphony reads relationships only from that exact line. A card link you
  paste or attach yourself stays a plain link.

Codex picks one of three relationships:

| Relationship | Meaning | What Symphony adds |
| --- | --- | --- |
| `related` | No required order. | Links and the `Written by Symphony` line. |
| `follow_up_waits_for_current` | The new card starts after the current card is done. | A `Must finish first` checklist on the new card. |
| `current_waits_for_follow_up` | The current card cannot finish until the new card is done. | A `Must finish first` checklist on the current card. |

The `Must finish first` checklists use the [prerequisite convention](#using-symphony-day-to-day): Symphony does
not run a card while a card listed there is unfinished. With
`follow_up_cards.move_current_card_to_blocked: true`, a `current_waits_for_follow_up` card also gets
a `Blocked by` comment and moves to the list in `tracker.blocked_state`, which must be in the move
allowlist.

Findings include actionable bugs, errors, warnings, flaky tests, and environment-specific failures
found while implementing, reviewing, checking CI, testing, or running commands. Codex first checks
the actual target branch and records its exact revision. Problems introduced or worsened by the
current change must be fixed within the current card; a follow-up does not replace that work.

Each follow-up includes the baseline evidence, affected code paths, reproduction steps and fixtures,
required environment and versions, expected and observed behavior, completion criteria, and
verification commands. It must stand on its own with the codebase. Another agent must not need the
original session, machine, temporary files, or private logs. Findings without baseline evidence stay
in the workpad as verification gaps until checked.

Limits keep a confused run from flooding the board. Calling the tool again with the same title for
the same source card returns the existing card and repairs any missing link instead of creating a
second card. A matching title and an attachment in either direction also prevent duplicate
creation after a footer was edited. Symphony then returns `unknown` and asks for manual review;
it does not infer a relationship or add prerequisites from the attachment. A source card can have
at most 3 unfinished follow-up cards
(`max_cards_per_source_card`), and Symphony creates at most 10 follow-up cards per hour
(`max_cards_per_hour`). The hourly count lives in memory and starts again after a restart. Symphony
never deletes cards, labels, links, or checklists while doing this. Everything works on a Trello Free
Workspace; no Custom Fields, mirror cards, or other paid features are needed.

### Branch-Only Handoff

Use branch-only handoff when you want Codex to push a branch but leave the decision to open a pull
request to you. Generated GitHub workflows contain this section:

```yaml
github:
  pull_request_mode: create
  no_pr_label: "No PR"
```

- `pull_request_mode: create` keeps the normal flow: Codex creates or updates a PR before
  `Human Review`.
- `pull_request_mode: branch_only` makes every card on this board branch-only. This mode is strict:
  no card on the board creates a PR, even when a comment asks for one. To get PRs again, change the
  setting back to `create`.
- `no_pr_label` names the Trello label that makes one card branch-only on a `create` board. The
  default is `No PR`, matched without case sensitivity. Set another name to use your own label, or
  set `no_pr_label: ""` to turn the label off.

Setup does not ask about this. Most boards want PRs, and one more question would slow down the
shortest setup path for everyone, so new GitHub workflows start with `create`. Edit the workflow
file to change it; see [Find And Edit Workflow Files](#find-and-edit-workflow-files).

If your board already uses a label named `No PR` for something else, cards with that label get
branch-only handoff once you create, regenerate, or migrate the workflow with the current version.
Rename the Trello label, or set `no_pr_label` to another name or to `""`, to keep the old meaning.
Workflows you do not regenerate keep their current behavior.

For a branch-only card, Codex:

1. implements and commits the change on a task branch,
2. runs the local checks that would normally gate CI and fixes failures caused by the change,
3. writes a proposed PR title and description to `PR.md` in the task checkout root, or to
   `PR-2.md`, `PR-3.md`, and so on when an unrelated `PR.md` already exists,
4. pushes the branch without opening a PR,
5. moves the card to `Human Review` with the checkout path, branch name, GitHub branch link,
   `PR.md` path, and check results.

`PR.md` stays untracked on purpose. It is a draft for you to read, edit, or paste into a PR, and it
must not become part of the repository history. Codex adds it to the checkout's local Git exclude
file and checks that it is never staged or committed.

If comment and workpad writes are disabled, Codex puts the complete handoff in its final response
and moves the card to review when that move is allowed. Symphony saves the completed answer in a
private JSON file below the configured workspace root's `.symphony+final-responses` directory. The
worker log reports `final_response outcome=completed path=...`; read that file's `response` field
using the [local final-response instructions](docs/operations.md#local-final-responses). This file
survives worker restart and task-workspace cleanup. Copy the complete handoff onto the card before
moving it to `Merging`; the merge run needs that saved evidence. After a verified merge, Codex
reports the result in its final response and uses the allowed completion move. The current local
record then contains that completion answer. Disabled writes stay disabled.

To ask for changes, comment on the card and move it back to `Ready for Codex`. Codex continues the
same branch and updates the code and `PR.md`.

To get a PR later on a `create` board, either remove the `No PR` label or add a comment that asks
Symphony to create a PR, then move the card back to `Ready for Codex`. Codex opens the PR from
`PR.md`, follows the repository's PR template, and moves the card to `Human Review`. From then on,
the card uses the normal PR flow.

When you move a branch-only card without a PR to `Merging`, Codex merges the branch into the
repository's default branch, or into the target branch the card names, pushes it, and moves the
card to `Done`. If the commits are already on the target branch, Codex skips the merge and moves the
card to `Done`. The completion comment says which branch was merged or why no merge was needed.
Branch protection that requires PRs makes this merge fail, and the card moves to `Blocked`.

If you remove the `No PR` label from a card that has no PR yet and move it straight to `Merging`,
Codex opens the PR from `PR.md` first and then merges it through the normal PR flow.

## Operations

Useful endpoints:

- `GET /` returns a small human-readable status page.
- `GET /api/v1/state` returns running sessions, retry queue, token totals, any active dispatch pause,
  and rate-limit data when reported by Codex.
- `GET /api/v1/{card_identifier}` returns card-specific runtime details.
- `POST /api/v1/refresh` queues an immediate poll/reconciliation cycle.

For field meanings, token totals, logging conventions, and troubleshooting expectations, see
[docs/operations.md](docs/operations.md).

For issue reports, run `symphony-trello diagnostics`,
`symphony-trello diagnostics --board "My Board Name"`, or
`symphony-trello diagnostics --workflow WORKFLOW.md`. Use `--board` or `--workflow` to keep the
report smaller. Without a selector, the report covers every connected Trello board and also lists
workflow files in the config directory that are not connected to any board in a separate
Unconnected Workflow Files section, without probing their ports. `--board` and `--workflow` are
mutually exclusive; if multiple connected Trello boards have the same name, use the Trello board id
or short link. Selected workflows must be registered, but their files and credentials need not be
valid for diagnostics. Relative selectors resolve from the current working directory. The command prints sanitized local
setup, workflow, health, and recent log context without Trello, GitHub, or Codex network calls by
default. Add `--deep` when the default report does not include enough context; it runs deeper
public-safe checks such as local Codex and GitHub auth-status commands. Review the output before
sharing it.

Diagnostics replaces private values with stable local tokens such as the value in a `board_hash` or
`key_hash` row, and `<path:...>` path tokens, so maintainers can compare related rows without seeing
your Trello identifiers or local paths. These tokens are created with a random key stored on your
machine, so they are stable for your installation but are not meant to be guessed by other people.
If a maintainer asks which local board, workflow, or log one of those tokens refers to, run
`symphony-trello diagnostics --show-private-context` on your machine. Add `--lookup <token>` to
resolve only one token instead of printing the full private-context report. A lookup command that a
failed `start` printed resolves as printed when you run it with the same config directory and state
directory as the failed command, also for a workflow that is not connected: `start` records the
workflow file it was asked to start in the state directory, and `stop` removes that record. Private context maps
tokens back to your local Trello board ids, board URLs, workflow paths, env file path, workspace
root, state directory, worker log files, managed PID/state files, file-backed secret paths, and
paths that a tool printed in its version line in the tool table. To find those tool paths, it runs
each tool's `--version` command again, but not the `--deep` auth-status commands. It does not print
the secret values stored in those files. The lifecycle commands may also print one of these tokens
when hiding a local path in an error. Use it to inspect your own machine or answer a
maintainer's question in your own words. Do not paste the `--show-private-context` output
into public issues because it intentionally contains private Trello identifiers, URLs, and local
paths. It does not include credential values or worker log contents.

[`WORKFLOW.md`](#workflow-contract) is watched for changes and also checked defensively on each
scheduler tick. Invalid reloads are logged and the last known good configuration remains active.

Usage reporting: `symphony-trello telemetry status` shows whether daily reports are on and what was
sent last, `symphony-trello telemetry preview` prints the exact JSON body without sending it,
`symphony-trello telemetry privacy` prints the privacy text offline, `symphony-trello telemetry
disable` and `symphony-trello telemetry enable` change the setting for the whole installation, and
`symphony-trello telemetry debug` makes workers print reports instead of sending them. Details are
in [docs/telemetry-privacy.md](docs/telemetry-privacy.md) and
[docs/operations.md](docs/operations.md). When automatic erasure is configured,
`symphony-trello telemetry erase` disables reporting and requests deletion;
`symphony-trello telemetry erase-status` checks progress.

Important environment variables:

- `SYMPHONY_WORKFLOW_PATH`: workflow file path, default `WORKFLOW.md`.
- `SYMPHONY_HTTP_PORT`: Quarkus HTTP port, default `18080`.
- `SYMPHONY_AUTOSTART`: set `false` in tests or when only using injected services.
- `SYMPHONY_TRELLO_DOTENV`: ignored dotenv file used by local managed runs when credentials are not
  in real environment variables. The installer wrapper sets this when you start with
  `symphony-trello start --env PATH --workflow WORKFLOW.md`.
- `TRELLO_API_KEY` and `TRELLO_API_TOKEN`: default Trello credential variable names.
- `TRELLO_API_ENDPOINT`: the endpoint the `TRELLO_API_KEY` and `TRELLO_API_TOKEN` of the same
  source belong to, default `https://api.trello.com/1`. Set it in the `.env` file or next to the
  exported credentials when a workflow's `tracker.endpoint` names another Trello API; a command
  never sends the key and token anywhere else.
  Setup refuses to change an existing file's binding when non-empty variables remain unchecked,
  including custom credential names. Use a separate env file, or check every consumer before
  changing `TRELLO_API_ENDPOINT` yourself.
- `SYMPHONY_CODEX_ADDITIONAL_WRITABLE_ROOTS`: path-separated files or folders that are added to
  Codex's `workspaceWrite` sandbox policy for deployments that intentionally expose extra host
  paths.
- `SYMPHONY_CODEX_DANGER_FULL_ACCESS`: set `true` only with an intentionally broad deployment
  sandbox.
- `SYMPHONY_TRELLO_TELEMETRY_DISABLED`: set `1` to turn usage reporting and its counters off for
  that process and its children; the stored preference is unchanged.
- `SYMPHONY_TRELLO_TELEMETRY_DEBUG`: set `1` to make that process print reports instead of sending
  them; it cannot override a stored disable.
- `SYMPHONY_TRELLO_TELEMETRY_LOG`: set `1` to log every actual report request and its outcome; it
  never turns reporting on.

For local runs, the same names can be placed in ignored `.env`; real environment variables take
precedence.

Workflow values can also read secret files with `file:/path`. Use this when an operator manages
secrets outside the workflow file and does not want Trello secrets in the service environment.

## Safety Posture

This implementation targets trusted automation environments by default. Workspace boundaries are
enforced, hooks run inside the per-card workspace, and Codex manages Trello cards through scoped
tools without access to the Trello API credentials. Symphony injects those credentials into Trello
HTTP requests rather than prompts. Hooks and Codex still execute trusted local code, so production
deployments should use a dedicated OS user, a dedicated workspace volume, narrowly scoped Trello
credentials, and Codex approval/sandbox settings appropriate to the board's trust level.

Approval settings come from [`WORKFLOW.md`](#workflow-contract). Restricted workers use a named
Codex permission profile on both thread and turn requests. It preserves configured workspace and
additional writable roots while denying config, runtime state and actual credential sources.
Installed code and wrapper directories stay read-only. The child environment excludes the credential
variables of every connected board and other variables that contain one of their keys or tokens. On Linux, Codex refuses a protected wrapper directory that crosses a writable
symlink. Use a real installation directory outside that symlink path.
Custom launcher programs and hooks remain trusted operator code; protect any launcher dependencies
outside the installation yourself. Explicit `danger-full-access` remains available and permits
credential reads and config writes. Generated workflows use `workspaceWrite` so Codex can write inside each card's
workspace, and they enable network access so Codex can clone selected repository URLs or publish
pull requests without disabling the filesystem sandbox. User-input and unsupported dynamic tool requests
are answered without waiting indefinitely.

Installed copies send one small usage report per day while a worker runs: a random installation ID,
the registration date, the app version, OS family, release and architecture, which install-location
overrides were set (names only, never paths), and how many boards are connected, imported, and
created. It goes to the maintainer's PostHog EU project and is used only
to improve Symphony for Trello. The first report is sent at the earliest five minutes after the
first worker starts; after `symphony-trello telemetry enable`, the next report follows at the next
worker check. `symphony-trello telemetry disable` turns it off, and setting
`SYMPHONY_TRELLO_TELEMETRY_DISABLED=1` before installing keeps it off from the start. See
[docs/telemetry-privacy.md](docs/telemetry-privacy.md) for the exact fields and your choices.

## Building 1.0.0 by the Numbers

A lot went into getting Symphony for Trello 1.0.0 ready.

Across the audited AI-assisted development sessions, the build footprint was approximately:

- **15.13 billion** total tokens
- **$13,240.24** in API/API-equivalent token cost
- **2,041** human prompts and follow-ups, totaling **72,542** words,
  roughly the length of Mary Shelley's _Frankenstein_, or about **8 hours**
  as an audiobook
- **96,825+** agent/model turns
- **107,796+** tool/function calls
- **82,242+** shell executions

These are historical development metrics, not runtime requirements. Running Symphony for Trello does
not require this token volume or cost. They are included to make the scale of iteration, validation,
and review behind the 1.0.0 release visible.

## Contributing and Security

See [CONTRIBUTING.md](CONTRIBUTING.md) for contributor setup and development checks,
[AI_CONTRIBUTION_POLICY.md](AI_CONTRIBUTION_POLICY.md) for AI-assisted contribution expectations,
and [SECURITY.md](SECURITY.md) for private vulnerability reporting guidance.

Release notes are tracked in [CHANGELOG.md](CHANGELOG.md).
