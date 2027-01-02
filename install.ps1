# Without positional binding, public options such as --prefix arrive in $RemainingArgs when a caller
# uses the call operator, and never in an unrelated parameter such as $SymphonyHome. ADR 0175.
[CmdletBinding(PositionalBinding = $false)]
param(
  [Alias("-dry-run", "dry-run", "--dry-run")]
  [switch]$DryRun,
  [Alias("-no-onboard", "no-onboard", "--no-onboard")]
  [switch]$NoOnboard,
  [Alias("-no-update-path", "no-update-path", "--no-update-path")]
  [switch]$NoUpdatePath,
  [Alias("-symphony-home", "symphony-home", "--symphony-home")]
  [string]$SymphonyHome = $(if ($env:SYMPHONY_HOME) { $env:SYMPHONY_HOME } else { "$env:LOCALAPPDATA\SymphonyTrello" }),
  [Alias("-prefix", "--prefix")]
  [string]$Prefix = "",
  [Alias("-bin-dir", "bin-dir", "--bin-dir")]
  [string]$BinDir = $(Join-Path $(if ($env:USERPROFILE) { $env:USERPROFILE } else { $env:HOME }) (Join-Path ".local" "bin")),
  [Alias("-version", "--version")]
  [string]$Version = $(if ($env:SYMPHONY_TRELLO_VERSION) { $env:SYMPHONY_TRELLO_VERSION } else { "2.0.0" }), # x-release-please-version
  [Alias("-from-source", "from-source", "--from-source")]
  [switch]$FromSource,
  [Alias("-repo", "--repo")]
  [string]$Repo = $(if ($env:SYMPHONY_TRELLO_REPO_URL) { $env:SYMPHONY_TRELLO_REPO_URL } else { "https://github.com/martin-francois/symphony-trello.git" }),
  [Alias("-ref", "--ref")]
  [string]$Ref = $(if ($env:SYMPHONY_TRELLO_REF) { $env:SYMPHONY_TRELLO_REF } else { "v2.0.0" }), # x-release-please-version
  [switch]$Help,
  [Parameter(ValueFromRemainingArguments = $true)]
  [string[]]$RemainingArgs = @()
)

