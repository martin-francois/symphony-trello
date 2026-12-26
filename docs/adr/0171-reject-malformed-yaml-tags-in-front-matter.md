---
status: accepted
date: 2026-12-26
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #1309](https://github.com/martin-francois/symphony-trello/issues/1309)"
  - "[GitHub issue #1236](https://github.com/martin-francois/symphony-trello/issues/1236)"
  - "[GitHub PR #1308](https://github.com/martin-francois/symphony-trello/pull/1308)"
  - "[YAML 1.2.2 node tags](https://yaml.org/spec/1.2.2/#691-node-tags)"
  - "[ADR 0147](0147-resolve-yaml-aliases-and-reject-merge-and-duplicate-keys.md)"
informed: [Operators, Contributors, Future maintainers]
---

# Reject Malformed YAML Tags In Workflow Front Matter

## Context and Problem Statement

YAML 1.2 allows a `%` in a tag only before two hex digits. A verbatim tag `!<...>` must hold a local
tag that starts with `!`, or a URI with a scheme. SnakeYAML Engine, which reads the front matter,
checks neither rule completely:

| Front matter | Result before | Why YAML 1.2 rejects it |
| --- | --- | --- |
| `!%+0 a: 1` and `a: !%+0 1` | `{a: 1}` | `+0` is not two hex digits. The engine parses it as a signed number. |
| `!<x%00> a: 1` and `a: !<x%00> 1` | `{a: 1}` | `x%00` has no scheme and does not start with `!`. |

`SPEC.md` said that invalid YAML front matter returns a typed error, but it had no rule for tags. The
library alone decided which tags were valid. Should the reader reject these tags, and where should
the check be?

## Decision Drivers

* Front matter loads the config its YAML describes, or fails with `workflow_parse_error`, as
  [ADR 0147](0147-resolve-yaml-aliases-and-reject-merge-and-duplicate-keys.md) decided.
* Tags on keys and on values follow the same rule, in block and flow style.
* A library upgrade must not change silently which workflows load.
* Prefer an established library or a documented extension point over hand-written parsing.

## Considered Options

Rule:

* Reject malformed tags on keys and values.
* Accept every tag that SnakeYAML Engine accepts, and say so in `SPEC.md`.
* Reject malformed tags on keys only.

Place of the check:

* A `Scanner` that wraps the engine's scanner and checks each tag token.
* A search of the source text from each node event's start mark.
* A second scan of the whole front matter before parsing.

## Decision Outcome

Chosen rule: "Reject malformed tags on keys and values", decided by martinfrancois on 2026-12-18 in
[GitHub issue #1309](https://github.com/martin-francois/symphony-trello/issues/1309). `SPEC.md`
section 5.2 has the rule. Four details:

* `!<!>` fails, because a lone `!` is the non-specific tag and not a local tag.
* The escape rule also covers the prefix in a `%TAG` directive, because that prefix becomes part of
  every tag that uses its handle.
* For a URI, the check covers the scheme and not the rest, so `!<http://[>` loads. Java's `URI` class
  follows an older RFC and rejects some valid URIs, and Symphony ignores the tag either way.
* Valid tags that Symphony does not know, such as `!x%20y`, still load and are still ignored.

Chosen place: "A `Scanner` that wraps the engine's scanner and checks each tag token".
`TagCheckingScanner` passes the tokens on unchanged. `WorkflowFrontMatterYaml` turns its error into a
rule violation, so the loader, the startup port read and the setup editor report the same message.
The message names the front matter line and the fix. Malformed escapes that the engine rejects on its
own, such as `%zz`, keep the generic message for invalid YAML.

### Consequences

* Good, because every tag follows YAML 1.2, wherever it stands.
* Good, because the same tag cannot load on a value and fail on a key.
* Bad, because this is a breaking change. A workflow with a malformed tag stops loading. The operator
  must remove the tag or fix its escape. Such a tag did not change the loaded value, so removing it
  gives the same config.
* Bad, because the check depends on two extension points: Jackson's protected parser constructor that
  takes the engine's parser, and the engine's `Scanner` interface.

### Confirmation

* `WorkflowFrontMatterYamlRulesTest` checks each malformed tag on keys and values, in block and flow
  style, on collections and on an empty value. It also checks valid escapes and verbatim tags, a
  `%TAG` prefix, and text that only looks like a tag.
* `WorkflowLoaderInvariants` finds malformed tags with its own check and requires the loader to
  reject them for every fuzz input.

## Pros and Cons of the Options

### Reject malformed tags on keys and values

A tag with a malformed escape and an invalid verbatim tag fail with `workflow_parse_error`.

* Good, because it matches YAML 1.2 and the wording that invalid YAML fails.
* Bad, because a workflow with such a tag loaded before.

### Accept every tag that SnakeYAML Engine accepts

`SPEC.md` would say that the reader follows the library, and a test would pin the results above.

* Good, because no workflow breaks.
* Bad, because the library's number parsing would define the file format.

### Reject malformed tags on keys only

The key check of the merge key rule would also check the tag.

* Good, because it is a small change to an existing check.
* Bad, because the same tag would fail on a key and load on a value.

### A `Scanner` that wraps the engine's scanner and checks each tag token

The parser takes its tokens from a small class that checks each tag token against the source text
between the token's marks.

* Good, because the engine decides where a tag starts and ends, so quoted text, comments and block
  scalars need no extra handling.
* Good, because the front matter is still scanned once, and errors keep their order in the file.
* Bad, because it is one more class that depends on the engine's interfaces.

### A search of the source text from each node event's start mark

The event hook would find the tag in the text after the start of a node that has one.

* Good, because it needs only the existing event hook.
* Bad, because events carry only the decoded tag. The code would have to skip anchors, comments and
  line breaks on its own to find the written one.

### A second scan of the whole front matter before parsing

A separate scanner would read all tokens before Jackson starts.

* Good, because it needs no change to how Jackson gets its parser.
* Bad, because it scans the text twice.
* Bad, because a malformed tag in a second document would hide the error of the first document, which
  `SPEC.md` section 5.2 reports first.

## More Information

[ADR 0147](0147-resolve-yaml-aliases-and-reject-merge-and-duplicate-keys.md) records the other YAML
rules for front matter. Revisit the place of the check when SnakeYAML Engine rejects these tags on
its own.
