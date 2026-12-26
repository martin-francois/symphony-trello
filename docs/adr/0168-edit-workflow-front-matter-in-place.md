---
status: accepted
date: 2026-12-26
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #1162](https://github.com/martin-francois/symphony-trello/issues/1162)"
  - "[ADR 0147](0147-resolve-yaml-aliases-and-reject-merge-and-duplicate-keys.md)"
  - "[SnakeYAML Engine](https://bitbucket.org/snakeyaml/snakeyaml-engine)"
  - "[OpenRewrite](https://github.com/openrewrite/rewrite)"
  - "[eo-yaml](https://github.com/decorators-squad/eo-yaml)"
informed: [Operators, Contributors, Future maintainers]
---

# Edit workflow front matter in place

## Context and Problem Statement

Setup changes settings in existing workflow files: the server port, the follow-up card settings, the
review round limit, the Codex access settings, and the `trello_tools` section that it keeps when it
regenerates a workflow. It parsed the front matter into a map and wrote the whole map back with
Jackson. A map holds no comments, so every edit removed all comments, including the ones that setup
itself generates, and changed quoting and layout.

How should setup change a setting without changing the rest of the front matter?

## Decision Drivers

* Every comment and every line that holds no changed setting stays as written.
* The written file holds exactly the intended settings, as the workflow loader reads them.
* The rules of [ADR 0147](0147-resolve-yaml-aliases-and-reject-merge-and-duplicate-keys.md) for
  aliases, repeated keys, and scalar types stay in one reader.
* Prefer an established library over hand-written parsing.

## Considered Options

* Edit the affected text at the positions that SnakeYAML Engine reports.
* Read and write the document with SnakeYAML Engine's comment support.
* Edit the document with OpenRewrite's `rewrite-yaml`.
* Edit the document with `eo-yaml`.
* Find the affected lines with regular expressions.

## Decision Outcome

Chosen option: edit the affected text at the positions that SnakeYAML Engine reports, because it is
the only option that keeps every other character without a new runtime dependency.

`WorkflowFrontMatterEditor` changes one setting at a time and then reads the text again with
`WorkflowFrontMatterYaml`. It returns the text only when the values that were read equal the intended
values. Setup writes the file only after that. If no edit reaches the intended values, setup fails
with `setup_workflow_invalid`, names the sections, and leaves the file unchanged. It never falls back
to writing the whole document, because that would remove the comments without telling the user.

Reading the text again also covers anchors. An edit of an anchored value changes its aliases too, so
the next step writes the former value at each alias.

Regeneration replaces the workflow, but keeps the previous `trello_tools` section with its comments.
If those lines use an anchor from another section, only the values are kept.

### Consequences

* Good, because comments, quoting, blank lines, and line endings outside the changed settings stay.
* Good, because a wrong edit cannot reach the file.
* Bad, because this project owns the code that inserts and removes entries.
* Bad, because an edit fails where the old code succeeded, when a value cannot be changed in place.
  An example is a section whose key is written as an alias.
* Bad, because a comment on a removed line, or inside a flow collection such as `[a, b]` that is
  replaced, is removed with it.

### Confirmation

`WorkflowConfigEditorCommentsTest` compares the complete file after each setup edit, with both line
endings. `WorkflowFrontMatterEditorTest` compares the exact text for omitted values, flow
collections, block scalars, lists, anchors, and aliases. `LocalSetupCodexReviewTest` runs guided setup
on a generated workflow and checks that its comments stay.

## Pros and Cons of the Options

### Edit the text at parser positions

Parse the front matter into events, each with its start and end position. Replace the text of a changed
value, insert lines for a new setting, or remove the lines of an old one.

* Good, because text that is not part of the edit is never written again.
* Good, because the parser is the one that Jackson uses for reading, and is already a dependency.
* Bad, because placing new entries needs custom code for indentation and trailing comments.

### SnakeYAML Engine's comment support

Compose the document with comments, change the nodes, and serialize it again.

* Good, because the library is already a dependency and keeps the comment text.
* Bad, because it writes the whole document again. In a test with version 3.1.1, comments at the end
  of the `repository` section moved to the first column, and a comment above a list moved into its
  first entry. Spacing before comments changed too.

### OpenRewrite's `rewrite-yaml`

Parse the document into OpenRewrite's syntax tree, which keeps all whitespace and comments, and
change it with a recipe or visitor.

* Good, because it is maintained, widely used, and made for edits that keep the format.
* Bad, because `rewrite-yaml` and `rewrite-core` 8.89.0 add 1.5 MB and dependencies such as JGit,
  ANTLR, Micrometer, and JNA to an application that changes a few settings.
* Bad, because the tree has no typed values, so the project would still need its own reader to check
  the result.

### `eo-yaml`

Read the document into `eo-yaml` objects, which hold comments, and print a changed copy.

* Good, because it is small.
* Bad, because its latest release, 8.0.6, is from August 2024. A new library here needs a release
  within the last 12 months.
* Bad, because it prints the whole document again.

### Regular expressions

Search for a line such as `port:` below `server:` and replace it.

* Good, because simple files need little code.
* Bad, because it does not know flow style, quoted keys, block scalars, or anchors, and can change text
  that only looks like a setting.

## More Information

* [GitHub issue #1162](https://github.com/martin-francois/symphony-trello/issues/1162)
* Reconsider this when the YAML reader changes, or when a library that keeps the format has few
  dependencies.