$ErrorActionPreference = "Stop"
# Progress output: one plan, numbered phases, and one result line per milestone. Routine steps run
# without a RUN line and name themselves only when they fail. Steps the user approves or answers
# interactively still print RUN first. ADR 0122 records this output contract.
$script:InstallerPlannedPhases = @()
$script:InstallerPhaseIndex = 0
$script:InstallerPhaseTitle = ""
$script:InstallerPhaseRecovery = ""
$SourceCheckout = $null
trap {
  $installerError = $_
  if ($SourceCheckout -and (Test-Path -LiteralPath $SourceCheckout)) {
    try {
      Remove-Item -Recurse -Force -LiteralPath $SourceCheckout -ErrorAction Stop
    } catch {
      [Console]::Error.WriteLine("cannot remove temporary source checkout `"$SourceCheckout`": remove it manually after the installer stops")
    }
  }
  $message = if ($installerError.Exception -and -not [string]::IsNullOrWhiteSpace($installerError.Exception.Message)) {
    $installerError.Exception.Message
  } else {
    $installerError.ToString()
  }
  [Console]::Error.WriteLine($message)
  if (-not [string]::IsNullOrEmpty($script:InstallerPhaseTitle)) {
    [Console]::Error.WriteLine("")
    [Console]::Error.WriteLine("Installer stopped during [$($script:InstallerPhaseIndex)/$($script:InstallerPlannedPhases.Count)] $($script:InstallerPhaseTitle).")
    [Console]::Error.WriteLine($script:InstallerPhaseRecovery)
  }
  if ($script:UpdateRecoveryReady) {
    Complete-InterruptedUpdate
    Unlock-AppUpdate
  }
  exit 1
}
$ScriptBoundParameters = @{} + $PSBoundParameters
$NamedTextParameters = @($ScriptBoundParameters.Keys | Where-Object { $ScriptBoundParameters[$_] -is [string] } | Sort-Object)
$OriginalPath = $env:PATH
$DefaultVersion = "2.0.0" # x-release-please-version
# The signer identity pins the release workflow and branch, so a valid Sigstore bundle from another
# workflow, branch, or repository still fails. ADR 0103 explains the choice.
$ReleaseRepository = "martin-francois/symphony-trello"
$ReleaseSignerIdentity = "https://github.com/$ReleaseRepository/.github/workflows/release-please.yml@refs/heads/main"
$FirstSignedReleaseVersion = "1.2.0"
$SecurityReportUrl = "https://github.com/$ReleaseRepository/security/advisories/new"
$ScheduledTaskName = "Symphony for Trello"
# The installed command's start --all exits with this status when the workers run and only the card
# helper is missing. ADR 0171 records why the two are reported separately.
$CardHelperNotStartedExitCode = 3
$WindowsUserProfile = if ($env:USERPROFILE) { $env:USERPROFILE } else { $env:HOME }
$WindowsProfileRoot = if ($env:APPDATA) { $env:APPDATA } else { Join-Path $WindowsUserProfile "AppData\Roaming" }
$StartupFolder = Join-Path $WindowsProfileRoot "Microsoft\Windows\Start Menu\Programs\Startup"
$StartupCommandPath = Join-Path $StartupFolder "Symphony for Trello.cmd"
$InstallerCompletionEnvironmentName = "SYMPHONY_TRELLO_INSTALLER_COMPLETION"
# Codex reads personal skills from $CODEX_HOME\skills. The marker file tells a later install or the
# uninstaller that this installer owns the skill directory, so a directory the user made stays.
$CodexSkillName = "symphony-trello-board-cards"
# Path.Combine instead of Join-Path: Join-Path fails for a CODEX_HOME on a drive that is not mapped,
# and the optional skill must not stop the install.
$CodexUserHome = if ($env:CODEX_HOME) { $env:CODEX_HOME } else { Join-Path $WindowsUserProfile ".codex" }
$CodexSkillDir = [System.IO.Path]::Combine($CodexUserHome, "skills", $CodexSkillName)
$CodexSkillMarker = [System.IO.Path]::Combine($CodexSkillDir, ".symphony-trello-install")
$CodexSkillFile = [System.IO.Path]::Combine($CodexSkillDir, "SKILL.md")
$InstallerCompletionWasSet = Test-Path -LiteralPath "Env:$InstallerCompletionEnvironmentName"
$InstallerCompletionPreviousValue = [Environment]::GetEnvironmentVariable($InstallerCompletionEnvironmentName, "Process")
$ReleaseBaseUrl = if ($env:SYMPHONY_TRELLO_RELEASE_BASE_URL) {
  $env:SYMPHONY_TRELLO_RELEASE_BASE_URL
} else {
  "https://github.com/martin-francois/symphony-trello/releases/download/v$Version"
}
if ($env:SYMPHONY_TRELLO_INSTALL_SOURCE) {
  $InstallSource = $env:SYMPHONY_TRELLO_INSTALL_SOURCE
} elseif ($env:SYMPHONY_TRELLO_REPO_URL -or $env:SYMPHONY_TRELLO_REF) {
  $InstallSource = "source-checkout"
} else {
  $InstallSource = "release-archive"
}
if ($FromSource -or $ScriptBoundParameters.ContainsKey("Repo") -or $ScriptBoundParameters.ContainsKey("Ref")) {
  $InstallSource = "source-checkout"
}

# >>> output style >>>
# Colors only accent words that already carry the meaning (OK, NOTE, RUN, ...), so plain output says
# the same thing. NO_COLOR turns color off, CLICOLOR_FORCE turns it on for any output, and otherwise
# color needs console output that is not redirected, a host that renders ANSI sequences, CLICOLOR
# other than 0, and a TERM other than dumb. ADR 0128 records the palette contrast and this
# precedence. Keep this block identical in install.ps1 and uninstall.ps1.
function Test-OutputColorEnabled {
  if (-not [string]::IsNullOrEmpty($env:NO_COLOR)) {
    return $false
  }
  if (-not [string]::IsNullOrEmpty($env:CLICOLOR_FORCE) -and $env:CLICOLOR_FORCE -ne "0") {
    return $true
  }
  if ($env:CLICOLOR -eq "0" -or $env:TERM -eq "dumb") {
    return $false
  }
  try {
    if ([Console]::IsOutputRedirected) {
      return $false
    }
  } catch {
    return $false
  }
  # Hosts without virtual terminal support, such as the Windows PowerShell ISE, print the escape
  # sequences literally.
  $virtualTerminal = $Host.UI.PSObject.Properties["SupportsVirtualTerminal"]
  return $null -ne $virtualTerminal -and [bool]$virtualTerminal.Value
}

$OutputStyle = @{ Reset = ""; Accent = ""; Success = ""; Attention = "" }
if (Test-OutputColorEnabled) {
  $escape = [char]27
  $OutputStyle = @{
    Reset = "${escape}[0m"
    Accent = "${escape}[1;38;5;32m"
    Success = "${escape}[1;38;5;64m"
    Attention = "${escape}[1;38;5;166m"
  }
}

function Write-Heading([string]$Text) {
  Write-Host "$($OutputStyle.Accent)$Text$($OutputStyle.Reset)"
}

# Writes two spaces, the styled label, then the text unchanged. The text starts with its own
# separator so the plain output keeps its column layout.
function Write-Status([string]$Label, [string]$Text) {
  $style = switch ($Label) {
    "OK" { $OutputStyle.Success }
    { $_ -in @("NEEDED", "NOTE", "SKIP", "KILL") } { $OutputStyle.Attention }
    default { $OutputStyle.Accent }
  }
  Write-Host "  $style$Label$($OutputStyle.Reset)$Text"
}
# <<< output style <<<

# Windows PowerShell turns redirected native stderr into a terminating error under "Stop", even when the
# program succeeds. Every program whose stderr is captured or hidden runs through this function. Its
# stderr lines arrive as ErrorRecords, and an empty line renders as the exception type name.
function Invoke-NativeCommand([scriptblock]$NativeCommand) {
  $ErrorActionPreference = "Continue"
  & $NativeCommand 2>&1 | ForEach-Object {
    if ($_ -is [System.Management.Automation.ErrorRecord]) { $_.Exception.Message } else { "$_" }
  }
}

function Assert-ExplicitPathOptionValue([string]$ParameterName, [string]$OptionName, [string]$Value) {
  if ($ScriptBoundParameters.ContainsKey($ParameterName) -and [string]::IsNullOrWhiteSpace($Value)) {
    throw "$OptionName must not be blank."
  }
}

function Test-WindowsPlatform {
  return [System.Runtime.InteropServices.RuntimeInformation]::IsOSPlatform(
    [System.Runtime.InteropServices.OSPlatform]::Windows)
}

function Assert-SupportedPowerShellPlatform {
  if ((Test-WindowsPlatform) -or $env:SYMPHONY_TRELLO_ALLOW_NON_WINDOWS_PWSH_FOR_TEST -eq "1") {
    return
  }
  throw "install.ps1 supports Windows PowerShell setup only. On Linux, macOS, or WSL2, use install.sh."
}

function Assert-BinDirOptionValue {
  if ([string]::IsNullOrWhiteSpace($BinDir)) {
    throw "--bin-dir must not be blank."
  }
  if ([regex]::IsMatch($BinDir, "\p{Cc}")) {
    throw "--bin-dir must not contain control characters."
  }
  if (-not (Test-FullyQualifiedPath $BinDir)) {
    throw "--bin-dir must be an absolute path."
  }
}

function Test-HasControlCharacter([string]$Value) {
  return -not [string]::IsNullOrEmpty($Value) -and [regex]::IsMatch($Value, "\p{Cc}")
}

function Assert-AppPathOptionValues {
  if ((Test-HasControlCharacter $SymphonyHome) -or
      (Test-HasControlCharacter $Prefix) -or
      (Test-HasControlCharacter $env:SYMPHONY_TRELLO_CONFIG_DIR) -or
      (Test-HasControlCharacter $env:SYMPHONY_TRELLO_WORKSPACE_ROOT) -or
      (Test-HasControlCharacter $env:SYMPHONY_TRELLO_STATE_HOME)) {
    throw "Installer app, config, workspace, and state paths must not contain control characters."
  }
  if (-not [string]::IsNullOrEmpty($Prefix) -and -not (Test-FullyQualifiedPath $Prefix)) {
    throw "--prefix must be an absolute path."
  }
}

function Test-FullyQualifiedPath([string]$Path) {
  if (-not [System.IO.Path]::IsPathRooted($Path)) {
    return $false
  }
  $root = [System.IO.Path]::GetPathRoot($Path)
  if ([string]::IsNullOrEmpty($root)) {
    return $false
  }
  if (-not (Test-WindowsPlatform)) {
    return $true
  }
  return [regex]::IsMatch($root, "^[A-Za-z]:[\\/]\z") -or [regex]::IsMatch($root, "^\\\\[^\\]+\\[^\\]+\\?$")
}

function Test-BroadSystemPath([string]$Path) {
  if ([string]::IsNullOrEmpty($Path)) {
    return $true
  }
  $trimmedPath = [System.IO.Path]::GetFullPath($Path).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  if (-not (Test-WindowsPlatform)) {
    return $trimmedPath -in @("", "/", "/etc", "/home", "/opt", "/root", "/tmp", "/usr", "/var")
  }
  $root = [System.IO.Path]::GetPathRoot($trimmedPath).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  return $trimmedPath.Equals($root, [System.StringComparison]::OrdinalIgnoreCase)
}

function Test-SameOrInsidePath([string]$Child, [string]$Parent) {
  $normalizedChild = [System.IO.Path]::GetFullPath($Child).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  $normalizedParent = [System.IO.Path]::GetFullPath($Parent).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  return $normalizedChild.Equals($normalizedParent, [System.StringComparison]::OrdinalIgnoreCase) -or
    $normalizedChild.StartsWith("$normalizedParent$([System.IO.Path]::DirectorySeparatorChar)", [System.StringComparison]::OrdinalIgnoreCase) -or
    $normalizedChild.StartsWith("$normalizedParent$([System.IO.Path]::AltDirectorySeparatorChar)", [System.StringComparison]::OrdinalIgnoreCase)
}

function Test-PathHasSymlinkComponent([string]$Path) {
  $root = [System.IO.Path]::GetPathRoot($Path)
  $relativePath = $Path.Substring($root.Length)
  $current = $root
  foreach ($part in $relativePath.Split([char[]]@([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar), [System.StringSplitOptions]::RemoveEmptyEntries)) {
    if ($part -eq ".") {
      continue
    }
    if ($part -eq "..") {
      $parent = Split-Path -Parent $current
      if (-not [string]::IsNullOrEmpty($parent)) {
        $current = $parent
      }
      continue
    }
    $current = Join-Path $current $part
    if (Test-Path -LiteralPath $current) {
      $item = Get-Item -LiteralPath $current -Force
      if (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
        return $true
      }
    } else {
      return $false
    }
  }
  return $false
}

function Get-ScriptCheckoutDirectory {
  if ([string]::IsNullOrEmpty($PSScriptRoot)) {
    return $null
  }
  $scriptDirectory = [System.IO.Path]::GetFullPath($PSScriptRoot)
  if ((Test-Path -LiteralPath (Join-Path $scriptDirectory ".git")) -or
      (Test-Path -LiteralPath (Join-Path $scriptDirectory "pom.xml"))) {
    return $scriptDirectory
  }
  return $null
}

function Assert-CommandDirectory {
  $normalizedBinDir = [System.IO.Path]::GetFullPath($BinDir)
  $pathRoot = [System.IO.Path]::GetPathRoot($normalizedBinDir).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  $trimmedBinDir = $normalizedBinDir.TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  $homeValue = if ($env:USERPROFILE) { $env:USERPROFILE } else { $env:HOME }
  $homeDirectory = [System.IO.Path]::GetFullPath($homeValue)
  $checkoutDirectory = Get-ScriptCheckoutDirectory
  if ($trimmedBinDir.Equals($pathRoot, [System.StringComparison]::OrdinalIgnoreCase) -or
      $trimmedBinDir.Equals($homeDirectory.TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar), [System.StringComparison]::OrdinalIgnoreCase) -or
      (-not [string]::IsNullOrEmpty($checkoutDirectory) -and
          $trimmedBinDir.Equals($checkoutDirectory.TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar), [System.StringComparison]::OrdinalIgnoreCase))) {
    throw "--bin-dir must point to a dedicated command directory."
  }
  if ((Test-PathHasSymlinkComponent $RawBinDir) -or (Test-PathHasSymlinkComponent $normalizedBinDir)) {
    throw "--bin-dir must not be a symlink."
  }
  if (Test-Path -LiteralPath $normalizedBinDir) {
    $binDirItem = Get-Item -LiteralPath $normalizedBinDir -Force
    if (-not $binDirItem.PSIsContainer) {
      throw "--bin-dir must be a directory."
    }
  }
  foreach ($root in @($Prefix, $ConfigDir, $WorkspaceRoot, $StateHome)) {
    if ((Test-SameOrInsidePath $normalizedBinDir $root) -or (Test-SameOrInsidePath $root $normalizedBinDir)) {
      throw "--bin-dir must not overlap Symphony app, config, workspace, or state directories."
    }
  }
}

function Assert-AppPaths {
  $normalizedSymphonyHome = [System.IO.Path]::GetFullPath($SymphonyHome)
  $normalizedPrefix = [System.IO.Path]::GetFullPath($Prefix)
  $trimmedPrefix = $normalizedPrefix.TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  if ((Test-BroadSystemPath $normalizedPrefix) -or (Test-BroadSystemPath $normalizedSymphonyHome)) {
    throw "--prefix must point to a dedicated app checkout directory."
  }
  $homeValue = if ($env:USERPROFILE) { $env:USERPROFILE } else { $env:HOME }
  $homeDirectory = [System.IO.Path]::GetFullPath($homeValue).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  $trimmedSymphonyHome = $normalizedSymphonyHome.TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  $checkoutDirectory = Get-ScriptCheckoutDirectory
  if ($trimmedPrefix.Equals($homeDirectory, [System.StringComparison]::OrdinalIgnoreCase) -or
      $trimmedSymphonyHome.Equals($homeDirectory, [System.StringComparison]::OrdinalIgnoreCase) -or
      (-not [string]::IsNullOrEmpty($checkoutDirectory) -and
          $trimmedPrefix.Equals($checkoutDirectory.TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar), [System.StringComparison]::OrdinalIgnoreCase))) {
    throw "--prefix must point to a dedicated app checkout directory."
  }
  if ((Test-PathHasSymlinkComponent $RawPrefix) -or (Test-PathHasSymlinkComponent $normalizedPrefix)) {
    throw "--prefix must not be a symlink."
  }
  if (Test-Path -LiteralPath $normalizedPrefix) {
    $prefixItem = Get-Item -LiteralPath $normalizedPrefix -Force
    if (-not $prefixItem.PSIsContainer) {
      throw "--prefix must be a directory."
    }
  }
  foreach ($root in @($ConfigDir, $WorkspaceRoot, $StateHome)) {
    if ((Test-SameOrInsidePath $normalizedPrefix $root) -or (Test-SameOrInsidePath $root $normalizedPrefix)) {
      throw "--prefix must not overlap Symphony config, workspace, or state directories."
    }
  }
}

function Test-PublicOptionToken([string]$Token) {
  return $Token -in @(
    "-dry-run",
    "--dry-run",
    "-no-onboard",
    "--no-onboard",
    "-no-update-path",
    "--no-update-path",
    "-prefix",
    "--prefix",
    "-bin-dir",
    "--bin-dir",
    "-version",
    "--version",
    "-from-source",
    "--from-source",
    "-repo",
    "--repo",
    "-ref",
    "--ref",
    "-symphony-home",
    "--symphony-home",
    "-help",
    "--help",
    "-h"
  )
}

# PowerShell takes a named parameter such as -BinDir C:\bin out of the arguments and leaves no trace
# of its position. A public option without a value could then take a value that stood behind the named
# parameter, so a public option with a value refuses a named parameter with a text value.
function Assert-NoNamedTextParameter([string]$Token) {
  foreach ($name in $NamedTextParameters) {
    throw "$Token cannot be combined with -$name in this call. Write both options with two dashes."
  }
}

function Read-PublicPathOptionValue([string[]]$Tokens, [int]$Index, [string]$OptionName) {
  Assert-NoNamedTextParameter $OptionName
  if ($Index -ge $Tokens.Count) {
    throw "Missing value for $OptionName"
  }
  $value = $Tokens[$Index]
  if ([string]::IsNullOrWhiteSpace($value)) {
    throw "$OptionName must not be blank."
  }
  if (Test-PublicOptionToken $value) {
    throw "Missing value for $OptionName"
  }
  return $value
}

function Read-PublicSourceOptionValue([string[]]$Tokens, [int]$Index, [string]$OptionName) {
  Assert-NoNamedTextParameter $OptionName
  if ($Index -ge $Tokens.Count) {
    throw "Missing value for $OptionName"
  }
  $value = $Tokens[$Index]
  if ([string]::IsNullOrWhiteSpace($value)) {
    throw "$OptionName must not be blank."
  }
  if (Test-PublicOptionToken $value) {
    throw "Missing value for $OptionName"
  }
  return $value
}

# PowerShell itself refuses a repeated parameter, but only when it binds both by name. Public options
# in $RemainingArgs get the same rule here, also next to a named parameter for the same option.
function Register-PublicOption([string]$ParameterName, [string]$Token) {
  if ($ScriptBoundParameters.ContainsKey($ParameterName)) {
    throw "$Token is specified more than once."
  }
  $ScriptBoundParameters[$ParameterName] = $true
}

function Apply-PublicArgs([string[]]$Tokens) {
  for ($i = 0; $i -lt $Tokens.Count; $i++) {
    $token = $Tokens[$i]
    switch ($token) {
      { $_ -in @("-dry-run", "--dry-run") } {
        Register-PublicOption "DryRun" $token
        Set-Variable -Name DryRun -Value $true -Scope 1
        break
      }
      { $_ -in @("-no-onboard", "--no-onboard") } {
        Register-PublicOption "NoOnboard" $token
        Set-Variable -Name NoOnboard -Value $true -Scope 1
        break
      }
      { $_ -in @("-no-update-path", "--no-update-path") } {
        Register-PublicOption "NoUpdatePath" $token
        Set-Variable -Name NoUpdatePath -Value $true -Scope 1
        break
      }
      { $_ -in @("-from-source", "--from-source") } {
        Register-PublicOption "FromSource" $token
        Set-Variable -Name FromSource -Value $true -Scope 1
        Set-Variable -Name InstallSource -Value "source-checkout" -Scope 1
        break
      }
      { $_ -in @("-help", "--help", "-h") } {
        Register-PublicOption "Help" $token
        Set-Variable -Name Help -Value $true -Scope 1
        break
      }
      { $_ -in @("-prefix", "--prefix") } {
        Register-PublicOption "Prefix" $token
        $i++
        Set-Variable -Name Prefix -Value (Read-PublicPathOptionValue $Tokens $i $token) -Scope 1
        break
      }
      { $_ -in @("-bin-dir", "--bin-dir") } {
        Register-PublicOption "BinDir" $token
        $i++
        Set-Variable -Name BinDir -Value (Read-PublicPathOptionValue $Tokens $i $token) -Scope 1
        break
      }
      { $_ -in @("-version", "--version") } {
        Register-PublicOption "Version" $token
        $i++
        $value = Read-PublicSourceOptionValue $Tokens $i $token
        Set-Variable -Name Version -Value $value -Scope 1
        if (-not $env:SYMPHONY_TRELLO_RELEASE_BASE_URL) {
          Set-Variable -Name ReleaseBaseUrl -Value "https://github.com/martin-francois/symphony-trello/releases/download/v$value" -Scope 1
        }
        break
      }
      { $_ -in @("-repo", "--repo") } {
        Register-PublicOption "Repo" $token
        $i++
        Set-Variable -Name Repo -Value (Read-PublicSourceOptionValue $Tokens $i $token) -Scope 1
        Set-Variable -Name InstallSource -Value "source-checkout" -Scope 1
        break
      }
      { $_ -in @("-ref", "--ref") } {
        Register-PublicOption "Ref" $token
        $i++
        Set-Variable -Name Ref -Value (Read-PublicSourceOptionValue $Tokens $i $token) -Scope 1
        Set-Variable -Name InstallSource -Value "source-checkout" -Scope 1
        break
      }
      { $_ -in @("-symphony-home", "--symphony-home") } {
        Register-PublicOption "SymphonyHome" $token
        $i++
        Set-Variable -Name SymphonyHome -Value (Read-PublicPathOptionValue $Tokens $i $token) -Scope 1
        break
      }
      default {
        throw "Unknown option: $token"
      }
    }
  }
}

Assert-ExplicitPathOptionValue "SymphonyHome" "--symphony-home" $SymphonyHome
Assert-ExplicitPathOptionValue "Prefix" "--prefix" $Prefix
Assert-ExplicitPathOptionValue "BinDir" "--bin-dir" $BinDir

function Assert-SourceInputs {
  if ([string]::IsNullOrWhiteSpace($Repo)) {
    throw "--repo must not be blank."
  }
  if ($Repo.StartsWith("-")) {
    throw "Missing value for --repo"
  }
  if ([regex]::IsMatch($Repo, "\p{Cc}")) {
    throw "--repo must be a URL or local Git path without whitespace or control characters."
  }
  $localGitRepository = Test-LocalGitRepository $Repo
  if (-not $localGitRepository -and [regex]::IsMatch($Repo, "\s")) {
    throw "--repo must be a URL or local Git path without whitespace or control characters."
  }
  if (-not ($localGitRepository -or $Repo.Contains("://") -or $Repo -match "^[^@]+@[^:]+:.+")) {
    throw "--repo must be a URL or existing local Git repository path."
  }

  if ([string]::IsNullOrWhiteSpace($Ref)) {
    throw "--ref must not be blank."
  }
  if ($Ref.StartsWith("-")) {
    throw "Missing value for --ref"
  }
  if ([regex]::IsMatch($Ref, "[\p{Cc}\s]")) {
    throw "--ref must not contain whitespace or control characters."
  }
  if ($Ref.StartsWith("refs/") -or
      $Ref.StartsWith("origin/") -or
      $Ref.StartsWith("/") -or
      $Ref.EndsWith("/") -or
      $Ref.Contains("..") -or
      $Ref.Contains("//") -or
      $Ref.Contains("./") -or
      $Ref.EndsWith(".") -or
      $Ref.StartsWith(".") -or
      $Ref.Contains("/.") -or
      $Ref.Contains("@{") -or
      $Ref.Contains(".lock/") -or
      $Ref.EndsWith(".lock")) {
    throw "--ref must be a branch, tag, or commit without Git namespace prefixes or path traversal."
  }
  if (-not [regex]::IsMatch($Ref, "^[A-Za-z0-9][A-Za-z0-9._/+,%=@-]*$")) {
    throw "--ref contains unsupported characters."
  }
}

function Assert-ReleaseInputs {
  switch ($InstallSource) {
    { $_ -in @("release", "release-archive") } {
      Set-Variable -Name InstallSource -Value "release-archive" -Scope 1
      break
    }
    { $_ -in @("source", "source-checkout") } {
      Set-Variable -Name InstallSource -Value "source-checkout" -Scope 1
      break
    }
    default {
      throw "SYMPHONY_TRELLO_INSTALL_SOURCE must be release-archive or source-checkout."
    }
  }
  if ([string]::IsNullOrWhiteSpace($Version)) {
    throw "--version must not be blank."
  }
  if ($InstallSource -eq "source-checkout") {
    return
  }
  if (-not ($Version -match "^[0-9]+[.][0-9]+[.][0-9]+([-+][A-Za-z0-9._-]+)?$")) {
    throw "--version must be a semantic version without the leading v."
  }
  if (-not $env:SYMPHONY_TRELLO_RELEASE_BASE_URL) {
    Set-Variable -Name ReleaseBaseUrl -Value "https://github.com/martin-francois/symphony-trello/releases/download/v$Version" -Scope 1
  }
  if ([string]::IsNullOrWhiteSpace($ReleaseBaseUrl) -or [regex]::IsMatch($ReleaseBaseUrl, "[\p{Cc}\s]")) {
    throw "SYMPHONY_TRELLO_RELEASE_BASE_URL must be a URL without whitespace or control characters."
  }
  if (-not ($ReleaseBaseUrl.Contains("://"))) {
    throw "SYMPHONY_TRELLO_RELEASE_BASE_URL must be a URL."
  }
}

function Test-LocalGitRepository([string]$Path) {
  if (-not (Test-Path -LiteralPath $Path -PathType Container)) {
    return $false
  }
  $gitPath = Join-Path $Path ".git"
  if (Test-Path -LiteralPath $gitPath) {
    return $true
  }
  return (Test-Path -LiteralPath (Join-Path $Path "HEAD") -PathType Leaf) -and
    (Test-Path -LiteralPath (Join-Path $Path "objects") -PathType Container)
}

function Format-RepositoryForOutput([string]$Value) {
  return $Value -replace '^([A-Za-z][A-Za-z0-9+.-]*://)[^/]*@(.+)$', '${1}<redacted>@$2'
}

Apply-PublicArgs $RemainingArgs

if ($Help) {
  @"
Usage:
  powershell -c "irm https://symphony-trello.fmartin.ch/install.ps1 | iex"

Options:
  --dry-run     Print planned actions without changing files.
  --no-onboard  Install or update the command without running setup-local.
  --no-update-path
                 Do not edit the current user PATH.
  --version VERSION
                 Release version to install without leading v. Default: $DefaultVersion.
  --from-source Install from a Git checkout instead of release assets.
  -DryRun       Alias for --dry-run.
  -NoOnboard    Alias for --no-onboard.
  -Prefix PATH  App install path. Default: <SYMPHONY_HOME>\app.
  -BinDir PATH  Command directory.
"@
  exit 0
}

Assert-SupportedPowerShellPlatform
Assert-ReleaseInputs
if ($InstallSource -eq "source-checkout") {
  Assert-SourceInputs
}
Assert-AppPathOptionValues
Assert-BinDirOptionValue
$SymphonyHome = [System.IO.Path]::GetFullPath($SymphonyHome)
if (-not $Prefix) {
  $Prefix = Join-Path $SymphonyHome "app"
}
$ConfigDir = if ($env:SYMPHONY_TRELLO_CONFIG_DIR) { $env:SYMPHONY_TRELLO_CONFIG_DIR } else { Join-Path $SymphonyHome "config" }
$WorkspaceRoot = if ($env:SYMPHONY_TRELLO_WORKSPACE_ROOT) { $env:SYMPHONY_TRELLO_WORKSPACE_ROOT } else { Join-Path $SymphonyHome "workspaces" }
$StateHome = if ($env:SYMPHONY_TRELLO_STATE_HOME) { $env:SYMPHONY_TRELLO_STATE_HOME } else { Join-Path $SymphonyHome "state" }
$RawPrefix = $Prefix
$Prefix = [System.IO.Path]::GetFullPath($Prefix)
$ConfigDir = [System.IO.Path]::GetFullPath($ConfigDir)
$WorkspaceRoot = [System.IO.Path]::GetFullPath($WorkspaceRoot)
$StateHome = [System.IO.Path]::GetFullPath($StateHome)
$RawBinDir = $BinDir
$BinDir = [System.IO.Path]::GetFullPath($BinDir)
$AutostartEnvironmentPath = Join-Path $ConfigDir "autostart-env.ps1"
$AutostartScriptPath = Join-Path $BinDir "symphony-trello-autostart.ps1"
$CodexNpmPrefix = Join-Path $SymphonyHome "npm"
$ConnectedBoardsPath = [IO.Path]::GetFullPath(
  $(if ($env:SYMPHONY_TRELLO_MANIFEST) { $env:SYMPHONY_TRELLO_MANIFEST } else { Join-Path $ConfigDir "connected-boards.json" }))
$InstallContextFile = Join-Path $StateHome "install-context.properties"
Assert-AppPaths
Assert-CommandDirectory
# The lock and the set-aside app get their names from this path, so it needs one spelling.
$Prefix = $Prefix.TrimEnd([IO.Path]::DirectorySeparatorChar, [IO.Path]::AltDirectorySeparatorChar)

function Start-InstallerPhase([string]$Title, [string]$Recovery) {
  # The [n/N] total comes from the planned phases, so a phase missing from the plan must fail loudly.
  if ($script:InstallerPhaseIndex -ge $script:InstallerPlannedPhases.Count -or $script:InstallerPlannedPhases[$script:InstallerPhaseIndex] -ne $Title) {
    throw "Installer bug: phase '$Title' is not next in the planned phases."
  }
  $script:InstallerPhaseIndex++
  $script:InstallerPhaseTitle = $Title
  $script:InstallerPhaseRecovery = $Recovery
  Write-Host
  Write-Heading "[$($script:InstallerPhaseIndex)/$($script:InstallerPlannedPhases.Count)] $Title"
}

function Get-InstalledCommandDisplay {
  if (Test-PathContains $BinDir $OriginalPath) {
    return "symphony-trello"
  }
  return "& $(ConvertTo-PowerShellLiteral (Join-Path $BinDir 'symphony-trello.ps1'))"
}

function Invoke-VisibleStep([string]$Label, [scriptblock]$Action) {
  Write-Status "RUN" "  $Label"
  Invoke-Step $Label $Action
}

function Invoke-Step([string]$Label, [scriptblock]$Action) {
  if (-not $DryRun) {
    $global:LASTEXITCODE = 0
    try {
      & $Action
      $stepSucceeded = $?
    } catch {
      throw "Command failed: ${Label}: $($_.Exception.Message)"
    }
    if (-not $stepSucceeded) {
      throw "Command failed: $Label"
    }
    if ($global:LASTEXITCODE -ne 0) {
      throw "Command failed with exit code ${global:LASTEXITCODE}: $Label"
    }
  }
}

function Set-InstallerCompletionMode([string]$Mode) {
  [Environment]::SetEnvironmentVariable($InstallerCompletionEnvironmentName, $Mode, "Process")
}

function Clear-InstallerCompletionMode {
  [Environment]::SetEnvironmentVariable($InstallerCompletionEnvironmentName, $null, "Process")
}

function Restore-InstallerCompletionEnvironment {
  if ($InstallerCompletionWasSet) {
    [Environment]::SetEnvironmentVariable(
      $InstallerCompletionEnvironmentName,
      $InstallerCompletionPreviousValue,
      "Process")
  } else {
    Clear-InstallerCompletionMode
  }
}

function Start-ManagedWorkersWithoutInstallerCompletion {
  try {
    Clear-InstallerCompletionMode
    Start-ManagedWorkers
  } finally {
    Restore-InstallerCompletionEnvironment
  }
}

function Get-InstalledAppVersionFallback {
  if ($InstallSource -eq "release-archive") {
    return $Version
  }
  return "unknown"
}

function Get-AppCommandVersion {
  if (-not (Test-Command "java")) {
    return $null
  }
  $classpath = @(
    (Join-Path $Prefix "target\quarkus-app\quarkus-run.jar"),
    (Join-Path $Prefix "target\quarkus-app\app\*"),
    (Join-Path $Prefix "target\quarkus-app\lib\main\*"),
    (Join-Path $Prefix "target\quarkus-app\quarkus\*")
  ) -join ";"
  try {
    $output = @(Invoke-NativeCommand { & java "-Dsymphony.trello.app.home=$Prefix" "-Dsymphony.trello.config.dir=$ConfigDir" -cp $classpath ch.fmartin.symphony.trello.setup.TrelloBoardSetupMain --version 2>$null })
    if ($LASTEXITCODE -eq 0 -and $output.Count -eq 1 -and $output[0] -match '^symphony-trello\s+(.+)$') {
      return $Matches[1].Trim()
    }
  } catch {
    return $null
  }
  return $null
}

function Get-InstalledAppVersion {
  $commandVersion = Get-AppCommandVersion
  if ($commandVersion) {
    return $commandVersion
  }
  return (Get-InstalledAppVersionFallback)
}

function Test-SymphonyVersion([string]$Value) {
  $versionMatch = [regex]::Match($Value, '^([0-9]+)[.]([0-9]+)[.]([0-9]+)(-[A-Za-z0-9.-]+)?([+][A-Za-z0-9-]+([.][A-Za-z0-9-]+)*)?$')
  if (-not $versionMatch.Success) {
    return $false
  }
  foreach ($part in $versionMatch.Groups[1..3]) {
    $number = 0
    if (-not [int]::TryParse($part.Value, [ref]$number)) {
      return $false
    }
  }
  return $true
}

function Assert-PreviousAppVersion {
  if ($UpdatingExistingApp -and -not (Test-SymphonyVersion $PreviousAppVersion)) {
    throw 'cannot determine installed Symphony version "--version": repair Java or restore the existing runnable app classes so the command reports a supported version, then retry; workers and the app are unchanged'
  }
}

function Assert-NoMajorDowngrade {
  if (-not $UpdatingExistingApp) {
    return
  }
  $previousMajor = ($PreviousAppVersion -split '\.')[0]
  $targetMajor = ($Version -split '\.')[0]
  if ([int]$previousMajor -gt [int]$targetMajor) {
    throw "Symphony $PreviousAppVersion is installed, and release $Version belongs to an older major version.`nDowngrading to an older major version is not supported. Install a $previousMajor.x release instead."
  }
}

function Invoke-GeneratedWorkflowCheck {
  if (-not $UpdatingExistingApp) {
    return
  }
  Write-Host
  Write-Heading "Checking generated workflows..."
  $global:LASTEXITCODE = 0
  $migrationHelp = (& (Join-Path $BinDir "symphony-trello.ps1") migrate-workflows --help 2>&1) -join "`n"
  if ($LASTEXITCODE -ne 0) {
    throw "cannot check generated workflows `"migrate-workflows --help`": command failed; repair the installed command before restarting workers`n$migrationHelp"
  }
  if ($migrationHelp -notmatch '(?m)^Usage:.* migrate-workflows(\s|$)') {
    Write-Status "NOTE" "  This Symphony version cannot check generated workflow bodies."
    return
  }
  $migrateArgs = @("migrate-workflows")
  if ($PreviousAppVersion) {
    $migrateArgs += @("--from-version", $PreviousAppVersion)
  }
  if ($NoOnboard -or -not (Test-InteractiveInput)) {
    $migrateArgs += "--non-interactive"
    Invoke-Step "$BinDir\symphony-trello.ps1 $($migrateArgs -join ' ')" { & (Join-Path $BinDir "symphony-trello.ps1") @migrateArgs }
  } else {
    Invoke-VisibleStep "$BinDir\symphony-trello.ps1 $($migrateArgs -join ' ')" { & (Join-Path $BinDir "symphony-trello.ps1") @migrateArgs }
  }
}

function Get-InstalledSourceCommit {
  if ($InstallSource -ne "source-checkout" -or -not (Test-Path -LiteralPath (Join-Path $Prefix ".git")) -or -not (Test-Command "git")) {
    return ""
  }
  try {
    # Collect first: Select-Object would stop the pipeline before Git sets its exit status.
    $commit = @(Invoke-NativeCommand { & git -C $Prefix rev-parse --verify HEAD 2>$null }) | Select-Object -First 1
    if ($LASTEXITCODE -eq 0) {
      return $commit
    }
  } catch {
    return ""
  }
  return ""
}

# Honor a disable request from the beginning of an unattended installation: the stored preference
# covers every later worker, not only processes that inherit the variable. The truthy values repeat
# TelemetryEnvironment in Java because the installer must decide whether to run Java at all, also in
# dry runs and before Java is verified.
function Set-TelemetryEnvironmentPreference {
  $requested = "$env:SYMPHONY_TRELLO_TELEMETRY_DISABLED".Trim().ToLowerInvariant()
  if ($requested -notin @("1", "true", "yes", "on")) {
    return
  }
  if ($DryRun) {
    Write-Status "WOULD" " run: $BinDir\symphony-trello.ps1 telemetry disable --yes"
    return
  }
  try {
    & (Join-Path $BinDir "symphony-trello.ps1") telemetry disable --yes 2>&1 | Out-Null
    $preferenceStored = $LASTEXITCODE -eq 0
  } catch {
    $preferenceStored = $false
  }
  if ($preferenceStored) {
    Write-Status "OK" "  Usage reporting disabled (SYMPHONY_TRELLO_TELEMETRY_DISABLED)"
    return
  }
  Write-Status "WARN" "  Could not store the usage-reporting preference; processes that inherit SYMPHONY_TRELLO_TELEMETRY_DISABLED stay disabled."
}

# The names of the location inputs that shaped this installation, for the usage report: names
# only, never values or paths. The command wrapper sets SYMPHONY_TRELLO_CONFIG_DIR,
# SYMPHONY_TRELLO_WORKSPACE_ROOT and SYMPHONY_TRELLO_STATE_HOME for itself and marks that with
# SYMPHONY_TRELLO_APP_HOME, so under the wrapper those three are not the user's inputs. This
# installer resolves every location again on each run, so the current inputs are the record.
function Get-InstallOverrideNames {
  $names = @()
  if ($env:SYMPHONY_HOME) { $names += "SYMPHONY_HOME" }
  if (-not $env:SYMPHONY_TRELLO_APP_HOME) {
    if ($env:SYMPHONY_TRELLO_CONFIG_DIR) { $names += "SYMPHONY_TRELLO_CONFIG_DIR" }
    if ($env:SYMPHONY_TRELLO_WORKSPACE_ROOT) { $names += "SYMPHONY_TRELLO_WORKSPACE_ROOT" }
    if ($env:SYMPHONY_TRELLO_STATE_HOME) { $names += "SYMPHONY_TRELLO_STATE_HOME" }
  }
  if ($ScriptBoundParameters.ContainsKey("SymphonyHome")) { $names += "--symphony-home" }
  if ($ScriptBoundParameters.ContainsKey("Prefix")) { $names += "--prefix" }
  if ($ScriptBoundParameters.ContainsKey("BinDir")) { $names += "--bin-dir" }
  return ($names -join ",")
}

function Write-InstallContext {
  if ($DryRun) {
    return
  }
  try {
    New-Item -ItemType Directory -Force -Path $StateHome | Out-Null
    $packageManager = if (Test-Command "winget") { "winget" } else { "none" }
    $appVersion = Get-InstalledAppVersion
    $releaseMetadata = @()
    if ($InstallSource -eq "release-archive") {
      $releaseMetadata = @(
        "release_tag=v$Version",
        "release_base_url=$ReleaseBaseUrl"
      )
    } else {
      $sourceCommit = Get-InstalledSourceCommit
      if (-not [string]::IsNullOrWhiteSpace($sourceCommit)) {
        $releaseMetadata = @("source_commit=$sourceCommit")
      }
    }
    @(
      "installer=install.ps1",
      "install_format_version=1",
      "install_source=$InstallSource",
      "app_version=$appVersion",
      $releaseMetadata,
      "platform=$(Get-PlatformLabel)",
      "repo_url=$Repo",
      "ref=$Ref",
      "app_dir=$Prefix",
      "config_dir=$ConfigDir",
      "workspace_root=$WorkspaceRoot",
      "state_home=$StateHome",
      "bin_dir=$BinDir",
      "install_overrides=$(Get-InstallOverrideNames)",
      "dry_run=$DryRun",
      "no_onboard=$NoOnboard",
      "codex_npm_prefix=$CodexNpmPrefix",
      "codex_skill_dir=$CodexSkillDir",
      "git_available=$(if (Test-Command "git") { "yes" } else { "no" })",
      "java_25_available=$(if (Test-Java25) { "yes" } else { "no" })",
      "npm_available=$(if (Test-Command "npm") { "yes" } else { "no" })",
      "codex_available=$(if (Test-Command "codex") { "yes" } else { "no" })",
      "gh_available=$(if (Test-Command "gh") { "yes" } else { "no" })",
      "package_manager=$packageManager"
    ) | Set-Content -Encoding UTF8 -LiteralPath $InstallContextFile
  } catch {
    return
  }
}

# True when $CodexSkillDir belongs to the user: a link, a directory without the installer marker, or
# a directory whose marker or SKILL.md is a link that a write would follow out of the directory.
# install.sh and both uninstallers repeat this marker rule; ADR 0134 explains why it stays in the
# scripts.
function Test-CodexSkillOwnedByUser {
  $existing = Get-Item -LiteralPath $CodexSkillDir -Force -ErrorAction SilentlyContinue
  if (-not $existing) {
    return $false
  }
  if ($existing.LinkType) {
    return $true
  }
  $marker = Get-Item -LiteralPath $CodexSkillMarker -Force -ErrorAction SilentlyContinue
  $skill = Get-Item -LiteralPath $CodexSkillFile -Force -ErrorAction SilentlyContinue
  return (-not $marker) -or $marker.PSIsContainer -or [bool]$marker.LinkType -or ($skill -and [bool]$skill.LinkType)
}

# Copies the board-cards skill into the Codex skills directory unless that directory belongs to the
# user.
function Install-CodexSkill {
  $source = Join-Path $Prefix ".codex\skills\$CodexSkillName\SKILL.md"
  if (-not (Test-Path -LiteralPath $source -PathType Leaf)) {
    Write-Status "SKIP" "  Codex skill: this app version has none"
    return
  }
  if (Test-CodexSkillOwnedByUser) {
    Write-Status "SKIP" "  Codex skill: $CodexSkillDir exists and was not made by this installer"
    return
  }
  # The skill only helps agents; a Codex directory the installer cannot write must not fail the
  # install. The marker goes first, so a half-written directory still counts as the installer's own.
  try {
    New-Item -ItemType Directory -Force -Path $CodexSkillDir -ErrorAction Stop | Out-Null
    Set-Content -Encoding UTF8 -LiteralPath $CodexSkillMarker -Value "symphony-trello installer-managed Codex skill" -ErrorAction Stop
    Copy-Item -LiteralPath $source -Destination $CodexSkillFile -Force -ErrorAction Stop
  } catch {
    Write-Status "SKIP" "  Codex skill: could not write $CodexSkillDir"
    return
  }
  Write-Status "OK" "  Codex skill installed: $CodexSkillDir"
}

function Test-AutostartEnvironmentName([string]$Name) {
  if (-not [regex]::IsMatch($Name, "^[A-Za-z_][A-Za-z0-9_]*$")) {
    return $false
  }
  if ($Name -eq $InstallerCompletionEnvironmentName) {
    return $false
  }
  return $Name -eq "PATH" -or $Name -eq "JAVA_HOME" -or
    $Name.StartsWith("TRELLO_") -or
    $Name.StartsWith("SYMPHONY_") -or
    $Name.StartsWith("CODEX_") -or
    $Name.StartsWith("GITHUB_") -or
    $Name.StartsWith("GH_") -or
    $Name.StartsWith("OPENAI_") -or
    $Name.StartsWith("ANTHROPIC_") -or
    $Name.StartsWith("QUARKUS_")
}

function Write-PowerShellScript {
  param(
    [Parameter(Mandatory = $true)][string]$Path,
    [Parameter(Mandatory = $true, ValueFromPipeline = $true)][string]$Content
  )
  process {
    # Windows PowerShell 5 reads BOM-less UTF-8 as ANSI, corrupting non-ASCII paths.
    $nativePath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Path)
    [System.IO.File]::WriteAllText($nativePath, $Content, [System.Text.UTF8Encoding]::new($true))
  }
}

function Write-AutostartEnvironmentFile {
  if ($DryRun) {
    Write-Status "WOULD" " write autostart environment snapshot: $AutostartEnvironmentPath"
    return
  }
  New-Item -ItemType Directory -Force -Path $ConfigDir | Out-Null
  $lines = @(
    "# Installer-managed Symphony for Trello autostart environment.",
    "# Contains selected runtime variables and the validated toolchain search environment."
  )
  Get-ChildItem Env: |
    Sort-Object Name |
    Where-Object {
      (Test-AutostartEnvironmentName $_.Name) -and
        (-not [string]::IsNullOrEmpty($_.Value)) -and
        (-not [regex]::IsMatch($_.Value, "\p{Cc}"))
    } |
    ForEach-Object {
      $lines += "`$env:$($_.Name) = $(ConvertTo-PowerShellLiteral $_.Value)"
    }
  ($lines -join [Environment]::NewLine) | Write-PowerShellScript -Path $AutostartEnvironmentPath
  Protect-PrivateFile $AutostartEnvironmentPath
}

function Protect-PrivateFile([string]$Path) {
  $identity = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
  $acl = New-Object System.Security.AccessControl.FileSecurity
  $rule = New-Object System.Security.AccessControl.FileSystemAccessRule($identity, "FullControl", "Allow")
  $acl.SetAccessRuleProtection($true, $false)
  $acl.AddAccessRule($rule)
  Set-Acl -LiteralPath $Path -AclObject $acl
}

function Write-AutostartLauncher {
  Write-AutostartEnvironmentFile
  if ($DryRun) {
    Write-Status "WOULD" " write Windows autostart launcher: $AutostartScriptPath"
    return
  }
  New-Item -ItemType Directory -Force -Path $BinDir | Out-Null
  $environmentPathLiteral = ConvertTo-PowerShellLiteral $AutostartEnvironmentPath
  $wrapperLiteral = ConvertTo-PowerShellLiteral (Join-Path $BinDir "symphony-trello.ps1")
@"
`$ErrorActionPreference = "Stop"
if (Test-Path -LiteralPath $environmentPathLiteral) {
  . $environmentPathLiteral
}
& $wrapperLiteral start --all
exit `$LASTEXITCODE
"@ | Write-PowerShellScript -Path $AutostartScriptPath
}

function Get-StartAllCommand {
  $launcher = ConvertTo-PowerShellLiteral $AutostartScriptPath
  $command = "& $launcher; exit `$LASTEXITCODE"
  $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($command))
  return "powershell.exe -NoProfile -ExecutionPolicy Bypass -EncodedCommand $encoded"
}

