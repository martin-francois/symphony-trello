---
status: accepted
date: 2026-12-26
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #1054](https://github.com/martin-francois/symphony-trello/issues/1054)"
  - "[PowerShell CmdletBinding documentation](https://learn.microsoft.com/powershell/module/microsoft.powershell.core/about/about_functions_cmdletbindingattribute)"
informed: [Future maintainers, Contributors]
---

# Bind PowerShell installer parameters by name only

## Context and Problem Statement

`install.ps1` and `uninstall.ps1` accept native parameters such as `-Prefix` and public options such
as `--prefix`. With `powershell -File`, PowerShell binds both forms by name through parameter
aliases. With the call operator, for example `& ./install.ps1 --dry-run`, PowerShell treats
`--dry-run` as a plain value and binds it by position to the first text parameter, `$SymphonyHome`.

Before this decision, the scripts rebuilt the argument list from all parameter values. A parameter
that was not passed holds its default, so defaults taken from the environment became part of that
list. The installer refused `SYMPHONY_TRELLO_REPO_URL` as an unknown option or replaced it with the
project repository
([GitHub issue #1054](https://github.com/martin-francois/symphony-trello/issues/1054)).

How should the scripts tell passed arguments from defaults?

## Decision Drivers

* All documented ways to start the scripts give the same result.
* An environment default stays effective until its own option replaces it.
* Windows PowerShell 5.1 and PowerShell 7 behave the same.

## Considered Options

* Turn off positional binding.
* Keep positional binding and recognize the environment defaults in the rebuilt list.
* Read all arguments from `$args` with one custom parser.

## Decision Outcome

Chosen option: turn off positional binding. Both scripts declare
`[CmdletBinding(PositionalBinding = $false)]`. PowerShell then puts every argument it cannot bind by
name into `$RemainingArgs`, in the order the caller wrote it, and the public option parser reads only
that list.

PowerShell refuses a parameter that it binds twice by name, as with `-File`. The parser refuses a
repeated option the same way, also when one of the two is a named parameter. Otherwise
`uninstall.ps1 --prefix first -Prefix second` would fail with `-File` and remove `first` with the
call operator.

With the call operator, PowerShell also takes a named parameter such as `-BinDir C:\bin` out of the
arguments without leaving its position. `uninstall.ps1 --prefix -BinDir C:\bin C:\other` would then
read `C:\other` as the prefix. The parser therefore refuses a public option that takes a value next to
a named parameter with a text value. This combination works only with `-File`, where PowerShell binds
both.

### Consequences

* Good, because a default can no longer be mistaken for an argument.
* Good, because switches of both forms, and a named parameter next to public switches, can be mixed in
  one call.
* Bad, because the call operator refuses `-BinDir C:\bin --prefix C:\app`. The scripts refused it
  before this decision too, and the message names both options.
* Bad, because a value without an option name, such as `.\install.ps1 C:\path`, no longer sets the
  Symphony home. This form was never documented. The scripts now refuse it as an unknown option.

### Confirmation

`InstallerScriptTest` runs the same arguments through `-File` and the call operator, compares the
complete results, and runs both scripts through `Invoke-Expression`. On Windows it uses PowerShell 7
and Windows PowerShell 5.1.

## Pros and Cons of the Options

### Turn off positional binding

PowerShell binds parameters by name only and collects everything else in `$RemainingArgs`.

* Good, because PowerShell itself separates passed arguments from defaults.
* Good, because the code that rebuilt the argument list goes away.
* Bad, because the undocumented positional form stops working.

### Recognize the environment defaults in the rebuilt list

The scripts keep rebuilding the list and skip each value that equals a default, now also the
defaults from the environment.

* Good, because the change is small.
* Bad, because a value that the caller passed and that equals a default is skipped as well.
* Bad, because a named parameter such as `-Prefix C:\path` next to `--dry-run` still ends up in the
  list without its name and is refused.

### Read all arguments from `$args`

The scripts drop the `param` block and parse native and public names themselves.

* Good, because one parser sees every argument.
* Bad, because the scripts would repeat native PowerShell binding, such as shortened names and
  `-DryRun:$false`, and callers would lose tab completion.

## More Information

[about_Functions_CmdletBindingAttribute](https://learn.microsoft.com/powershell/module/microsoft.powershell.core/about/about_functions_cmdletbindingattribute)
documents `PositionalBinding`, and
[about_Functions_Advanced_Parameters](https://learn.microsoft.com/powershell/module/microsoft.powershell.core/about/about_functions_advanced_parameters)
documents `ValueFromRemainingArguments`.
