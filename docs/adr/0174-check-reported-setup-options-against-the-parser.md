---
status: accepted
date: 2026-12-26
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #1217](https://github.com/martin-francois/symphony-trello/issues/1217)"
  - "[GitHub PR #1206](https://github.com/martin-francois/symphony-trello/pull/1206)"
informed: [Maintainers, Contributors]
---

# Check reported setup options against the parser

## Context and Problem Statement

The report of a failed `setup-local` shows the setup command. `SetupDiagnosticReporter` writes that
command from the parsed `LocalSetupRequest`, option by option. Each new option also had to be added
there, and six were not: `--no-in-progress`, `--max-agents`, `--codex-model`,
`--codex-reasoning-effort`, `--codex-review-model`, and `--codex-review-reasoning-effort`. Without
`--no-in-progress`, the printed command describes a different setup from the one that failed.

How do we make sure that the report never leaves out an option again?

## Decision Drivers

* Running the reported command with the redacted values filled in must repeat the same setup.
* A new option must not be left out, or printed with a private value, without anyone noticing.
* The setup flow is also started from a request object, without command-line arguments.

## Considered Options

* Keep the explicit list and check it in tests that take the options from the parser.
* Print the raw command-line arguments.
* Build the command from the parse result at run time.

## Decision Outcome

Chosen option: keep the explicit list and check it in tests that take the options from the parser.

The tests read every option of `setup-local` and its subcommands from the picocli model, parse them
into a request, and compare the reported command with the arguments. An option that the parser
accepts and the report leaves out fails the build. So does an option value that the report shows and
that the test does not list as public. The same kind of test covers `diagnostics`, whose command is
also written from a parsed request. All other commands report their raw arguments, so they cannot
leave an option out.

The reported command is quoted for the shell that started it, with the quoting that the other printed
commands use, but only where a shell could read the plain text differently. Redaction looks at each
value before it is quoted. It never looks at the option names, because a private value such as a list
named `progress` can be part of a name such as `--no-in-progress`. The reporter therefore lists the
option names of all commands, and a test compares that list with the parser too. A value that starts
with a dash is written as `--option=value`, because the parser rejects a separate value that is also
the name of an option.

`--endpoint` stays out of the report when it has its default value, because the command means the
same without it.

### Consequences

* Good, because a contributor who adds an option gets a failing test that names it.
* Good, because the production code stays a plain list without reflection.
* Bad, because a new option still needs a line in the reporter and a sample value in the test.
* Bad, because the report is Markdown. GitHub drops the backslash that Bash needs for an apostrophe
  inside a quoted value, so such a command can only be copied from the report file.

### Confirmation

`SetupDiagnosticReporterTest` holds the `setup-local` tests:
`reportedSetupLocalArgumentsParseBackToTheSameRequest`,
`setupFailureReportUsesOptionNamesTheParsedCommandAccepts`, and
`setupFailureReportShowsOnlyOptionValuesThatAreNotPrivate`. Further tests there cover the quoting for
Bash, PowerShell, and cmd, let a real shell read the command of the private context, and compare the
known option names of all commands with the parser.
`TrelloBoardSetupMainTest.privateDiagnosticsReportEveryOptionTheParserAccepts` covers `diagnostics`.

## Pros and Cons of the Options

### Keep the explicit list and check it in tests

The reporter names each option and reads its value from the request. Tests enumerate the options of
the parser and compare.

* Good, because the reported command shows the values setup worked with.
* Good, because it works for a request that did not come from the command line.
* Bad, because the check runs in the build and not in the product.

### Print the raw command-line arguments

`LocalSetup` would receive the arguments next to the request and pass them to the reporter.

* Good, because no option can be missing.
* Bad, because every caller that starts setup with a request would need to invent arguments.
* Bad, because the arguments and the request could disagree.

### Build the command from the parse result at run time

The reporter would walk the picocli parse result, or annotations on the request fields.

* Good, because a new option appears without a change to the reporter.
* Bad, because options given before and after a subcommand are merged after parsing, so the parse
  result does not show the effective values.
* Bad, because it still does not know which values are private.

## More Information

* [SPEC](../../SPEC.md) defines the command that setup and diagnostics reports show.
* [ADR 0155](0155-escape-angle-brackets-in-diagnostics-markdown-text.md) explains how the reports
  escape redaction markers in Markdown.