function Install-StartupFolderCommand {
  Write-AutostartLauncher
  $startCommand = Get-StartAllCommand
  if ($DryRun) {
    Write-Status "WOULD" " write Windows Startup command: $StartupCommandPath"
    return $true
  }
  New-Item -ItemType Directory -Force -Path $StartupFolder | Out-Null
@"
@echo off
$startCommand
"@ | Set-Content -Encoding ASCII -LiteralPath $StartupCommandPath
  Write-Status "OK" "  Windows Startup command installed: $StartupCommandPath"
  return $true
}

function Install-ScheduledTaskAutostart {
  if (-not (Get-Command Register-ScheduledTask -ErrorAction SilentlyContinue)) {
    return "ScheduledTasks module is not available."
  }
  try {
    $action = New-ScheduledTaskAction `
      -Execute "powershell.exe" `
      -Argument "-NoProfile -ExecutionPolicy Bypass -File `"$AutostartScriptPath`""
    $trigger = New-ScheduledTaskTrigger -AtLogOn
    Register-ScheduledTask `
      -TaskName $ScheduledTaskName `
      -Action $action `
      -Trigger $trigger `
      -Description "Start Symphony for Trello connected boards at user logon." `
      -Force | Out-Null
    return ""
  } catch {
    return $_.Exception.Message
  }
}

function Enable-WindowsAutostart {
  Write-AutostartLauncher
  if ($DryRun) {
    Write-Status "WOULD" " create Windows Scheduled Task: $ScheduledTaskName"
    return $true
  }
  $createResult = Install-ScheduledTaskAutostart
  if ([string]::IsNullOrWhiteSpace($createResult)) {
    Write-Status "OK" "  Windows Scheduled Task installed: $ScheduledTaskName"
    return $true
  }
  Write-Status "NOTE" "  Could not create Windows Scheduled Task: $createResult"
  return Install-StartupFolderCommand
}

function Restart-CardHelpers {
  Invoke-Step "restart card helper" { & (Join-Path $BinDir "symphony-trello.ps1") card-helper start --all --config-dir $ConfigDir --state-home $StateHome }
  $script:CardHelperStopped = $false
}

function Stop-WithoutCardHelper([string]$RecoveryCommand) {
  Clear-RestartRecord
  Unlock-AppUpdate
  [Console]::Error.WriteLine("")
  [Console]::Error.WriteLine("The managed workers were started, but the card helper was not, so symphony-trello card commands are unavailable.")
  [Console]::Error.WriteLine("Fix the problem above, then run: $InstalledCommand $RecoveryCommand")
  exit $CardHelperNotStartedExitCode
}

# Repeats a restart that failed before the workers were started, because start --all can have started
# the helper of the selected manifest in the meantime.
function Resume-FailedCardHelperRestart {
  if (-not $CardHelperRestartFailed) { return }
  try {
    Restart-CardHelpers
  } catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    Stop-WithoutCardHelper "card-helper start --all"
  }
}

function Start-ManagedWorkers {
  if ($NoOnboard -and $RestartWorkflows.Count -eq 0) {
    Write-Status "SKIP" "  Managed workers: all of them were stopped before the update"
    return
  }
  if (-not (Enable-WindowsAutostart)) {
    Write-Status "NOTE" "  Autostart was not configured. After reboot or login, run: $InstalledCommand start --all"
  }
  if (Test-SomeWorkersStayStopped) {
    # start --all would also start the boards that were stopped before the update.
    if ($DryRun) {
      foreach ($workflow in $RestartWorkflows) {
        Write-Status "WOULD" " run: $BinDir\symphony-trello.ps1 start --workflow $workflow"
      }
      return
    }
    $cardHelperStarted = Start-Workers $RestartWorkflows
    Write-Status "OK" "  Managed workers started"
    Write-Status "NOTE" "  Boards that were stopped before the update stay stopped."
    # A pending second helper restart decides the result, so do not stop before it.
    if (-not $cardHelperStarted -and -not $CardHelperRestartFailed) {
      Stop-WithoutCardHelper "card-helper start"
    }
    return
  }
  if ($DryRun) {
    Write-Status "WOULD" " run: $BinDir\symphony-trello.ps1 start --all"
    return
  }
  try {
    Invoke-Step "$BinDir\symphony-trello.ps1 start --all" { & (Join-Path $BinDir "symphony-trello.ps1") start --all }
  } catch {
    if ($global:LASTEXITCODE -ne $CardHelperNotStartedExitCode) { throw }
    # A pending second helper restart decides the result, so do not stop before it.
    if (-not $CardHelperRestartFailed) {
      Write-Status "OK" "  Managed workers started"
      Stop-WithoutCardHelper "card-helper start"
    }
  }
  Write-Status "OK" "  Managed workers started"
}

function Test-Command([string]$Name) {
  $null -ne (Get-Command $Name -ErrorAction SilentlyContinue)
}

function Test-Java25 {
  if (-not (Test-Command "java")) {
    return $false
  }
  if (-not (Test-Command "javac")) {
    return $false
  }
  $output = Invoke-NativeCommand { & java -version } | Out-String
  $javacOutput = Invoke-NativeCommand { & javac -version } | Out-String
  return $output -match 'version "([0-9]+)' -and [int]$Matches[1] -ge 25 -and $javacOutput -match 'javac ([0-9]+)' -and [int]$Matches[1] -ge 25
}

function Test-PathContains([string]$Directory, [string]$PathValue = $env:PATH) {
  $separator = [System.IO.Path]::PathSeparator
  return ($PathValue -split [regex]::Escape($separator)) -contains $Directory
}

function Test-InteractiveInput {
  try {
    return [Environment]::UserInteractive -and (-not [Console]::IsInputRedirected)
  } catch {
    return $false
  }
}

function Offer-InstallerTutorial {
  # Installation is complete; optional tutorial cancellation must not report a failed worker phase.
  $script:InstallerPhaseTitle = ""
  if ($DryRun -or -not (Test-InteractiveInput) -or [Console]::IsOutputRedirected) {
    return
  }
  try {
    Invoke-VisibleStep "$BinDir\symphony-trello.ps1 tutorial --offer" {
      & (Join-Path $BinDir "symphony-trello.ps1") tutorial --offer
    }
  } catch {
    Write-Status "NOTE" "  Installation is complete. Start the tutorial again with: $InstalledCommand tutorial"
  }
}

function Get-UserPathValue {
  $value = [Environment]::GetEnvironmentVariable("Path", "User")
  if ($null -eq $value) {
    return ""
  }
  return $value
}

function Write-PathSetupInstructions {
  Write-Status "NOTE" "  $BinDir is not on PATH for this PowerShell session."
  Write-Host "        Future PowerShell windows can run symphony-trello after this directory is in the current user PATH:"
  Write-Host "        $BinDir"
}

function Add-BinDirToUserPath {
  $userPath = Get-UserPathValue
  if (Test-PathContains $BinDir $userPath) {
    return
  }
  if ($DryRun) {
    Write-Status "WOULD" " add $BinDir to the current user PATH."
    return
  }
  $separator = [System.IO.Path]::PathSeparator
  $newPath = if ([string]::IsNullOrWhiteSpace($userPath)) { $BinDir } else { "$BinDir$separator$userPath" }
  try {
    [Environment]::SetEnvironmentVariable("Path", $newPath, "User")
    Add-PathPrefix $BinDir
    Write-Status "OK" "  Added $BinDir to the current user PATH."
  } catch {
    Write-Status "NOTE" "  Could not update the current user PATH."
    Write-PathSetupInstructions
  }
}

function Offer-PathSetup {
  if (Test-PathContains $BinDir $OriginalPath) {
    return
  }
  if ($NoUpdatePath) {
    Write-PathSetupInstructions
    return
  }
  Add-BinDirToUserPath
}

function Add-PathPrefix([string]$Directory) {
  if (-not (Test-PathContains $Directory $env:PATH)) {
    $env:PATH = "$Directory$([System.IO.Path]::PathSeparator)$env:PATH"
  }
}

function Enable-ManagedCodexPath {
  $managedCodexCommands = @(
    (Join-Path $BinDir "codex.cmd"),
    (Join-Path $BinDir "codex.ps1"),
    (Join-Path $CodexNpmPrefix "codex.cmd"),
    (Join-Path $CodexNpmPrefix "codex.ps1"),
    (Join-Path $CodexNpmPrefix "bin\codex.cmd"),
    (Join-Path $CodexNpmPrefix "bin\codex.ps1")
  )
  if ($managedCodexCommands | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1) {
    Add-PathPrefix (Join-Path $CodexNpmPrefix "bin")
    Add-PathPrefix $CodexNpmPrefix
    Add-PathPrefix $BinDir
  }
}

function Test-CommandLineRunsWorkflow([string]$CommandLine, [string]$WorkflowPath) {
  # Java retains the recorded spelling; GetFullPath expands Windows short names.
  foreach ($candidate in @($WorkflowPath, [IO.Path]::GetFullPath($WorkflowPath))) {
    $workflow = [regex]::Escape($candidate.Replace('/', '\'))
    if ($CommandLine -match "(^|\s)(`"$workflow`"|$workflow)\s*$") {
      return $true
    }
  }
  return $false
}

# A record that holds no PID belongs to no process, so it counts as 0.
function Read-RecordedPid([string]$PidPath) {
  $managedPid = 0
  if ([int]::TryParse(([IO.File]::ReadAllText($PidPath)).Trim(), [ref]$managedPid) -and $managedPid -gt 0) {
    return $managedPid
  }
  return 0
}

# Says what runs under a recorded PID now: "Ended" for nothing, "Managed" for a worker of the selected
# configuration, "Unrelated" for a program that got the PID after the worker ended, and "Unknown" when
# that cannot be told. Throws for a worker of this app that belongs to another configuration.
function Get-PidOwnership([int]$ManagedPid) {
  if ($ManagedPid -le 0 -or -not (Get-Process -Id $ManagedPid -ErrorAction SilentlyContinue)) {
    return "Ended"
  }
  # Non-Windows parity tests cannot inspect Win32 command lines. Preserve live records there.
  if (-not (Test-WindowsPlatform)) {
    return "Unknown"
  }
  $process = Get-CimInstance Win32_Process -Filter "ProcessId = $ManagedPid" -ErrorAction Stop
  if (-not $process) {
    return "Ended"
  }
  if (-not $process.CommandLine) {
    # Windows hides the command line of other accounts and of protected processes, but not the name.
    if ($process.Name -and $process.Name -ne "java.exe") {
      return "Unrelated"
    }
    return "Unknown"
  }
  $marker = [regex]::Escape("-Dsymphony.trello.managed.app_home=$Prefix")
  $jar = [regex]::Escape((Join-Path $Prefix "target\quarkus-app\quarkus-run.jar"))
  if (-not (($process.CommandLine -match "(^|\s)`"?$marker`"?(\s|$)") -and
      ($process.CommandLine -match "(^|\s)`"?$jar`"?(\s|$)"))) {
    # A worker of another app is not a program that merely got the PID.
    if ($process.CommandLine -match "-Dsymphony\.trello\.managed\.app_home=") {
      return "Unknown"
    }
    return "Unrelated"
  }
  # A shared application prefix does not establish which configuration will restart this worker.
  if (Test-Path -LiteralPath $ConnectedBoardsPath -PathType Leaf) {
    $manifest = Get-Content -LiteralPath $ConnectedBoardsPath -Raw -Encoding UTF8 | ConvertFrom-Json -ErrorAction Stop
    foreach ($board in $manifest.boards) {
      if (-not [string]::IsNullOrWhiteSpace($board.workflowPath) -and
          (Test-CommandLineRunsWorkflow $process.CommandLine $board.workflowPath)) {
        return "Managed"
      }
    }
  }
  throw "cannot migrate managed worker state: a live worker (process $ManagedPid) runs a workflow outside the selected configuration's connected boards; stop it with symphony-trello stop --workflow, with the same path and --config-dir that started it, before retrying"
}

function Test-LegacyPidOwnership([string]$PidPath) {
  return @("Ended", "Managed") -contains (Get-PidOwnership (Read-RecordedPid $PidPath))
}

function Get-UnknownProcessAdvice([string]$PidPath) {
  return "cannot tell whether process $(Read-RecordedPid $PidPath) is a worker of this app; check that process, and if it is no worker, delete its record, then rerun the installer: $PidPath"
}

function Test-LivePidFile([string]$PidPath) {
  $managedPid = Read-RecordedPid $PidPath
  return $managedPid -gt 0 -and [bool](Get-Process -Id $managedPid -ErrorAction SilentlyContinue)
}

function Get-ManagedPidFiles([string]$StateRoot) {
  if (-not (Test-Path -LiteralPath $StateRoot -PathType Container)) {
    return @()
  }
  $legacyRoot = Join-Path (Split-Path -Parent $ConfigDir) "state"
  $privateState = -not [IO.Path]::GetFullPath($StateRoot).Equals(
    [IO.Path]::GetFullPath($legacyRoot), [System.StringComparison]::OrdinalIgnoreCase)
  return @(Get-ChildItem -LiteralPath $StateRoot -Filter "*.pid" -File -ErrorAction Stop |
    Where-Object {
      if ($privateState) {
        # Even the configured root can be shared with another configuration.
        [void](Test-LegacyPidOwnership $_.FullName)
        return $true
      }
      $_.Name -cmatch '^.+\.[0-9a-f]{12}\.pid$' -and (Test-LegacyPidOwnership $_.FullName)
    })
}

function Get-ManagedPidFile([string]$StateRoot) {
  return Get-ManagedPidFiles $StateRoot | Select-Object -First 1
}

# Without connected boards, every version of the command stops exactly the workers whose PID files it
# finds. Copies in an empty state home therefore limit it to the workers that this update recorded, and
# keep it away from shared state. A worker that starts later keeps running, and the check before the
# replacement refuses it.
function Stop-ManagedWorkersInRoot([string]$StateRoot) {
  $temporaryRoot = Join-Path ([IO.Path]::GetTempPath()) ([System.Guid]::NewGuid().ToString("N"))
  $temporaryConfig = Join-Path $temporaryRoot "config"
  $temporaryState = Join-Path $temporaryRoot "state"
  $originals = @{}
  $manifest = $env:SYMPHONY_TRELLO_MANIFEST
  try {
    New-Item -ItemType Directory -Path $temporaryConfig, $temporaryState | Out-Null
    foreach ($pidFile in Get-ManagedPidFiles $StateRoot) {
      if (-not (Test-UpdateStopsPidFile $StateRoot $pidFile.FullName)) { continue }
      if ((Get-PidOwnership (Read-RecordedPid $pidFile.FullName)) -eq "Unrelated") {
        # The worker ended and another program got its PID. Nothing may stop that program.
        Remove-Item -LiteralPath $pidFile.FullName -Force
        continue
      }
      $originals[$pidFile.FullName] = [IO.File]::ReadAllBytes($pidFile.FullName)
      [IO.File]::WriteAllBytes((Join-Path $temporaryState $pidFile.Name), $originals[$pidFile.FullName])
    }
    if ($originals.Count -eq 0) { return }
    foreach ($copy in Get-ChildItem -LiteralPath $temporaryState -File) {
      if (-not (Test-LegacyPidOwnership $copy.FullName)) {
        throw "cannot stop managed workers: $(Get-UnknownProcessAdvice (Join-Path $StateRoot $copy.Name))"
      }
    }
    $env:SYMPHONY_TRELLO_MANIFEST = $null
    Invoke-Step "$BinDir\symphony-trello.ps1 stop managed workers" {
      & (Join-Path $BinDir "symphony-trello.ps1") stop --config-dir $temporaryConfig --state-home $temporaryState
    }
    foreach ($original in $originals.Keys) {
      $remaining = Join-Path $temporaryState ([IO.Path]::GetFileName($original))
      if (Test-Path -LiteralPath $remaining) {
        throw "cannot stop managed workers: stop left a PID record; inspect the state directory before retrying: $StateRoot"
      }
      $recorded = Test-Path -LiteralPath $original -PathType Leaf
      if ($recorded -and
          [Convert]::ToBase64String([IO.File]::ReadAllBytes($original)) -cne [Convert]::ToBase64String($originals[$original])) {
        throw "cannot stop managed workers: a managed worker started during this update; rerun the installer to include it"
      }
      $managedPid = 0
      if ([int]::TryParse([Text.Encoding]::ASCII.GetString($originals[$original]).Trim(), [ref]$managedPid) -and
          @("Managed", "Unknown") -contains (Get-PidOwnership $managedPid)) {
        throw "cannot stop managed workers: worker $managedPid is still running after stop; inspect its logs before retrying"
      }
      if ($recorded) { Remove-Item -LiteralPath $original -Force }
    }
  } finally {
    $env:SYMPHONY_TRELLO_MANIFEST = $manifest
    if (Test-Path -LiteralPath $temporaryRoot) {
      Remove-Item -LiteralPath $temporaryRoot -Recurse -Force
    }
  }
}

function Test-UpdateStopsPidFile([string]$StateRoot, [string]$PidPath) {
  if ($UpdatePidFiles -contains $PidPath) {
    return $true
  }
  # The migration of the legacy directory also removes the records of ended workers.
  $legacyRoot = Join-Path (Split-Path -Parent $ConfigDir) "state"
  return [IO.Path]::GetFullPath($StateRoot).Equals(
    [IO.Path]::GetFullPath($legacyRoot), [System.StringComparison]::OrdinalIgnoreCase) -and -not (Test-LivePidFile $PidPath)
}

# Prompts and downloads since the plan check give another configuration time to start a worker, so
# every root's ownership is checked again before any worker stops.
function Stop-ManagedWorkersForUpdate([string[]]$StateRoots) {
  foreach ($stateRoot in $StateRoots) {
    [void](Get-ManagedPidFiles $stateRoot)
  }
  foreach ($stateRoot in $StateRoots) {
    Stop-ManagedWorkersInRoot $stateRoot
  }
}

function Get-ManagedStateRootsWithPid {
  $roots = @()
  if (Get-ManagedPidFile $StateHome) {
    $roots += $StateHome
  }
  $legacyStateHome = Join-Path (Split-Path -Parent $ConfigDir) "state"
  if (-not $legacyStateHome.Equals($StateHome, [System.StringComparison]::OrdinalIgnoreCase) -and
      (Get-ManagedPidFile $legacyStateHome)) {
    $roots += $legacyStateHome
  }
  return $roots
}

function Test-LiveCardHelperPid {
  $separators = @([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  $requestsHome = $StateHome.TrimEnd($separators) + "-card-requests"
  foreach ($directory in @(Get-ChildItem -LiteralPath $requestsHome -Filter "*-replies" -Directory -ErrorAction SilentlyContinue)) {
    if ($directory.Attributes -band [IO.FileAttributes]::ReparsePoint) { continue }
    $readyPath = Join-Path $directory.FullName "ready.json"
    $readyFile = Get-Item -LiteralPath $readyPath -ErrorAction SilentlyContinue
    if (-not $readyFile -or $readyFile.PSIsContainer -or $readyFile.Length -gt 1024 -or
        ($readyFile.Attributes -band [IO.FileAttributes]::ReparsePoint)) { continue }
    try {
      $ready = Get-Content -LiteralPath $readyPath -Raw | ConvertFrom-Json -ErrorAction Stop
      $helperPid = 0
      if ([int]::TryParse([string]$ready.pid, [ref]$helperPid) -and $helperPid -gt 0 -and
          (Get-Process -Id $helperPid -ErrorAction SilentlyContinue)) { return $true }
    } catch { continue }
  }
  return $false
}

# Version 1.2.0 answers an unknown command with status 0 and the help of symphony-trello itself.
function Test-LauncherKnowsCardHelper {
  $launcher = Join-Path $BinDir "symphony-trello.ps1"
  if (-not (Test-Path -LiteralPath $launcher -PathType Leaf)) {
    return $false
  }
  try {
    $help = (& $launcher card-helper --help) -join "`n"
  } catch {
    return $false
  }
  return $LASTEXITCODE -eq 0 -and $help -match '(?m)^Usage:.* card-helper(\s|$)'
}

function ConvertTo-PowerShellLiteral([string]$Value) {
  return "'" + ($Value -replace "'", "''") + "'"
}

function Get-PlatformLabel {
  if (-not (Test-WindowsPlatform)) {
    if ($env:SYMPHONY_TRELLO_ALLOW_NON_WINDOWS_PWSH_FOR_TEST -eq "1") {
      return "Non-Windows PowerShell test runtime"
    }
    throw "install.ps1 supports Windows PowerShell setup only. On Linux, macOS, or WSL2, use install.sh."
  }
  $architecture = [System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString().ToLowerInvariant()
  if ($architecture -eq "x64") {
    return "Windows amd64"
  }
  if ($architecture -eq "arm64") {
    return "Windows arm64 (best effort)"
  }
  throw "Unsupported platform: Windows $architecture. Supported Windows platforms: amd64, with arm64 best-effort."
}

function Read-YesNo([string]$Prompt) {
  $answer = Read-Host $Prompt
  return $answer -match '^[Yy]'
}

function Get-WingetPackageCommand([string]$Package) {
  if (-not (Test-Command "winget")) {
    return ""
  }
  switch ($Package) {
    "git" { return "winget install --id Git.Git --source winget" }
    "java" { return "winget install --id Azul.Zulu.25.JDK --source winget" }
    "node" { return "winget install --id OpenJS.NodeJS.LTS --source winget" }
    "gh" { return "winget install --id GitHub.cli --source winget" }
    default { return "" }
  }
}

function Install-PackageOrExit([string]$Label, [string]$Package, [string]$Fallback) {
  $command = Get-WingetPackageCommand $Package
  if (-not $command) {
    throw "$Label is required.`n$Fallback`nThen rerun this installer."
  }
  Write-Host
  Write-Host "$Label is missing."
  Write-Host "Proposed install command:"
  Write-Host "  $command"
  if (-not (Read-YesNo "Run this command now? [y/N]")) {
    throw "$Fallback`nThen rerun this installer."
  }
  Invoke-VisibleStep $command { Invoke-Expression $command }
}

function Assert-AvailableAfterInstall([scriptblock]$Check, [string]$Label, [string]$Fix) {
  if (-not (& $Check)) {
    throw "$Label was installed, but it is not available in this PowerShell session.`n$Fix`nThen rerun this installer."
  }
  Write-Status "OK" "  $Label installed"
}

function Test-CodexAuthenticated {
  if (-not (Test-Command "codex")) {
    return $false
  }
  Invoke-NativeCommand { & codex login status } | Out-Null
  return $LASTEXITCODE -eq 0
}

function Get-CodexInstallPlan {
  $nodeStatus = if (Test-Command "npm") { "yes" } else { "no" }
  return "Symphony-managed npm at $CodexNpmPrefix (Node.js/npm installed: $nodeStatus)"
}

function Get-CodexNpmInstallCommand {
  return "npm install --global --prefix $(ConvertTo-PowerShellLiteral $CodexNpmPrefix) @openai/codex"
}

function Write-CodexNpmInstallPlan {
  Write-Host "Install Codex CLI with Symphony-managed npm."
  Write-Host "  Install location: $CodexNpmPrefix"
  Write-Host "  Command link: $(Join-Path $BinDir 'codex.cmd')"
  Write-Host "This keeps system-wide npm packages unchanged."
  if (-not (Test-Command "npm")) {
    $nodeCommand = Get-WingetPackageCommand "node"
    if (-not $nodeCommand) {
      throw "Automatic Node.js/npm install requires the Windows Package Manager.`nInstall Node.js with npm from https://nodejs.org/ or the Windows Package Manager.`nThen rerun this installer."
    }
    Write-Host "  Node.js/npm install: $nodeCommand"
  }
  Write-Host "  Codex CLI install: $(Get-CodexNpmInstallCommand)"
}

function Install-CodexWithUserLocalNpm {
  if (-not (Test-Command "npm")) {
    $nodeCommand = Get-WingetPackageCommand "node"
    if (-not $nodeCommand) {
      throw "Automatic Node.js/npm install requires the Windows Package Manager.`nInstall Node.js with npm from https://nodejs.org/ or the Windows Package Manager.`nThen rerun this installer."
    }
    Invoke-VisibleStep $nodeCommand { Invoke-Expression $nodeCommand }
    Assert-AvailableAfterInstall { Test-Command "npm" } "Node.js/npm" "Open a new PowerShell window with npm on PATH."
  }
  Invoke-VisibleStep (Get-CodexNpmInstallCommand) {
    & npm install --global --prefix $CodexNpmPrefix "@openai/codex"
  }
  Invoke-Step "make Codex CLI available from $BinDir" {
    New-Item -ItemType Directory -Force -Path $BinDir | Out-Null
    $codexNpmPrefixLiteral = ConvertTo-PowerShellLiteral $CodexNpmPrefix
    $codexNpmPrefixBase64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($CodexNpmPrefix))
    @"
@echo off
node -e "const p=require('node:path');const root=p.join(Buffer.from('$codexNpmPrefixBase64','base64').toString('utf8'),'node_modules','@openai','codex');const bin=require(p.join(root,'package.json')).bin;const entry=p.resolve(root,typeof bin==='string'?bin:bin.codex);process.argv.splice(1,0,entry);import(require('node:url').pathToFileURL(entry).href);" -- %*
"@ | Set-Content -Encoding ASCII -LiteralPath (Join-Path $BinDir "codex.cmd")
    @"
`$CodexNpmPrefix = $codexNpmPrefixLiteral
`$CodexCommand = Join-Path `$CodexNpmPrefix "codex.ps1"
if (-not (Test-Path -LiteralPath `$CodexCommand)) {
  `$CodexCommand = Join-Path `$CodexNpmPrefix "bin\codex.ps1"
}
& `$CodexCommand @args
exit `$LASTEXITCODE
"@ | Write-PowerShellScript -Path (Join-Path $BinDir "codex.ps1")
  }
  $env:PATH = "$BinDir;$CodexNpmPrefix;$CodexNpmPrefix\bin;$env:PATH"
}

function Install-CodexOrExit {
  if (Test-CodexAuthenticated) {
    return
  }
  if (Test-Command "codex") {
    return
  }
  Write-Host
  if (Test-Command "npm") {
    Write-Host "Codex CLI is missing."
  } else {
    Write-Host "Codex CLI is missing and needs Node.js with npm."
  }
  Write-CodexNpmInstallPlan
  if (-not (Read-YesNo "Run now? [y/N]")) {
    throw "Install Codex CLI, then rerun this installer.`nThe installer will help you log in after it finds Codex CLI."
  }
  Install-CodexWithUserLocalNpm
  Assert-AvailableAfterInstall { Test-Command "codex" } "Codex CLI" "Open a new PowerShell window with the Symphony bin directory on PATH."
}

function Ensure-Prerequisites {
  if ($InstallSource -eq "source-checkout" -and -not (Test-Command "git")) {
    Install-PackageOrExit "Git" "git" "Install Git from https://git-scm.com/download/win or the Windows Package Manager."
    Assert-AvailableAfterInstall { Test-Command "git" } "Git" "Open a new PowerShell window with Git on PATH."
  }
  if (-not (Test-Java25)) {
    Install-PackageOrExit "Java 25+ JDK" "java" "Install a Java 25 or newer JDK with javac, then make java and javac available on PATH."
    Assert-AvailableAfterInstall { Test-Java25 } "Java 25+ JDK" "Open a new PowerShell window with java and javac on PATH."
  }
  if (-not $NoOnboard) {
    Install-CodexOrExit
  }
}

function Write-DryRunPrerequisitePlan {
  if ($InstallSource -eq "source-checkout" -and -not (Test-Command "git")) {
    $command = Get-WingetPackageCommand "git"
    Write-Status "WOULD" " offer to install Git$(if ($command) { " with: $command" })"
  }
  if (-not (Test-Java25)) {
    $command = Get-WingetPackageCommand "java"
    Write-Status "WOULD" " offer to install Java 25+ JDK$(if ($command) { " with: $command" })"
  }
  if ((-not $NoOnboard) -and (-not (Test-Command "codex"))) {
    $nodeStatus = if (Test-Command "npm") { "yes" } else { "no" }
    Write-Status "WOULD" " offer to install Codex CLI with Symphony-managed npm:"
    Write-Host "          Install location: $CodexNpmPrefix"
    Write-Host "          Command link: $(Join-Path $BinDir 'codex.cmd')"
    Write-Host "          Node.js/npm installed: $nodeStatus"
  }
}

function Assert-ExistingCheckoutSafe {
  if (Test-Path -LiteralPath (Join-Path $Prefix ".symphony-trello-install")) {
    return
  }
  $originUrl = ""
  try {
    $originUrl = Invoke-NativeCommand { & git -C $Prefix remote get-url origin 2>$null }
    if ($LASTEXITCODE -ne 0) {
      $originUrl = ""
    }
  } catch {
    $originUrl = ""
  }
  if ($originUrl -eq $Repo) {
    return
  }
  $displayRepo = Format-RepositoryForOutput $Repo
  throw "Refusing to update existing Git checkout without Symphony installer marker:`n  $Prefix`nUse a dedicated app checkout path, or pass a checkout whose origin remote is:`n  $displayRepo"
}

function Assert-ExistingAppSafe {
  if ((-not (Test-Path -LiteralPath $Prefix)) -or (Test-Path -LiteralPath (Join-Path $Prefix ".symphony-trello-install"))) {
    return
  }
  throw "Refusing to replace existing app directory without Symphony installer marker:`n  $Prefix`nUse a dedicated app install path or remove the directory manually after backing up anything important."
}

function Test-SourceName([string]$Name, [string]$Pattern, [bool]$IgnoreCase) {
  if ($IgnoreCase) {
    return $Name -like $Pattern
  }
  return $Name -clike $Pattern
}

function Test-CheckoutCaseFolding {
  $gitEntries = @(Get-ChildItem -LiteralPath $Prefix -Force | Where-Object { $_.Name -ieq ".git" })
  if ($gitEntries.Count -eq 0) {
    throw 'cannot inspect source build inputs ".git": expected a readable checkout directory'
  }
  if ($gitEntries.Count -gt 1) {
    return $false
  }
  $alternate = if ($gitEntries[0].Name -ceq ".GIT") { ".git" } else { ".GIT" }
  return Test-Path -LiteralPath (Join-Path $Prefix $alternate)
}

function Test-SourceInputLink([IO.FileSystemInfo]$Item) {
  return ($Item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0
}

function Get-RelativeSourceInput([string]$Path) {
  return $Path.Substring($Prefix.Length).TrimStart([char[]]@('\', '/')).Replace([IO.Path]::DirectorySeparatorChar, [char]'/')
}

function Get-RecursiveSourceInputs([IO.FileSystemInfo]$Root, [bool]$IgnoreCase) {
  $pending = [Collections.Generic.Stack[IO.FileSystemInfo]]::new()
  $pending.Push($Root)
  while ($pending.Count -gt 0) {
    $entry = $pending.Pop()
    $relative = Get-RelativeSourceInput $entry.FullName
    if ((Test-SourceName $relative ".mvn/wrapper/dists" $IgnoreCase) -or
        (Test-SourceName $relative ".mvn/wrapper/maven-wrapper.jar" $IgnoreCase)) {
      continue
    }
    if ((Test-SourceInputLink $entry) -or -not $entry.PSIsContainer) {
      $entry.FullName
    } else {
      foreach ($child in Get-ChildItem -LiteralPath $entry.FullName -Force) {
        $pending.Push($child)
      }
    }
  }
}

function Get-BundledSkillInputs([IO.FileSystemInfo]$Skills) {
  if (Test-SourceInputLink $Skills) {
    $Skills.FullName
    return
  }
  if (-not $Skills.PSIsContainer) {
    return
  }
  # Maven's resource patterns remain case-sensitive on a folding filesystem.
  foreach ($skill in Get-ChildItem -LiteralPath $Skills.FullName -Directory -Force) {
    if ($skill.Name -clike "tessl__*" -or $skill.Name -clike "tessl:*") {
      continue
    }
    if (Test-SourceInputLink $skill) {
      $skill.FullName
      continue
    }
    foreach ($resource in Get-ChildItem -LiteralPath $skill.FullName -Force) {
      if ($resource.Name -ceq "SKILL.md" -and ((Test-SourceInputLink $resource) -or -not $resource.PSIsContainer)) {
        $resource.FullName
      }
    }
  }
}

function Get-SourceBuildInputs([bool]$IgnoreCase) {
  foreach ($entry in Get-ChildItem -LiteralPath $Prefix -Force) {
    if ((Test-SourceName $entry.Name "src" $IgnoreCase) -or (Test-SourceName $entry.Name ".mvn" $IgnoreCase)) {
      Get-RecursiveSourceInputs $entry $IgnoreCase
    } elseif (Test-SourceName $entry.Name "oss-fuzz" $IgnoreCase) {
      if (Test-SourceInputLink $entry) {
        $entry.FullName
      } elseif ($entry.PSIsContainer) {
        foreach ($child in Get-ChildItem -LiteralPath $entry.FullName -Force) {
          if (Test-SourceName $child.Name "corpora" $IgnoreCase) {
            Get-RecursiveSourceInputs $child $IgnoreCase
          }
        }
      }
    } elseif (Test-SourceName $entry.Name ".codex" $IgnoreCase) {
      if (Test-SourceInputLink $entry) {
        $entry.FullName
      } elseif ($entry.PSIsContainer) {
        foreach ($child in Get-ChildItem -LiteralPath $entry.FullName -Force) {
          if (Test-SourceName $child.Name "skills" $IgnoreCase) {
            Get-BundledSkillInputs $child
          }
        }
      }
    } elseif (Test-SourceName $entry.Name "config" $IgnoreCase) {
      if (Test-SourceInputLink $entry) {
        $entry.FullName
      } elseif ($entry.PSIsContainer) {
        foreach ($child in Get-ChildItem -LiteralPath $entry.FullName -Force) {
          if ((Test-SourceName $child.Name "application*.properties" $IgnoreCase) -and
              ((Test-SourceInputLink $child) -or -not $child.PSIsContainer)) {
            $child.FullName
          }
        }
      }
    } elseif ((Test-SourceName $entry.Name ".env" $IgnoreCase) -or (Test-SourceName $entry.Name ".env-*" $IgnoreCase)) {
      if ((Test-SourceInputLink $entry) -or -not $entry.PSIsContainer) {
        $entry.FullName
      }
    }
  }
}

function Assert-SourceInputBatch([string[]]$Paths) {
  Invoke-NativeCommand { & git --literal-pathspecs -C $Prefix ls-files --error-unmatch -- @Paths } | Out-Null
  if ($LASTEXITCODE -ne 0) {
    throw 'cannot update source checkout "build inputs": source checkout has untracked build inputs or unrecorded case-only renames; move local additions outside the app checkout or restore recorded file casing before retrying; ignored files are included and no local files were removed'
  }
}

function Assert-SourceBuildInputsTracked {
  $ignoreCase = Test-CheckoutCaseFolding
  $inputs = @(Get-SourceBuildInputs $ignoreCase)
  $batch = [Collections.Generic.List[string]]::new()
  $batchChars = 0
  $maxBatchChars = 8192
  foreach ($inputPath in $inputs) {
    $relative = Get-RelativeSourceInput $inputPath
    $batch.Add($relative)
    $batchChars += $relative.Length + 1
    if ($batchChars -ge $maxBatchChars) {
      Assert-SourceInputBatch $batch.ToArray()
      $batch.Clear()
      $batchChars = 0
    }
  }
  if ($batch.Count -gt 0) {
    Assert-SourceInputBatch $batch.ToArray()
  }
}

function Prepare-SourceCheckout {
  if (Test-Path -LiteralPath (Join-Path $Prefix ".git")) {
    $script:UpdatingCheckout = $true
    Assert-ExistingCheckoutSafe
    $indexFlags = @(& git -C $Prefix ls-files -v)
    if ($LASTEXITCODE -ne 0) {
      throw "cannot inspect source checkout index flags: check the repository before rerunning the installer"
    }
    if ($indexFlags -cmatch '^[a-zS] ') {
      throw "cannot update source checkout: tracked files use assume-unchanged or skip-worktree. Clear those index flags, disable sparse checkout if enabled, then save or restore local edits before rerunning the installer."
    }
    $localChanges = @(& git -C $Prefix status --porcelain --untracked-files=no)
    if ($LASTEXITCODE -ne 0) {
      throw "cannot inspect source checkout: check the repository before rerunning the installer"
    }
    if ($localChanges.Count -gt 0) {
      throw "cannot update source checkout: source checkout has local changes. Commit tracked changes on a separate branch, or save a patch and restore the files, before rerunning the installer."
    }
    Assert-SourceBuildInputsTracked
  } else {
    Assert-ExistingAppSafe
  }
  # Beside the app the finished build only needs renaming. Short names keep deep paths within the
  # 260 characters that Windows PowerShell 5.1 handles.
  $checkoutParent = Split-Path $Prefix
  New-Item -ItemType Directory -Force -Path $checkoutParent | Out-Null
  $checkoutName = ".symphony-source-" + [Guid]::NewGuid().ToString("N").Substring(0, 8)
  $script:SourceCheckout = Join-Path $checkoutParent $checkoutName
  try {
    New-Item -ItemType Directory -Path $SourceCheckout -ErrorAction Stop | Out-Null
  } catch {
    if (-not $UpdatingCheckout) {
      throw
    }
    # An app directory in a folder that accepts no new entries can still be updated.
    $script:SourceCheckout = Join-Path ([IO.Path]::GetTempPath()) $checkoutName
  }
  $displayRepo = Format-RepositoryForOutput $Repo
  Invoke-Step "git clone -q --no-checkout $displayRepo $SourceCheckout" {
    & git clone -q --no-checkout $Repo $SourceCheckout
  }
  & git -C $SourceCheckout show-ref --verify --quiet "refs/remotes/origin/$Ref"
  $script:SourceBranch = $LASTEXITCODE -eq 0
  $revision = if ($SourceBranch) { "refs/remotes/origin/$Ref" } else { $Ref }
  $script:SourceCommit = & git -C $SourceCheckout rev-parse --verify "$revision^{commit}"
  if ($LASTEXITCODE -ne 0) {
    throw "cannot resolve source ref: choose a branch, tag, or commit and rerun the installer"
  }
  # PowerShell decodes native Git stdout with Console.OutputEncoding, not $OutputEncoding.
  $previousConsoleEncoding = [Console]::OutputEncoding
  try {
    [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
    $pom = & git -C $SourceCheckout show "${SourceCommit}:pom.xml"
    $pomExitCode = $LASTEXITCODE
  } finally {
    [Console]::OutputEncoding = $previousConsoleEncoding
  }
  if ($pomExitCode -ne 0) {
    throw "cannot read source pom.xml: choose a Symphony source ref and rerun the installer"
  }
  # Read only the root project version. Dependencies and parents identify other artifacts.
  $settings = [System.Xml.XmlReaderSettings]::new()
  $settings.DtdProcessing = [System.Xml.DtdProcessing]::Prohibit
  $pomText = $pom -join "`n"
  if ($pomText.Length -gt 0 -and $pomText[0] -eq [char]0xFEFF) {
    $pomText = $pomText.Substring(1)
  }
  $reader = [System.Xml.XmlReader]::Create([IO.StringReader]::new($pomText), $settings)
  try {
    $document = [System.Xml.XmlDocument]::new()
    $document.XmlResolver = $null
    $document.Load($reader)
  } finally {
    $reader.Dispose()
  }
  $versions = $document.SelectNodes("/*[local-name()='project']/*[local-name()='version']")
  if ($versions.Count -ne 1 -or -not (Test-SymphonyVersion $versions[0].InnerText.Trim())) {
    throw "cannot read source project/version: expected an explicit semantic version in the root pom.xml Choose a source ref with a resolved project version, then rerun the installer."
  }
  $script:Version = $versions[0].InnerText.Trim()
  if ($UpdatingCheckout) {
    Assert-SourceCheckoutTargetApplies
  }
}

# Git before 2.34 reads only per-directory .gitignore files in read-tree, while git checkout also
# replaces files ignored through .git/info/exclude or core.excludesFile. A refusal over such a path
# proves no collision, so the checkout after the worker stop decides, as it did before preflight.
function Test-CheckoutCollisionIgnored([string]$Kind, [string]$Path) {
  if ($Kind -eq "directory") {
    $untracked = @(Invoke-NativeCommand { & git --literal-pathspecs -C $Prefix ls-files --others --exclude-standard -- $Path 2>$null })
    return ($LASTEXITCODE -eq 0) -and ($untracked.Count -eq 0)
  }
  Invoke-NativeCommand { & git -C $Prefix check-ignore -q -- $Path } | Out-Null
  return $LASTEXITCODE -eq 0
}

# Git reads this environment variable as a path list, with C-style quoting for each entry.
function ConvertTo-GitObjectDirectoryEntry([string]$Path) {
  $escaped = $Path.Replace('\', '\\').Replace('"', '\"').Replace("`a", '\a').Replace("`b", '\b').Replace("`t", '\t').Replace("`n", '\n').Replace([string][char]11, '\v').Replace("`f", '\f').Replace("`r", '\r')
  return '"' + $escaped + '"'
}

function Assert-SourceCheckoutTargetApplies {
  $trees = @($SourceCommit)
  # A checkout without commits switches from no tree, so Git checks the target tree alone.
  Invoke-NativeCommand { & git -C $Prefix rev-parse --verify -q HEAD } | Out-Null
  if ($LASTEXITCODE -eq 0) {
    $trees = @("HEAD", $SourceCommit)
  }
  # A dry-run merge makes the same overwrite checks as the later git checkout, including its
  # permission to replace ignored files. Reading objects from the staged clone keeps the installed
  # checkout unchanged until workers have stopped. LC_ALL=C keeps the refusal text parseable.
  $previousAlternates = $env:GIT_ALTERNATE_OBJECT_DIRECTORIES
  $previousLocale = $env:LC_ALL
  $env:GIT_ALTERNATE_OBJECT_DIRECTORIES = ConvertTo-GitObjectDirectoryEntry (Join-Path (Join-Path $SourceCheckout ".git") "objects")
  if ($previousAlternates) {
    $env:GIT_ALTERNATE_OBJECT_DIRECTORIES += [System.IO.Path]::PathSeparator + $previousAlternates
  }
  $env:LC_ALL = "C"
  try {
    $refusal = @(Invoke-NativeCommand { & git -C $Prefix read-tree -n -m -u --exclude-per-directory=.gitignore @trees })
    $applies = $LASTEXITCODE -eq 0
  } finally {
    $env:GIT_ALTERNATE_OBJECT_DIRECTORIES = $previousAlternates
    $env:LC_ALL = $previousLocale
  }
  if ($applies) {
    return
  }
  $gitLines = @($refusal | ForEach-Object { "  git: $_" })
  $kind = $null
  $path = $null
  $diagnostic = $refusal -join "`n"
  if ($diagnostic -cmatch '(?s)^error: Untracked working tree file ''(.+)'' would be (overwritten|removed) by merge\.$') {
    $kind = "file"
    $path = $Matches[1]
  } elseif ($diagnostic -cmatch '(?s)^error: Updating ''(.+)'' would lose untracked files in it$') {
    $kind = "directory"
    $path = $Matches[1]
  }
  if ($null -eq $kind) {
    $message = @('cannot check source checkout "local files": Git could not compare the requested version with the app checkout; fix the problem Git reports below, then rerun the installer; if Git names an index.lock file, make sure no other Git command runs in the app checkout before you delete that file; no local files were changed') + $gitLines
    throw ($message -join "`n")
  }
  if (Test-CheckoutCollisionIgnored $kind $path) {
    Write-Status "NOTE" "  This Git version cannot check ignored local files before workers stop; the checkout after the stop reports any collision. Git 2.34 or later checks this first."
    return
  }
  $message = @('cannot update source checkout "local files": the requested version would overwrite or remove an untracked local path; move or back up the path Git names below, and any other path a rerun reports, outside the app checkout before retrying; no local files were changed') + $gitLines
  throw ($message -join "`n")
}

function Set-CheckoutToSourceCommit([string]$Directory) {
  # Keep the checked commit even when the remote ref moves after preflight.
  if ($SourceBranch) {
    Invoke-Step "git -C $Directory checkout -q -B $Ref $SourceCommit" { & git -C $Directory checkout -q -B $Ref $SourceCommit }
  } else {
    Invoke-Step "git -C $Directory checkout -q --detach $SourceCommit" { & git -C $Directory checkout -q --detach $SourceCommit }
  }
}

# Builds the checked commit outside the installed app, so workers keep running until it succeeded.
function Initialize-StagedSourceApp {
  Set-CheckoutToSourceCommit $SourceCheckout
  Write-Status "OK" "  Source checked out"
  Invoke-Step "$SourceCheckout\mvnw.cmd -q -DskipTests clean package" {
    Push-Location -LiteralPath $SourceCheckout
    try {
      & (Join-Path $SourceCheckout "mvnw.cmd") -q -f (Join-Path $SourceCheckout "pom.xml") -DskipTests clean package
    } finally {
      Pop-Location
    }
  }
  $builtApp = Join-Path $SourceCheckout (Join-Path "target" "quarkus-app")
  if (-not (Test-Path -LiteralPath (Join-Path $builtApp "quarkus-run.jar") -PathType Leaf)) {
    throw "The source build did not create target/quarkus-app/quarkus-run.jar."
  }
  if ($UpdatingCheckout) {
    # An existing checkout keeps its local files, so only its runnable app is replaced.
    $script:LiveApp = $CheckoutApp
    $script:PreviousApp = $CheckoutPreviousApp
    $script:StagingDir = Join-Path (Split-Path $CheckoutApp) (".symphony-staging-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
    $script:StagedApp = Join-Path $StagingDir "quarkus-app"
    New-Item -ItemType Directory -Force -Path $StagingDir | Out-Null
    # Move-Item cannot move a directory to another volume, where the temporary directory can be.
    Invoke-Step "copy built app to $StagedApp" { Copy-Item -Recurse -LiteralPath $builtApp -Destination $StagedApp }
  } else {
    $script:StagedApp = $SourceCheckout
  }
  Write-Status "OK" "  App built with Maven wrapper"
}

function Update-ExistingCheckout {
  Invoke-Step "git -C $Prefix fetch -q $SourceCheckout $SourceCommit" {
    & git -C $Prefix fetch -q $SourceCheckout $SourceCommit
  }
  Set-CheckoutToSourceCommit $Prefix
}

# An update takes the installed app offline by renaming it, and puts it back when the update cannot
# finish. LiveApp is what the commands run, PreviousApp is where it waits, and StagedApp is the
# verified replacement. A checkout swaps only its build output. ADR 0166 explains the order.
function Initialize-AppSwapPaths {
  $script:ReleasePreviousApp = Join-Path (Split-Path $Prefix) ".$(Split-Path -Leaf $Prefix).symphony-previous"
  $script:CheckoutApp = Join-Path $Prefix (Join-Path "target" "quarkus-app")
  $script:CheckoutPreviousApp = "$CheckoutApp.symphony-previous"
  $script:LiveApp = $Prefix
  $script:StagedApp = $null
  $script:PreviousApp = $ReleasePreviousApp
  $script:AppTakenOffline = $false
  $script:AppReplaced = $false
  # True when the app was a source checkout before the slow steps, which passed the checks for one.
  $script:UpdatingCheckout = $false
}

$InstallerMarker = ".symphony-trello-install"

function Test-InstallerOwned([string]$Path) {
  $item = Get-Item -LiteralPath $Path -Force -ErrorAction SilentlyContinue
  return $item -and -not ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -and
    (Test-Path -LiteralPath (Join-Path $Path $InstallerMarker) -PathType Leaf)
}

function Set-InstallerOwned([string]$Path) {
  Set-Content -Encoding ASCII -LiteralPath (Join-Path $Path $InstallerMarker) -Value "symphony-trello installer-managed app directory"
}

function Assert-NotForeignPath([string]$Path) {
  # Get-Item also finds a link whose target is gone.
  if ((Get-Item -LiteralPath $Path -Force -ErrorAction SilentlyContinue) -and -not (Test-InstallerOwned $Path)) {
    throw "cannot update the installed app: the installer needs the name of a path it did not create; move or rename it, then rerun the installer: $Path"
  }
}

# Staging can take minutes. A directory that another program created or replaced at the app path in the
# meantime gets no mark of the installer, which would allow deleting it.
function Assert-NoUnexpectedLiveApp {
  if (-not (Get-Item -LiteralPath $LiveApp -Force -ErrorAction SilentlyContinue)) {
    return
  }
  # The build output of a checkout has no mark before its first update.
  if ($UpdatingExistingApp -and ((Test-InstallerOwned $LiveApp) -or
      ($UpdatingCheckout -and (Test-Path -LiteralPath (Join-Path $Prefix ".git"))))) {
    return
  }
  throw "cannot install the new app: another program created or replaced this path while the installer prepared the app; move or rename it, then rerun the installer: $LiveApp"
}

# Renames a directory. Move-Item would move it into a directory that already has the new name.
function Rename-AppDirectory([string]$Path, [string]$NewPath) {
  if (Get-Item -LiteralPath $NewPath -Force -ErrorAction SilentlyContinue) {
    throw "cannot replace the installed app: the installer needs the name of a path that it did not create; move or rename it, then rerun the installer: $NewPath"
  }
  Invoke-Step "move $Path to $NewPath" { [IO.Directory]::Move($Path, $NewPath) }
}

# Deletes a directory of the installer under a new, unique name. A deletion that stops halfway can
# then not leave a directory without its mark under the name that the next run needs.
function Remove-AppDirectory([string]$Path) {
  Assert-NotForeignPath $Path
  $garbage = Join-Path (Split-Path $Path) (".symphony-removed-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
  Rename-AppDirectory $Path $garbage
  try {
    Remove-Item -Recurse -Force -LiteralPath $garbage
  } catch {
    Write-Status "NOTE" "  Could not remove the replaced app: $garbage"
  }
}

# One installer at a time may recover, stage, and replace an app. The system closes this file with
# its process, so a killed installer never blocks the next one. The variable is global because
# Ctrl+C runs no cleanup and can leave the file open in a PowerShell window that stays open.
function Lock-AppUpdate {
  [Diagnostics.CodeAnalysis.SuppressMessageAttribute("PSAvoidGlobalVars", "", Justification = "The next run in the same window must find a lock that Ctrl+C left open.")]
  param()
  Unlock-AppUpdate
  $parent = Split-Path $Prefix
  New-Item -ItemType Directory -Force -Path $parent | Out-Null
  $lockPath = Join-Path $parent ".$(Split-Path -Leaf $Prefix).symphony-lock"
  try {
    try {
      $global:SymphonyTrelloUpdateLock = Open-UpdateLock $lockPath
    } catch [UnauthorizedAccessException] {
      if (-not (Test-Path -LiteralPath (Join-Path $Prefix ".git"))) { throw }
      # A checkout in a folder that accepts no new entries can still be updated.
      $lockPath = Join-Path $Prefix (Join-Path "target" ".symphony-lock")
      New-Item -ItemType Directory -Force -Path (Split-Path $lockPath) | Out-Null
      $global:SymphonyTrelloUpdateLock = Open-UpdateLock $lockPath
    }
  } catch {
    $cause = $_.Exception.GetBaseException()
    # The sharing violation of Windows, and what .NET reports for it on Linux and macOS.
    if ($cause -is [IO.IOException] -and @(-2147024864, 11, 35) -contains $cause.HResult) {
      $script:OtherInstallerRuns = $true
      throw "another installer is already updating this app: wait until it has finished, then rerun this installer if you still need it"
    }
    throw "cannot lock the app for this update: make sure that the installer can create this path, then rerun it: $lockPath`: $($cause.Message)"
  }
}

function Open-UpdateLock([string]$Path) {
  return [IO.FileStream]::new($Path, [IO.FileMode]::OpenOrCreate, [IO.FileAccess]::ReadWrite, [IO.FileShare]::None, 1,
    [IO.FileOptions]::DeleteOnClose)
}

function Unlock-AppUpdate {
  [Diagnostics.CodeAnalysis.SuppressMessageAttribute("PSAvoidGlobalVars", "", Justification = "The next run in the same window must find a lock that Ctrl+C left open.")]
  param()
  if ($global:SymphonyTrelloUpdateLock) {
    $global:SymphonyTrelloUpdateLock.Dispose()
    $global:SymphonyTrelloUpdateLock = $null
  }
}

function Test-InterruptedAppReplacement {
  return -not (Test-Path -LiteralPath $Prefix) -and (Test-InstallerOwned $ReleasePreviousApp)
}

# A stopped machine or a killed installer can leave the old app renamed. Put it back when nothing
# took its place, and drop it when the replacement was already complete. Only the mark, which the new
# app gets before its last rename, tells that app from a directory of another program.
function Restore-InterruptedApp([string]$Previous, [string]$Live) {
  Assert-NotForeignPath $Previous
  if (-not (Test-Path -LiteralPath $Previous)) {
    return
  }
  if (Get-Item -LiteralPath $Live -Force -ErrorAction SilentlyContinue) {
    if (-not (Test-InstallerOwned $Live)) {
      throw "cannot finish the interrupted update: this path is not an app of this installer: $Live`nThe previous app is kept at: $Previous`nMove or rename the first path, then rerun the installer, which puts the previous app back and updates it."
    }
    try {
      Remove-AppDirectory $Previous
    } catch {
      throw "cannot remove the app that an earlier update replaced: delete it, then rerun the installer: $Previous`: $($_.Exception.Message)"
    }
  } else {
    Rename-AppDirectory $Previous $Live
    Write-Status "NOTE" "  Restored the app that an interrupted update left aside"
  }
}

function Complete-InterruptedReplacement {
  Restore-InterruptedApp $ReleasePreviousApp $Prefix
  Restore-InterruptedApp $CheckoutPreviousApp $CheckoutApp
}

# Every tracked worker has stopped by now, so a live one started during this update.
function Assert-NoWorkerStartedDuringUpdate {
  if (-not $UpdatingExistingApp) {
    return
  }
  foreach ($stateRoot in @(Get-ManagedStateRootsWithPid)) {
    foreach ($pidFile in Get-ManagedPidFiles $stateRoot) {
      $ownership = Get-PidOwnership (Read-RecordedPid $pidFile.FullName)
      if ($ownership -eq "Unknown" -and (Test-WindowsPlatform)) {
        throw "cannot replace the installed app: $(Get-UnknownProcessAdvice $pidFile.FullName)"
      }
      # Processes cannot be inspected elsewhere, so every live one counts as a worker there.
      if (@("Managed", "Unknown") -contains $ownership) {
        throw "cannot replace the installed app: a managed worker started during this update; rerun the installer to include it"
      }
    }
  }
}

function Install-StagedApp {
  Assert-NoWorkerStartedDuringUpdate
  # The mark lets a later run recognize an app that it may restore or delete.
  Set-InstallerOwned $StagedApp
  Assert-NoUnexpectedLiveApp
  if (Test-Path -LiteralPath $LiveApp) {
    if ($InstallSource -eq "source-checkout" -and -not $UpdatingCheckout) {
      Write-Status "NOTE" "  Replacing the installed release archive app with a Git checkout"
    }
    Set-InstallerOwned $LiveApp
    $script:AppTakenOffline = $true
    Rename-AppDirectory $LiveApp $PreviousApp
    Assert-NoWorkerStartedDuringUpdate
  }
  if ($UpdatingCheckout) {
    Update-ExistingCheckout
  }
  New-Item -ItemType Directory -Force -Path (Split-Path $LiveApp) | Out-Null
  $script:AppReplaced = $true
  try {
    Rename-AppDirectory $StagedApp $LiveApp
  } catch {
    $script:AppReplaced = $false
    throw
  }
  if ($AppTakenOffline) {
    try {
      Remove-AppDirectory $PreviousApp
    } catch {
      Write-Status "NOTE" "  Could not remove the replaced app: $PreviousApp"
    }
  }
  if ($SourceCheckout -and (Test-Path -LiteralPath $SourceCheckout)) {
    try {
      Remove-Item -Recurse -Force -LiteralPath $SourceCheckout
    } catch {
      Write-Status "NOTE" "  Could not remove the temporary source checkout: $SourceCheckout"
    }
  }
  $script:SourceCheckout = $null
}

function Restore-PreviousApp {
  # The mark on the live app shows that it was never renamed.
  if (-not $AppTakenOffline -or $AppReplaced -or (Test-InstallerOwned $LiveApp)) {
    return $true
  }
  try {
    Rename-AppDirectory $PreviousApp $LiveApp
    return $true
  } catch {
    [Console]::Error.WriteLine($_.Exception.Message)
  }
  [Console]::Error.WriteLine("cannot put the previous app back: move `"$PreviousApp`" to `"$LiveApp`", or rerun the installer")
  return $false
}

function Invoke-DownloadFile([string]$Url, [string]$OutputPath) {
  Invoke-Step "download $Url" {
    # Windows PowerShell 5.1 expands wildcards in -OutFile, so pass only the file name there.
    Push-Location -LiteralPath (Split-Path -Parent $OutputPath)
    try {
      Invoke-WebRequest -UseBasicParsing -Uri $Url -OutFile (Split-Path -Leaf $OutputPath)
    } finally {
      Pop-Location
    }
  }
}

function Get-Sha3FileHash([string]$Path) {
  $helperDir = Join-Path ([System.IO.Path]::GetTempPath()) ([System.Guid]::NewGuid().ToString("N"))
  New-Item -ItemType Directory -Force -Path $helperDir | Out-Null
  try {
    $helper = Join-Path $helperDir "Sha3File.java"
@'
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

class Sha3File {
    public static void main(String[] args) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA3-256");
        System.out.println(HexFormat.of().formatHex(digest.digest(Files.readAllBytes(Path.of(args[0])))));
    }
}
'@ | Set-Content -Encoding ASCII -LiteralPath $helper
    # Java announces settings such as JAVA_TOOL_OPTIONS on stderr; only stdout holds the checksum.
    $output = @(Invoke-NativeCommand { & java $helper $Path 2>$null })
    if ($LASTEXITCODE -ne 0) {
      throw "SHA3-256 checksum calculation failed."
    }
    return "$($output | Select-Object -First 1)".Trim()
  } finally {
    Remove-Item -Recurse -Force -ErrorAction SilentlyContinue -LiteralPath $helperDir
  }
}

function Assert-ReleaseArchiveChecksum([string]$ArchivePath, [string]$ChecksumsPath) {
  $archiveName = Split-Path -Leaf $ArchivePath
  $expected = Get-Content -LiteralPath $ChecksumsPath |
    ForEach-Object {
      $parts = $_ -split "\s+", 2
      if ($parts.Count -eq 2 -and $parts[1] -eq $archiveName) {
        $parts[0]
      }
    } |
    Select-Object -First 1
  if ([string]::IsNullOrWhiteSpace($expected)) {
    throw "checksums.txt does not contain $archiveName."
  }
  $actual = Get-Sha3FileHash $ArchivePath
  if ($actual -ne $expected) {
    throw "Release archive checksum verification failed for $archiveName."
  }
}

function Get-ReleaseSignatureBundleName {
  return "symphony-trello-$Version.intoto.jsonl"
}

function Test-GitHubCliAttestationSupport {
  if (-not (Test-Command "gh")) {
    return $false
  }
  $previousTelemetry = $env:GH_TELEMETRY
  try {
    $env:GH_TELEMETRY = "false"
    $versionOutput = @(Invoke-NativeCommand { & gh --version 2>$null })
    if ($LASTEXITCODE -ne 0 -or $versionOutput.Count -eq 0 -or $versionOutput[0] -notmatch '^gh version ([0-9]+\.[0-9]+\.[0-9]+)(?:[-+][^ ]*)?(?: |$)') {
      return $false
    }
    if ([version]$Matches[1] -lt [version]"2.65.0") {
      return $false
    }
    Invoke-NativeCommand { & gh attestation verify --help } | Out-Null
    return $LASTEXITCODE -eq 0
  } catch {
    return $false
  } finally {
    $env:GH_TELEMETRY = $previousTelemetry
  }
}

# Returns verify, unsigned-release, or no-github-cli.
function Get-ReleaseSignatureCheckMode {
  if ([version]($Version -replace "[-+].*$", "") -lt [version]$FirstSignedReleaseVersion) {
    return "unsigned-release"
  }
  if (Test-GitHubCliAttestationSupport) {
    return "verify"
  }
  return "no-github-cli"
}

function Get-ReleaseSignatureSkipReason([string]$Mode) {
  if ($Mode -eq "unsigned-release") {
    return "release $Version predates signed release assets"
  }
  return "install GitHub CLI (gh) 2.65 or newer to check it"
}

function Assert-ReleaseArchiveSignature([string]$ArchivePath, [string]$TempDir) {
  $mode = Get-ReleaseSignatureCheckMode
  if ($mode -ne "verify") {
    Write-Status "NOTE" "  Release signature not checked: $(Get-ReleaseSignatureSkipReason $mode). SHA3-256 checksum verified."
    return
  }
  $archiveName = Split-Path -Leaf $ArchivePath
  $bundleName = Get-ReleaseSignatureBundleName
  $bundle = Join-Path $TempDir $bundleName
  try {
    Invoke-DownloadFile "$ReleaseBaseUrl/$bundleName" $bundle
  } catch {
    throw "Could not download the release signature bundle: $ReleaseBaseUrl/$bundleName`nSymphony for Trello was not installed or updated. Check your network and rerun the installer."
  }
  $previousGitHubHost = $env:GH_HOST
  $env:GH_HOST = "github.com"
  try {
    $output = @(Invoke-NativeCommand {
        & gh attestation verify $ArchivePath --bundle $bundle --repo $ReleaseRepository --cert-identity $ReleaseSignerIdentity
      })
    $verified = $LASTEXITCODE -eq 0
  } finally {
    $env:GH_HOST = $previousGitHubHost
  }
  if (-not $verified) {
    $ghLines = @(
      $output |
        Where-Object { -not [string]::IsNullOrWhiteSpace($_) } |
        ForEach-Object { "  gh: $_" }
    )
    $message = @("Release signature verification failed. Symphony for Trello was not installed or updated. Archive:", "  $archiveName") +
      $ghLines +
      @(
        "GitHub CLI could not confirm that the $ReleaseRepository release workflow built this archive.",
        "If gh could not reach Sigstore, check your network and rerun the installer.",
        "Otherwise, do not install this archive and report it privately:",
        "  $SecurityReportUrl"
      )
    throw ($message -join "`n")
  }
  Write-Status "OK" "  Release signature verified with GitHub CLI"
}

# Downloads and verifies the release next to the app, so workers keep running until it is ready.
function Initialize-StagedReleaseApp {
  Assert-ExistingAppSafe
  $archiveName = "symphony-trello-$Version.zip"
  $script:StagingDir = Join-Path (Split-Path $Prefix) (".symphony-release-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
  New-Item -ItemType Directory -Force -Path $StagingDir | Out-Null
  $archive = Join-Path $StagingDir $archiveName
  $checksums = Join-Path $StagingDir "checksums.txt"
  Invoke-DownloadFile "$ReleaseBaseUrl/$archiveName" $archive
  Invoke-DownloadFile "$ReleaseBaseUrl/checksums.txt" $checksums
  Assert-ReleaseArchiveChecksum $archive $checksums
  Assert-ReleaseArchiveSignature $archive $StagingDir
  $extractDir = Join-Path $StagingDir "extract"
  New-Item -ItemType Directory -Force -Path $extractDir | Out-Null
  Invoke-Step "expand $archiveName" {
    # Expand-Archive has no literal form of -DestinationPath and expands wildcards in it.
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [System.IO.Compression.ZipFile]::ExtractToDirectory($archive, $extractDir)
  }
  $script:StagedApp = Join-Path $extractDir "symphony-trello-$Version"
  if (-not (Test-Path -LiteralPath (Join-Path $StagedApp "target\quarkus-app\quarkus-run.jar") -PathType Leaf)) {
    throw "Release archive is missing target/quarkus-app/quarkus-run.jar."
  }
  Write-Status "OK" "  Release verified and unpacked"
}

function Remove-StagingDirectory {
  if ($StagingDir -and (Test-Path -LiteralPath $StagingDir)) {
    Remove-Item -Recurse -Force -ErrorAction SilentlyContinue -LiteralPath $StagingDir
  }
}

# RestartWorkflows holds the workflows whose workers this update restarts, in the spelling of the
# connected-board manifest. The record file repeats them from before the first stop until they run
# again, so a rerun after an interruption still knows them. The CLI drops a workflow from the record
# when someone starts or stops it by hand. StoppedWorkflows holds those that this run itself stops.
# ADR 0166 describes the format.
function Assert-UsableRestartRecord {
  $item = Get-Item -LiteralPath $RestartRecordPath -Force -ErrorAction SilentlyContinue
  if ($item -and ($item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint))) {
    throw "cannot record which boards to start again: the installer needs a regular file at this path; move or rename what is there, then rerun the installer: $RestartRecordPath"
  }
}

function Get-ConnectedWorkflows {
  if (-not (Test-Path -LiteralPath $ConnectedBoardsPath -PathType Leaf)) {
    return @()
  }
  $manifest = Get-Content -LiteralPath $ConnectedBoardsPath -Raw -Encoding UTF8 | ConvertFrom-Json -ErrorAction Stop
  return @($manifest.boards | ForEach-Object { $_.workflowPath } |
    Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
}

function Read-RestartRecordLines {
  $record = Get-Item -LiteralPath $RestartRecordPath -Force -ErrorAction SilentlyContinue
  if ($record -isnot [IO.FileInfo] -or ($record.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
    return @()
  }
  return @([IO.File]::ReadAllLines($RestartRecordPath) | Where-Object { $_ } | Select-Object -Unique)
}

function Read-RestartRecord {
  $recorded = @(Read-RestartRecordLines)
  if ($recorded.Count -eq 0) {
    return @()
  }
  $connected = @(Get-ConnectedWorkflows)
  return @($recorded | Where-Object { $connected -ccontains $_ })
}

# Returns the recorded workflows that this run does not manage. Several manifests can share a config
# directory, and an interrupted update of another one still owes its boards a restart. Boards of the
# selected manifest that guided setup disconnected during this run are not among them.
function Get-RestartEntriesOfOtherManifests([string[]]$Connected) {
  $recorded = @(Read-RestartRecordLines)
  if ($recorded.Count -eq 0) {
    return @()
  }
  $own = @($Connected) + @($BoardsBeforeUpdate)
  return @($recorded | Where-Object { $own -cnotcontains $_ })
}

function Write-RestartRecord([string[]]$Workflows, [string[]]$Connected = @(Get-ConnectedWorkflows)) {
  $Workflows = @($Workflows) + @(Get-RestartEntriesOfOtherManifests $Connected)
  if ($Workflows.Count -eq 0) {
    if (Test-Path -LiteralPath $RestartRecordPath) {
      Remove-Item -Force -LiteralPath $RestartRecordPath
    }
    return
  }
  $temporary = "$RestartRecordPath.$([Guid]::NewGuid().ToString('N')).tmp"
  try {
    [IO.File]::WriteAllLines($temporary, $Workflows, [Text.UTF8Encoding]::new($false))
    # Move-Item -Force deletes the old record first, and an installer killed right then would lose it.
    if (Test-Path -LiteralPath $RestartRecordPath) {
      [IO.File]::Replace($temporary, $RestartRecordPath, [NullString]::Value)
    } else {
      [IO.File]::Move($temporary, $RestartRecordPath)
    }
  } finally {
    Remove-Item -Force -LiteralPath $temporary -ErrorAction SilentlyContinue
  }
}

function Clear-RestartRecord {
  $script:WorkersStopped = $false
  $script:CardHelperStopped = $false
  Write-RestartRecord @()
}

# Lists the connected workflows a PID record can belong to. The state name starts with the file name
# of the resolved workflow, and the start record next to it names the exact one. Versions before that
# record leave only the live command line to tell equal file names apart. ManagedProcessStore writes
# the start record: the workflow path, which newer versions follow with a NUL character and the env
# file path (ADR 0154).
function Get-WorkflowsForPidFile([IO.FileInfo]$PidFile, [string[]]$Connected) {
  if ($PidFile.Name -cnotmatch '^(.+)\.[0-9a-f]{12}\.pid$') {
    return @()
  }
  $name = $Matches[1]
  $candidates = @($Connected | Where-Object { [IO.Path]::GetFileName((Resolve-WorkflowPath $_)) -eq $name })
  $startRecord = [IO.Path]::ChangeExtension($PidFile.FullName, ".workflow")
  $recorded = if (Test-Path -LiteralPath $startRecord -PathType Leaf) { [IO.File]::ReadAllText($startRecord).Split([char]0)[0].Trim() }
  if ($recorded) {
    $recorded = Resolve-WorkflowPath $recorded
    return @($candidates | Where-Object { (Resolve-WorkflowPath $_) -eq $recorded } | Select-Object -First 1)
  }
  # Only Windows exposes the command line through Win32_Process.
  if ($candidates.Count -gt 1 -and (Test-WindowsPlatform)) {
    $managedPid = 0
    if ([int]::TryParse([IO.File]::ReadAllText($PidFile.FullName).Trim(), [ref]$managedPid)) {
      $process = Get-CimInstance Win32_Process -Filter "ProcessId = $managedPid" -ErrorAction Stop
      $exact = @($candidates | Where-Object { Test-CommandLineRunsWorkflow $process.CommandLine $_ })
      if ($exact.Count -eq 1) {
        return $exact
      }
    }
  }
  return $candidates
}

# Follows linked files and directories like the CLI does. A path that cannot be resolved keeps its
# own spelling, so it matches nothing else.
function Resolve-WorkflowPath([string]$Path, [int]$Depth = 0) {
  try {
    $fullPath = [IO.Path]::GetFullPath($Path)
  } catch {
    return $Path
  }
  $current = $fullPath
  while ($current -and $Depth -lt 40) {
    $item = Get-Item -LiteralPath $current -Force -ErrorAction SilentlyContinue
    if ($item -and @("SymbolicLink", "Junction") -contains $item.LinkType) {
      $target = [IO.Path]::Combine([IO.Path]::GetDirectoryName($current), @($item.Target)[0])
      return Resolve-WorkflowPath ($target + $fullPath.Substring($current.Length)) ($Depth + 1)
    }
    $current = [IO.Path]::GetDirectoryName($current)
  }
  return $fullPath
}

# Finds the connected workflows that have a PID record or that an interrupted update still owes a
# restart. A worker someone stopped has neither, because stop removes both.
function Find-RestartWorkflows([string[]]$StateRoots, [switch]$ReportUnclear) {
  $script:RestartWorkflows = @(Read-RestartRecord)
  $script:StoppedWorkflows = @()
  $script:UpdatePidFiles = @()
  if ($StateRoots.Count -eq 0) {
    return
  }
  $connected = @(Get-ConnectedWorkflows)
  foreach ($stateRoot in $StateRoots) {
    foreach ($pidFile in Get-ManagedPidFiles $stateRoot) {
      $matching = @(Get-WorkflowsForPidFile $pidFile $connected)
      if ($matching.Count -gt 0) {
        $script:UpdatePidFiles += $pidFile.FullName
      }
      if ($matching.Count -eq 1) {
        $script:StoppedWorkflows += $matching[0]
        if ($RestartWorkflows -cnotcontains $matching[0]) {
          $script:RestartWorkflows += $matching[0]
        }
      } elseif ($matching.Count -gt 1 -and $ReportUnclear) {
        Write-Status "NOTE" "  Several connected boards use the workflow file name of this worker record, so the update cannot restart it. Start its board yourself: $($pidFile.FullName)"
      }
    }
  }
}

# True when a connected board was stopped before the update, so start --all would start it.
function Test-SomeWorkersStayStopped {
  if ($RestartWorkflows.Count -eq 0) {
    return $false
  }
  return @($BoardsBeforeUpdate | Where-Object { $RestartWorkflows -cnotcontains $_ }).Count -gt 0
}

function Get-WorkersRecovery {
  if (Test-SomeWorkersStayStopped) {
    return "Fix the problem above, then rerun the installer."
  }
  return "Fix the problem above, then run: $InstalledCommand start --all"
}

# Starts exactly the given workflows and takes each started one out of the record. One worker that
# fails does not keep the others stopped. Every start also tries the card helper, so the last one
# decides whether to return false for it.
function Start-Workers([string[]]$Workflows) {
  $connected = @(Get-ConnectedWorkflows)
  $cardHelperStarted = $true
  $failed = $false
  foreach ($workflow in $Workflows) {
    # Guided setup can disconnect a board after the workers stopped.
    if ($connected -ccontains $workflow) {
      try {
        # The output must not become part of the return value.
        Invoke-Step "$BinDir\symphony-trello.ps1 start --workflow $workflow" {
          & (Join-Path $BinDir "symphony-trello.ps1") start --workflow $workflow
        } | Out-Host
        $cardHelperStarted = $true
      } catch {
        if ($global:LASTEXITCODE -ne $CardHelperNotStartedExitCode) {
          $failed = $true
          [Console]::Error.WriteLine($_.Exception.Message)
          continue
        }
        $cardHelperStarted = $false
      }
    }
    $script:RestartWorkflows = @($RestartWorkflows | Where-Object { $_ -cne $workflow })
  }
  # A failed start can already have moved its board to a managed copy of the workflow and recorded that
  # path, so this compares with the boards from before the starts, which keeps the new entry.
  Write-RestartRecord $RestartWorkflows $connected
  if ($failed) {
    throw "Some managed workers did not start."
  }
  return $cardHelperStarted
}

function Write-WhatIsStopped {
  $remaining = @(Read-RestartRecord)
  if ($remaining.Count -gt 0) {
    [Console]::Error.WriteLine("An update stopped managed workers and did not confirm that they run again.")
    [Console]::Error.WriteLine("Rerunning the installer starts them again. To start them yourself, run:")
    foreach ($workflow in $remaining) {
      [Console]::Error.WriteLine("  $InstalledCommand start --workflow $(ConvertTo-PowerShellLiteral $workflow)")
    }
  } elseif ($WorkersStopped) {
    [Console]::Error.WriteLine("This update stopped managed workers and did not confirm that they run again.")
    [Console]::Error.WriteLine("Check them with: $InstalledCommand status")
  }
  if ($CardHelperStopped -or ($remaining.Count -gt 0 -and
      (Test-Path -LiteralPath (Join-Path $StateHome "card-helper") -PathType Container) -and -not (Test-LiveCardHelperPid) -and (Test-LauncherKnowsCardHelper))) {
    [Console]::Error.WriteLine("The card helper is stopped, so symphony-trello card commands are unavailable. To start it, run:")
    [Console]::Error.WriteLine("  $InstalledCommand card-helper start --all")
  }
}

# Brings back what this run stopped. Boards that an earlier update left stopped wait for a complete
# update, because the installed app can be a new version whose workflow migration failed.
function Start-PreviousVersion {
  if ($WorkersStopped -and $StoppedWorkflows.Count -gt 0) {
    try {
      [void](Start-Workers $StoppedWorkflows)
      $script:WorkersStopped = $false
      [Console]::Error.WriteLine("The previous version is still installed, and its workers were started again.")
    } catch {
      [Console]::Error.WriteLine($_.Exception.Message)
    }
  }
  if ($CardHelperStopped) {
    try {
      Restart-CardHelpers
      [Console]::Error.WriteLine("The card helper of the previous version was started again.")
    } catch {
      [Console]::Error.WriteLine($_.Exception.Message)
    }
  }
}

# Runs when the installer fails. After an error between the stop and the replacement, the previous
# app still works, so what this run stopped starts again at once.
function Complete-InterruptedUpdate {
  if ($OtherInstallerRuns) {
    return
  }
  Remove-StagingDirectory
  $restored = Restore-PreviousApp
  if ($restored -and -not $AppReplaced) {
    Start-PreviousVersion
  }
  Write-WhatIsStopped
}

Enable-ManagedCodexPath
Initialize-AppSwapPaths
$UpdatingExistingApp = (Test-Path -LiteralPath $Prefix) -or (Test-InterruptedAppReplacement)
$ManagedStateRoots = if ($UpdatingExistingApp) { @(Get-ManagedStateRootsWithPid) } else { @() }
$RestartManagedWorkers = $ManagedStateRoots.Count -gt 0
$RestartRecordPath = Join-Path $ConfigDir "update-restart-workflows.txt"
Find-RestartWorkflows $ManagedStateRoots
$BoardsBeforeUpdate = if ($ManagedStateRoots.Count -gt 0 -or @(Read-RestartRecordLines).Count -gt 0) { @(Get-ConnectedWorkflows) } else { @() }
if ($UpdatingExistingApp) {
  $PlanTitle = "Update plan"
  $AppPhaseTitle = "Updating Symphony"
} else {
  $PlanTitle = "Install plan"
  $AppPhaseTitle = "Installing Symphony"
}
$WorkerPhaseTitle = if ($RestartManagedWorkers -or $RestartWorkflows.Count -gt 0) { "Restarting managed workers" } else { "Starting managed workers" }
$PrerequisitesPhaseTitle = "Checking prerequisites"
$SetupPhaseTitle = "Running setup"
$SetupPhasePlanned = -not $NoOnboard
$WorkerPhasePlanned = $SetupPhasePlanned -or $RestartWorkflows.Count -gt 0
$script:InstallerPlannedPhases = @($PrerequisitesPhaseTitle, $AppPhaseTitle)
if ($SetupPhasePlanned) {
  $script:InstallerPlannedPhases += $SetupPhaseTitle
}
if ($WorkerPhasePlanned) {
  $script:InstallerPlannedPhases += $WorkerPhaseTitle
}
$InstalledCommand = Get-InstalledCommandDisplay
$PrerequisitesRecovery = "Follow the prerequisite steps above, then rerun the installer."
$AppRecovery = "Fix the problem above, then rerun the installer."
$SetupRecovery = "Fix the problem above, then rerun the installer or run: $InstalledCommand setup-local"

Write-Heading "Symphony for Trello installer"
Write-Host "Detected $(Get-PlatformLabel)"
Write-Host
Write-Heading $PlanTitle
if ($InstallSource -eq "source-checkout") {
  Write-Host "Source: Git checkout"
  Write-Host "Repository: $(Format-RepositoryForOutput $Repo)"
  Write-Host "Ref: $Ref"
} else {
  Write-Host "Source: release archive"
  Write-Host "Version: $Version"
  Write-Host "Release assets: $ReleaseBaseUrl"
}
Write-Host "Install: $Prefix"
Write-Host "Config: $ConfigDir"
Write-Host "Workspaces: $WorkspaceRoot"
Write-Host "State/logs: $StateHome"
Write-Host "Command: $BinDir\symphony-trello.ps1"
Write-Host "Codex skill: $CodexSkillDir"
if ($DryRun) {
  Write-Host
  Write-Heading "Dry run: no files changed."
}

Start-InstallerPhase $PrerequisitesPhaseTitle $PrerequisitesRecovery
if ($InstallSource -eq "source-checkout") {
  if (Test-Command "git") { Write-Status "OK" "  Git" } else { Write-Status "NEEDED" "  Git" }
}
if (Test-Java25) { Write-Status "OK" "  Java 25+ JDK" } else { Write-Status "NEEDED" "  Java 25+ JDK" }
if (Test-Command "codex") {
  Write-Status "OK" "  Codex CLI"
} elseif ($NoOnboard) {
  Write-Status "SKIP" "  Codex CLI (only needed for guided setup; skipped by --no-onboard)"
} else {
  Write-Status "NEEDED" "  Codex CLI"
}

if ($DryRun) {
  Write-DryRunPrerequisitePlan
  Start-InstallerPhase $AppPhaseTitle $AppRecovery
  if ($InstallSource -eq "source-checkout") {
    Write-Status "WOULD" " clone or update: $Prefix"
    Write-Status "WOULD" " build packaged Quarkus app with Maven wrapper"
  } else {
    Write-Status "WOULD" " download release archive: $ReleaseBaseUrl/symphony-trello-$Version.zip"
    Write-Status "WOULD" " verify SHA3-256 checksum from: $ReleaseBaseUrl/checksums.txt"
    $signatureCheckMode = Get-ReleaseSignatureCheckMode
    if ($signatureCheckMode -eq "verify") {
      Write-Status "WOULD" " verify release signature with GitHub CLI: $ReleaseBaseUrl/$(Get-ReleaseSignatureBundleName)"
    } else {
      Write-Status "WOULD" " skip release signature check: $(Get-ReleaseSignatureSkipReason $signatureCheckMode)"
    }
    Write-Status "WOULD" " unpack release archive into: $Prefix"
  }
  if ($RestartManagedWorkers) {
    Write-Status "WOULD" " stop managed workers once the new app is ready"
  }
  Write-Status "WOULD" " install command: $BinDir\symphony-trello.ps1"
  if (Test-CodexSkillOwnedByUser) {
    Write-Status "SKIP" " Codex skill: $CodexSkillDir exists and was not made by this installer"
  } else {
    Write-Status "WOULD" " install Codex skill: $CodexSkillDir"
  }
  if (Test-Path -LiteralPath $Prefix) {
    Write-Status "WOULD" " check generated workflows after the update: symphony-trello migrate-workflows"
  }
  Set-TelemetryEnvironmentPreference
  Offer-PathSetup
  if ($SetupPhasePlanned) {
    Start-InstallerPhase $SetupPhaseTitle $SetupRecovery
    Write-Status "WOULD" " run guided setup: $BinDir\symphony-trello.ps1 setup-local"
  }
  if ($WorkerPhasePlanned) {
    Start-InstallerPhase $WorkerPhaseTitle (Get-WorkersRecovery)
    Start-ManagedWorkersWithoutInstallerCompletion
  }
  exit 0
}

$WorkersStopped = $false
$CardHelperStopped = $false
$OtherInstallerRuns = $false
$UpdateRecoveryReady = $true

Ensure-Prerequisites

if (-not $NoOnboard) {
  if (-not (Test-CodexAuthenticated)) {
    Write-Host
    Write-Host "Codex CLI is installed but not logged in."
    $browser = Read-Host "Can this machine open a browser for Codex login? [Y/n]"
    $loginCommand = "codex login"
    if ($browser -match '^[Nn]') {
      $loginCommand = "codex login --device-auth"
      try {
        Invoke-VisibleStep $loginCommand { & codex login --device-auth }
      } catch {
        throw "Codex login did not complete successfully.`nRun '$loginCommand', then rerun this installer."
      }
    } else {
      try {
        Invoke-VisibleStep $loginCommand { & codex login }
      } catch {
        throw "Codex login did not complete successfully.`nRun '$loginCommand', then rerun this installer."
      }
    }
    if (-not (Test-CodexAuthenticated)) {
      throw "Codex login did not complete successfully.`nRun '$loginCommand', then rerun this installer."
    }
    Write-Status "OK" "  Codex CLI logged in"
  }
}

Start-InstallerPhase $AppPhaseTitle $AppRecovery
Lock-AppUpdate
if ($UpdatingExistingApp -ne ((Test-Path -LiteralPath $Prefix) -or (Test-InterruptedAppReplacement))) {
  throw "The installed app changed after the plan above. Rerun the installer."
}
Assert-UsableRestartRecord
Complete-InterruptedReplacement
$PreviousAppVersion = $null
if ($UpdatingExistingApp) {
  $PreviousAppVersion = Get-AppCommandVersion
}
Assert-PreviousAppVersion
if ($InstallSource -eq "source-checkout") {
  Prepare-SourceCheckout
}
Assert-NoMajorDowngrade
# Workers keep running until the replacement is complete, so a failed download or build stops nothing.
if ($InstallSource -eq "source-checkout") {
  Initialize-StagedSourceApp
} else {
  Initialize-StagedReleaseApp
}
Assert-NoUnexpectedLiveApp
if ($UpdatingExistingApp) {
  $ManagedStateRoots = @(Get-ManagedStateRootsWithPid)
  if (-not $RestartManagedWorkers -and $ManagedStateRoots.Count -gt 0) {
    throw "Managed workers appeared after the update plan. Rerun the installer to include them."
  }
}
Find-RestartWorkflows $ManagedStateRoots -ReportUnclear
if ($RestartWorkflows.Count -gt 0) {
  if (-not $WorkerPhasePlanned) {
    throw "Managed workers appeared after the update plan. Rerun the installer to include them."
  }
  Write-RestartRecord $RestartWorkflows
}
# A failure from here on has to start the workers again, even one that comes before their stop.
$WorkersStopped = $RestartManagedWorkers
# The registrations in this directory also make a rerun start the helpers that a killed update stopped.
$RestartCardHelper = Test-Path -LiteralPath (Join-Path $StateHome "card-helper") -PathType Container
if ($RestartCardHelper) {
  $cardHelperRuns = Test-LiveCardHelperPid
  if (Test-LauncherKnowsCardHelper) {
    $CardHelperStopped = $cardHelperRuns
    Invoke-Step "stop card helper before updating" { & (Join-Path $BinDir "symphony-trello.ps1") card-helper stop --all --config-dir $ConfigDir --state-home $StateHome }
  } elseif ($cardHelperRuns) {
    throw "cannot stop card helper: launcher is missing or too old, and a recorded helper PID is still running. Restore the launcher or verify and stop the recorded helper, then rerun the installer."
  }
}
if ($RestartManagedWorkers) {
  # Temporary state-root migration tracked by https://github.com/martin-francois/symphony-trello/issues/678.
  Stop-ManagedWorkersForUpdate $ManagedStateRoots
  Write-Status "OK" "  Managed workers stopped for the update"
}
Install-StagedApp
Remove-StagingDirectory
Write-Status "OK" "  App installed"
Invoke-Step "create $BinDir\symphony-trello.ps1" {
  New-Item -ItemType Directory -Force -Path $BinDir, $ConfigDir, $WorkspaceRoot, $StateHome | Out-Null
  Set-InstallerOwned $Prefix
  $PrefixLiteral = ConvertTo-PowerShellLiteral $Prefix
  $ConfigDirLiteral = ConvertTo-PowerShellLiteral $ConfigDir
  $WorkspaceRootLiteral = ConvertTo-PowerShellLiteral $WorkspaceRoot
  $StateHomeLiteral = ConvertTo-PowerShellLiteral $StateHome
  $CommandLiteral = ConvertTo-PowerShellLiteral (Join-Path $BinDir "symphony-trello.cmd")
  $BinDirLiteral = ConvertTo-PowerShellLiteral $BinDir
  $CodexNpmPrefixLiteral = ConvertTo-PowerShellLiteral $CodexNpmPrefix
@"
param(
  [Parameter(ValueFromRemainingArguments=`$true)]
  [string[]]`$ScriptArgs = @()
)
`$ErrorActionPreference = "Stop"
`$AppHome = $PrefixLiteral
`$InstalledAppHome = $PrefixLiteral
`$InstalledConfigDir = $ConfigDirLiteral
`$InstalledWorkspaceRoot = $WorkspaceRootLiteral
`$InstalledStateHome = $StateHomeLiteral
`$ConfigDir = if (`$env:SYMPHONY_TRELLO_CONFIG_DIR) { `$env:SYMPHONY_TRELLO_CONFIG_DIR } else { $ConfigDirLiteral }
`$WorkspaceRoot = if (`$env:SYMPHONY_TRELLO_WORKSPACE_ROOT) { `$env:SYMPHONY_TRELLO_WORKSPACE_ROOT } else { $WorkspaceRootLiteral }
`$StateHome = if (`$env:SYMPHONY_TRELLO_STATE_HOME) { `$env:SYMPHONY_TRELLO_STATE_HOME } else { $StateHomeLiteral }
`$BinDir = $BinDirLiteral
`$CodexNpmPrefix = $CodexNpmPrefixLiteral
`$env:PATH = "`$BinDir;`$CodexNpmPrefix;`$CodexNpmPrefix\bin;`$env:PATH"
# Card commands run in a sandbox that denies the state home, where even this no-op can fail.
if (`$ScriptArgs.Count -eq 0 -or `$ScriptArgs[0] -ne "card") {
  New-Item -ItemType Directory -Force -Path `$StateHome | Out-Null
}
function Invoke-SetupCli {
  param([string[]]`$CliArgs = @())
  `$classpath = @(
    (Join-Path `$AppHome "target\quarkus-app\quarkus-run.jar"),
    (Join-Path `$AppHome "target\quarkus-app\app\*"),
    (Join-Path `$AppHome "target\quarkus-app\lib\main\*"),
    (Join-Path `$AppHome "target\quarkus-app\quarkus\*")
  ) -join ";"
  `$callerDir = (Get-Location).Path
  `$env:SYMPHONY_TRELLO_APP_HOME = `$AppHome
  `$env:SYMPHONY_TRELLO_COMMAND = $CommandLiteral
  `$env:SYMPHONY_TRELLO_CONFIG_DIR = `$ConfigDir
  `$env:SYMPHONY_TRELLO_WORKSPACE_ROOT = `$WorkspaceRoot
  `$env:SYMPHONY_TRELLO_STATE_HOME = `$StateHome
  `$env:SYMPHONY_TRELLO_CALLER_DIR = `$callerDir
  if (-not `$env:SYMPHONY_TRELLO_DOTENV) {
    `$env:SYMPHONY_TRELLO_DOTENV = Join-Path `$ConfigDir ".env"
  }
  `$shell = if (`$env:SYMPHONY_TRELLO_WRAPPER_SHELL -eq "cmd") { "cmd" } else { "powershell" }
  `$commandPath = if (`$env:SYMPHONY_TRELLO_WRAPPER_COMMAND) { `$env:SYMPHONY_TRELLO_WRAPPER_COMMAND } else { `$PSCommandPath }
  `$env:SYMPHONY_TRELLO_COMMAND = `$commandPath
  if (-not (Get-Command java -ErrorAction SilentlyContinue)) {
    [Console]::Error.WriteLine("Symphony for Trello needs Java 25+ on PATH, but no java command was found.")
    [Console]::Error.WriteLine("Install a Java 25+ JDK or rerun the installer, then try again:")
    [Console]::Error.WriteLine("  `$commandPath")
    exit 2
  }
  # Windows PowerShell stops at the first line on stderr when the caller redirects it under "Stop".
  `$ErrorActionPreference = "Continue"
  & java "--enable-native-access=ALL-UNNAMED" "-Dsymphony.trello.app.home=`$AppHome" "-Dsymphony.trello.config.dir=`$ConfigDir" "-Dsymphony.trello.installed.app.home=`$InstalledAppHome" "-Dsymphony.trello.installed.config.dir=`$InstalledConfigDir" "-Dsymphony.trello.installed.workspace.root=`$InstalledWorkspaceRoot" "-Dsymphony.trello.installed.state.home=`$InstalledStateHome" "-Dsymphony.trello.shell=`$shell" "-Dsymphony.trello.command=`$commandPath" -cp `$classpath ch.fmartin.symphony.trello.setup.TrelloBoardSetupMain @CliArgs
  exit `$LASTEXITCODE
}
Invoke-SetupCli `$ScriptArgs
"@ | Write-PowerShellScript -Path (Join-Path $BinDir "symphony-trello.ps1")
@"
@echo off
set "SYMPHONY_TRELLO_WRAPPER_SHELL=cmd"
set "SYMPHONY_TRELLO_WRAPPER_COMMAND=%~f0"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0symphony-trello.ps1" %*
"@ | Set-Content -Encoding ASCII -LiteralPath (Join-Path $BinDir "symphony-trello.cmd")
}
Write-Status "OK" "  Command installed"
Install-CodexSkill
Write-InstallContext
Set-TelemetryEnvironmentPreference
Invoke-GeneratedWorkflowCheck
$CardHelperRestartFailed = $false
if ($RestartCardHelper -and (Test-LauncherKnowsCardHelper)) {
  try {
    Restart-CardHelpers
  } catch {
    # A failed helper must not keep the workers stopped.
    if (-not $WorkerPhasePlanned) { throw }
    $CardHelperRestartFailed = $true
    [Console]::Error.WriteLine($_.Exception.Message)
    Write-Status "NOTE" "  The card helper did not restart. The installer tries again after it started the managed workers."
  }
}

Offer-PathSetup

if ($SetupPhasePlanned) {
  Start-InstallerPhase $SetupPhaseTitle $SetupRecovery
  try {
    Set-InstallerCompletionMode "defer"
    try {
      Invoke-VisibleStep "$BinDir\symphony-trello.ps1 setup-local" { & (Join-Path $BinDir "symphony-trello.ps1") setup-local }
    } finally {
      Clear-InstallerCompletionMode
    }
    Write-Status "OK" "  Setup complete"
    Start-InstallerPhase $WorkerPhaseTitle (Get-WorkersRecovery)
    Start-ManagedWorkersWithoutInstallerCompletion
    Resume-FailedCardHelperRestart
    Clear-RestartRecord
    Set-InstallerCompletionMode "print"
    Invoke-Step "$BinDir\symphony-trello.ps1 setup-local" { & (Join-Path $BinDir "symphony-trello.ps1") setup-local }
  } finally {
    Restore-InstallerCompletionEnvironment
  }
  Unlock-AppUpdate
  Offer-InstallerTutorial
  exit 0
} elseif ($WorkerPhasePlanned) {
  Start-InstallerPhase $WorkerPhaseTitle (Get-WorkersRecovery)
  Start-ManagedWorkersWithoutInstallerCompletion
  Resume-FailedCardHelperRestart
} elseif ($UpdatingExistingApp -and (Test-Path -LiteralPath $AutostartEnvironmentPath -PathType Leaf)) {
  Write-AutostartEnvironmentFile
}
Clear-RestartRecord
Unlock-AppUpdate
Write-Host
if ($UpdatingExistingApp) {
  Write-Heading "Symphony for Trello updated."
} else {
  Write-Heading "Symphony for Trello installed."
}
if ($WorkerPhasePlanned) {
  Write-Host "Next step: check the managed workers with: $InstalledCommand status"
} elseif (-not $RestartManagedWorkers -and (Test-Path -LiteralPath $ConnectedBoardsPath -PathType Leaf)) {
  Write-Host "Next step: start the connected boards with: $InstalledCommand start --all"
} else {
  Write-Host "Next step: connect a Trello board with: $InstalledCommand setup-local"
}
