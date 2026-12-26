# Without positional binding, public options such as --prefix arrive in $RemainingArgs when a caller
# uses the call operator, and never in an unrelated parameter such as $SymphonyHome. ADR 0175.
[CmdletBinding(PositionalBinding = $false)]
param(
  [Alias("-dry-run", "dry-run", "--dry-run")]
  [switch]$DryRun,
  [Alias("-yes", "--yes")]
  [switch]$Yes,
  [Alias("-yes-local-data", "yes-local-data", "--yes-local-data")]
  [switch]$YesLocalData,
  [Alias("-remove-config", "remove-config", "--remove-config")]
  [switch]$RemoveConfig,
  [Alias("-remove-workspaces", "remove-workspaces", "--remove-workspaces")]
  [switch]$RemoveWorkspaces,
  [Alias("RemoveLogs", "-remove-state", "remove-state", "-remove-logs", "remove-logs", "--remove-state", "--remove-logs")]
  [switch]$RemoveState,
  [Alias("-remove-all-local-data", "remove-all-local-data", "--remove-all-local-data")]
  [switch]$RemoveAllLocalData,
  [Alias("-symphony-home", "symphony-home", "--symphony-home")]
  [string]$SymphonyHome = $(if ($env:SYMPHONY_HOME) { $env:SYMPHONY_HOME } else { "$env:LOCALAPPDATA\SymphonyTrello" }),
  [Alias("-prefix", "--prefix")]
  [string]$Prefix = "",
  [Alias("-bin-dir", "bin-dir", "--bin-dir")]
  [string]$BinDir = $(Join-Path $(if ($env:USERPROFILE) { $env:USERPROFILE } else { $env:HOME }) (Join-Path ".local" "bin")),
  [switch]$Help,
  [Parameter(ValueFromRemainingArguments = $true)]
  [string[]]$RemainingArgs = @()
)

$ErrorActionPreference = "Stop"
trap {
  $message = if ($_.Exception -and -not [string]::IsNullOrWhiteSpace($_.Exception.Message)) {
    $_.Exception.Message
  } else {
    $_.ToString()
  }
  [Console]::Error.WriteLine($message)
  exit 1
}
$ScriptBoundParameters = @{} + $PSBoundParameters
$NamedTextParameters = @($ScriptBoundParameters.Keys | Where-Object { $ScriptBoundParameters[$_] -is [string] } | Sort-Object)
$SymphonyHomeConfigured = -not [string]::IsNullOrWhiteSpace($env:SYMPHONY_HOME)
$ConfigDirConfigured = -not [string]::IsNullOrWhiteSpace($env:SYMPHONY_TRELLO_CONFIG_DIR)
$WorkspaceRootConfigured = -not [string]::IsNullOrWhiteSpace($env:SYMPHONY_TRELLO_WORKSPACE_ROOT)
$StateHomeConfigured = -not [string]::IsNullOrWhiteSpace($env:SYMPHONY_TRELLO_STATE_HOME)
$ScheduledTaskName = "Symphony for Trello"
$WindowsUserProfile = if ($env:USERPROFILE) { $env:USERPROFILE } else { $env:HOME }
$WindowsProfileRoot = if ($env:APPDATA) { $env:APPDATA } else { Join-Path $WindowsUserProfile "AppData\Roaming" }
$StartupFolder = Join-Path $WindowsProfileRoot "Microsoft\Windows\Start Menu\Programs\Startup"
$StartupCommandPath = Join-Path $StartupFolder "Symphony for Trello.cmd"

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
  $isWindowsPlatform = [System.Runtime.InteropServices.RuntimeInformation]::IsOSPlatform(
    [System.Runtime.InteropServices.OSPlatform]::Windows)
  if (-not $isWindowsPlatform) {
    return $true
  }
  return [regex]::IsMatch($root, "^[A-Za-z]:[\\/]\z") -or [regex]::IsMatch($root, "^\\\\[^\\]+\\[^\\]+\\?$")
}

function Test-BroadSystemPath([string]$Path) {
  if ([string]::IsNullOrEmpty($Path)) {
    return $true
  }
  $trimmedPath = [System.IO.Path]::GetFullPath($Path).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  $isWindowsPlatform = [System.Runtime.InteropServices.RuntimeInformation]::IsOSPlatform(
    [System.Runtime.InteropServices.OSPlatform]::Windows)
  if (-not $isWindowsPlatform) {
    return $trimmedPath -in @("", "/", "/etc", "/home", "/opt", "/root", "/tmp", "/usr", "/var")
  }
  $root = [System.IO.Path]::GetPathRoot($trimmedPath).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  return $trimmedPath.Equals($root, [System.StringComparison]::OrdinalIgnoreCase)
}

function Test-PublicOptionToken([string]$Token) {
  return $Token -in @(
    "-dry-run",
    "--dry-run",
    "-yes",
    "--yes",
    "-yes-local-data",
    "--yes-local-data",
    "-remove-config",
    "--remove-config",
    "-remove-workspaces",
    "--remove-workspaces",
    "-remove-state",
    "--remove-state",
    "-remove-logs",
    "--remove-logs",
    "-remove-all-local-data",
    "--remove-all-local-data",
    "-prefix",
    "--prefix",
    "-bin-dir",
    "--bin-dir",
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
      { $_ -in @("-yes", "--yes") } {
        Register-PublicOption "Yes" $token
        Set-Variable -Name Yes -Value $true -Scope 1
        break
      }
      { $_ -in @("-yes-local-data", "--yes-local-data") } {
        Register-PublicOption "YesLocalData" $token
        Set-Variable -Name YesLocalData -Value $true -Scope 1
        break
      }
      { $_ -in @("-remove-config", "--remove-config") } {
        Register-PublicOption "RemoveConfig" $token
        Set-Variable -Name RemoveConfig -Value $true -Scope 1
        break
      }
      { $_ -in @("-remove-workspaces", "--remove-workspaces") } {
        Register-PublicOption "RemoveWorkspaces" $token
        Set-Variable -Name RemoveWorkspaces -Value $true -Scope 1
        break
      }
      { $_ -in @("-remove-state", "--remove-state", "-remove-logs", "--remove-logs") } {
        Register-PublicOption "RemoveState" $token
        Set-Variable -Name RemoveState -Value $true -Scope 1
        break
      }
      { $_ -in @("-remove-all-local-data", "--remove-all-local-data") } {
        Register-PublicOption "RemoveAllLocalData" $token
        Set-Variable -Name RemoveAllLocalData -Value $true -Scope 1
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

Apply-PublicArgs $RemainingArgs
if ($ScriptBoundParameters.ContainsKey("SymphonyHome")) {
  $SymphonyHomeConfigured = $true
}

if ($Help) {
  @"
Usage:
  powershell -c "irm https://symphony-trello.fmartin.ch/uninstall.ps1 | iex"

Options:
  --dry-run    Print planned actions without deleting files.
  --yes        Do not prompt for installer-managed files.
  --yes-local-data     Do not prompt for cleanup scopes that delete local user data.
  -RemoveConfig        Also remove local .env, workflows, and connected-board manifest.
  -RemoveWorkspaces    Also remove per-card workspaces.
  -RemoveState         Also remove local state and logs.
  -RemoveAllLocalData  Remove config, workspaces, state, and logs.
"@
  exit 0
}

Assert-BinDirOptionValue
Assert-AppPathOptionValues
$SymphonyHome = [System.IO.Path]::GetFullPath($SymphonyHome)
if (-not $Prefix) {
  $Prefix = Join-Path $SymphonyHome "app"
}
$ConfigDir = if ($env:SYMPHONY_TRELLO_CONFIG_DIR) { $env:SYMPHONY_TRELLO_CONFIG_DIR } else { Join-Path $SymphonyHome "config" }
$WorkspaceRoot = if ($env:SYMPHONY_TRELLO_WORKSPACE_ROOT) { $env:SYMPHONY_TRELLO_WORKSPACE_ROOT } else { Join-Path $SymphonyHome "workspaces" }
$StateHome = if ($env:SYMPHONY_TRELLO_STATE_HOME) { $env:SYMPHONY_TRELLO_STATE_HOME } else { Join-Path $SymphonyHome "state" }
if ($RemoveAllLocalData) {
  $RemoveConfig = $true
  $RemoveWorkspaces = $true
  $RemoveState = $true
}
$PrefixConfigured = -not [string]::IsNullOrWhiteSpace($Prefix)
$RawPrefix = $Prefix
$Prefix = [System.IO.Path]::GetFullPath($Prefix)
$ConfigDir = [System.IO.Path]::GetFullPath($ConfigDir)
$WorkspaceRoot = [System.IO.Path]::GetFullPath($WorkspaceRoot)
$BinDir = [System.IO.Path]::GetFullPath($BinDir)
$StateHome = [System.IO.Path]::GetFullPath($StateHome)
$CardRequestsHome = $StateHome.TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar) + "-card-requests"
$AutostartEnvironmentPath = Join-Path $ConfigDir "autostart-env.ps1"
$AutostartScriptPath = Join-Path $BinDir "symphony-trello-autostart.ps1"
$CodexHome = [System.IO.Path]::GetFullPath((Join-Path $SymphonyHome "codex"))
$CodexNpmPrefix = [System.IO.Path]::GetFullPath((Join-Path $SymphonyHome "npm"))
# The installer copies its Codex skill here, marks the directory, and records it in the install
# context, so a later CODEX_HOME change does not hide it. A directory without the marker, or with a
# linked marker, is the user's. uninstall.sh repeats this rule because the uninstallers never start
# Java (ADR 0134). Path.Combine instead of Join-Path, which fails for a drive that is not mapped.
function Get-InstallContextValue([string]$Path, [string]$Key) {
  if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
    return $null
  }
  foreach ($line in Get-Content -LiteralPath $Path -ErrorAction SilentlyContinue) {
    if ($line.StartsWith("$Key=")) {
      return $line.Substring($Key.Length + 1)
    }
  }
  return $null
}

$CodexSkillDir = Get-InstallContextValue (Join-Path $StateHome "install-context.properties") "codex_skill_dir"
if ([string]::IsNullOrWhiteSpace($CodexSkillDir)) {
  $CodexUserHome = if ($env:CODEX_HOME) { $env:CODEX_HOME } else { Join-Path $WindowsUserProfile ".codex" }
  $CodexSkillDir = [System.IO.Path]::Combine($CodexUserHome, "skills", "symphony-trello-board-cards")
}
$CodexSkillDir = [System.IO.Path]::GetFullPath($CodexSkillDir)
$CodexSkillMarker = ".symphony-trello-install"

function Confirm-Step([string]$Prompt, [bool]$AssumeYes = $false) {
  if ($DryRun) {
    return $true
  }
  if ($AssumeYes) {
    return $true
  }
  $answer = Read-Host "$Prompt [y/N]"
  return $answer -match '^[Yy]'
}

function Test-SameOrInsidePath([string]$Child, [string]$Parent) {
  $childPath = [System.IO.Path]::GetFullPath($Child).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  $parentPath = [System.IO.Path]::GetFullPath($Parent).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  return [string]::Equals($childPath, $parentPath, [System.StringComparison]::OrdinalIgnoreCase) -or $childPath.StartsWith($parentPath + [System.IO.Path]::DirectorySeparatorChar, [System.StringComparison]::OrdinalIgnoreCase) -or $childPath.StartsWith($parentPath + [System.IO.Path]::AltDirectorySeparatorChar, [System.StringComparison]::OrdinalIgnoreCase)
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
  if (Test-Path -LiteralPath $normalizedBinDir) {
    $binDirItem = Get-Item -LiteralPath $normalizedBinDir -Force
    if (-not $binDirItem.PSIsContainer) {
      throw "--bin-dir must be a directory."
    }
  }
  foreach ($root in @($Prefix, $ConfigDir, $WorkspaceRoot, $StateHome, $CardRequestsHome)) {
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
  foreach ($root in @($ConfigDir, $WorkspaceRoot, $StateHome, $CardRequestsHome)) {
    if ($root -ne $CardRequestsHome -and (-not (Test-Path -LiteralPath $root)) -and
        ((Test-SameOrInsidePath $normalizedPrefix $root) -or (Test-SameOrInsidePath $root $normalizedPrefix))) {
      throw "--prefix must not overlap Symphony config, workspace, or state directories."
    }
  }
}

function Assert-AppRemovalPreservesCurrentData {
  $conflicts = @()
  $cleanupPaths = @()
  if ((-not $RemoveConfig) -and (Test-Path -LiteralPath $ConfigDir) -and (Test-SameOrInsidePath $ConfigDir $Prefix)) {
    $conflicts += "CONFIG     $ConfigDir"
  } elseif ((-not $YesLocalData) -and (Test-Path -LiteralPath $ConfigDir) -and (Test-SameOrInsidePath $ConfigDir $Prefix)) {
    $cleanupPaths += "CONFIG     $ConfigDir"
  }
  if ((-not $RemoveWorkspaces) -and (Test-Path -LiteralPath $WorkspaceRoot) -and (Test-SameOrInsidePath $WorkspaceRoot $Prefix)) {
    $conflicts += "WORKSPACES $WorkspaceRoot"
  } elseif ((-not $YesLocalData) -and (Test-Path -LiteralPath $WorkspaceRoot) -and (Test-SameOrInsidePath $WorkspaceRoot $Prefix)) {
    $cleanupPaths += "WORKSPACES $WorkspaceRoot"
  }
  foreach ($statePath in @($StateHome, $CardRequestsHome)) {
    if ((-not $RemoveState) -and (Test-Path -LiteralPath $statePath) -and (Test-SameOrInsidePath $statePath $Prefix)) {
      $conflicts += "STATE/LOGS $statePath"
    } elseif ((-not $YesLocalData) -and (Test-Path -LiteralPath $statePath) -and (Test-SameOrInsidePath $statePath $Prefix)) {
      $cleanupPaths += "STATE/LOGS $statePath"
    }
  }
  if ($conflicts.Count -gt 0) {
    [Console]::Error.WriteLine("Refusing to remove app directory because it contains current local data that is preserved by default:`n  $($conflicts -join "`n  ")`nUse a dedicated app checkout path, or pass the matching cleanup scope with --yes-local-data.")
    exit 2
  }
  if ($cleanupPaths.Count -gt 0) {
    Write-Host "The app directory contains local data selected for cleanup:"
    Write-Host "  $($cleanupPaths -join "`n  ")"
    if (-not (Confirm-Step "Remove those local data paths with the app directory?" $YesLocalData)) {
      Write-Host "Skipped cleanup-scoped local data inside the app directory."
      exit 2
    }
  }
}

function Remove-ManagedPath([string]$Path) {
  $safePath = Assert-SafeRemovalPath $Path
  if (Test-Path -LiteralPath $safePath) {
    if ($DryRun) {
      Write-Status "WOULD REMOVE" "  $safePath"
    } else {
      Write-Status "REMOVE" "  $safePath"
    }
    if (-not $DryRun) {
      Remove-Item -Recurse -Force -LiteralPath $safePath
    }
  }
}

function Test-SameFileContent([string]$First, [string]$Second) {
  if ((-not (Test-Path -LiteralPath $First)) -or (-not (Test-Path -LiteralPath $Second))) {
    return $false
  }
  return (Get-FileHash -Algorithm SHA256 -LiteralPath $First).Hash -eq (Get-FileHash -Algorithm SHA256 -LiteralPath $Second).Hash
}

function Test-ManagedCodexWrapper([string]$Path) {
  if (-not (Test-Path -LiteralPath $Path)) {
    return $false
  }
  $content = Get-Content -LiteralPath $Path -Raw -ErrorAction SilentlyContinue
  if ($null -eq $content) {
    return $false
  }
  $encodedPrefix = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($CodexNpmPrefix))
  $quotedPrefix = "'" + $CodexNpmPrefix.Replace("'", "''") + "'"
  return $content.Contains($CodexNpmPrefix) -or
    $content.Contains($quotedPrefix) -or
    $content.Contains("Buffer.from('$encodedPrefix','base64')")
}

function Remove-ManagedCodexArtifacts {
  $codexExe = Join-Path $BinDir "codex.exe"
  $managedCodexExe = Join-Path $CodexHome "bin\codex.exe"
  if (Test-SameFileContent $codexExe $managedCodexExe) {
    Remove-ManagedPath $codexExe
  }
  foreach ($wrapper in @("codex.cmd", "codex.ps1")) {
    $path = Join-Path $BinDir $wrapper
    if (Test-ManagedCodexWrapper $path) {
      Remove-ManagedPath $path
    }
  }
  Remove-ManagedPath $CodexHome
  Remove-ManagedPath $CodexNpmPrefix
}

function Write-ManagedCodexRemovalPlan {
  $printed = $false
  $codexExe = Join-Path $BinDir "codex.exe"
  $managedCodexExe = Join-Path $CodexHome "bin\codex.exe"
  if (Test-SameFileContent $codexExe $managedCodexExe) {
    Write-Status "CODEX CLI" "       $codexExe"
    $printed = $true
  }
  foreach ($wrapper in @("codex.cmd", "codex.ps1")) {
    $path = Join-Path $BinDir $wrapper
    if (Test-ManagedCodexWrapper $path) {
      if ($printed) {
        Write-Host "                  $path"
      } else {
        Write-Status "CODEX CLI" "       $path"
        $printed = $true
      }
    }
  }
  foreach ($path in @($CodexHome, $CodexNpmPrefix)) {
    if (Test-Path -LiteralPath $path) {
      if ($printed) {
        Write-Host "                  $path"
      } else {
        Write-Status "CODEX CLI" "       $path"
        $printed = $true
      }
    }
  }
}

function Test-InstallerManagedCodexSkill {
  $existing = Get-Item -LiteralPath $CodexSkillDir -Force -ErrorAction SilentlyContinue
  if (-not $existing -or $existing.LinkType) {
    return $false
  }
  $marker = Get-Item -LiteralPath ([System.IO.Path]::Combine($CodexSkillDir, $CodexSkillMarker)) -Force -ErrorAction SilentlyContinue
  return $marker -and -not $marker.PSIsContainer -and -not $marker.LinkType
}

function Assert-SafeRemovalPath([string]$Path) {
  if ([string]::IsNullOrWhiteSpace($Path)) {
    throw "Refusing dangerous removal path: $Path"
  }
  $fullPath = [System.IO.Path]::GetFullPath($Path)
  $root = [System.IO.Path]::GetPathRoot($fullPath)
  $trimmedRoot = $root.TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  $trimmed = $fullPath.TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  if ($trimmed -eq $trimmedRoot) {
    $trimmed = $root
  }
  $homePath = [System.IO.Path]::GetFullPath($HOME).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  $currentPath = [System.IO.Path]::GetFullPath((Get-Location).Path).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
  if ([string]::Equals($trimmed, $root, [System.StringComparison]::OrdinalIgnoreCase) -or [string]::Equals($trimmed, $homePath, [System.StringComparison]::OrdinalIgnoreCase) -or [string]::Equals($trimmed, $currentPath, [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "Refusing dangerous removal path: $Path"
  }
  return $trimmed
}

function Get-ResolvedCleanupPath([string]$Path, [int]$Depth = 0) {
  if ($Depth -gt 40) { throw "Cannot validate cleanup path: too many links in $Path" }
  $fullPath = [System.IO.Path]::GetFullPath($Path)
  $root = [System.IO.Path]::GetPathRoot($fullPath)
  $parts = $fullPath.Substring($root.Length).Split([char[]]@([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar), [System.StringSplitOptions]::RemoveEmptyEntries)
  $current = $root
  for ($i = 0; $i -lt $parts.Length; $i++) {
    $current = Join-Path $current $parts[$i]
    $item = Get-Item -LiteralPath $current -Force -ErrorAction SilentlyContinue
    if ($item -and ($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint)) {
      $target = @($item.Target)[0]
      if ([string]::IsNullOrWhiteSpace($target)) { throw "Cannot validate cleanup path: unresolved link $current" }
      if (-not [System.IO.Path]::IsPathRooted($target)) {
        $target = Join-Path (Split-Path -Parent $current) $target
      }
      for ($j = $i + 1; $j -lt $parts.Length; $j++) { $target = Join-Path $target $parts[$j] }
      return Get-ResolvedCleanupPath $target ($Depth + 1)
    }
  }
  return $current
}

function Assert-StateCleanupPreservesData([string]$Preserved, [string]$Scope) {
  $resolvedPreserved = Get-ResolvedCleanupPath $Preserved
  foreach ($selected in @($StateHome, $CardRequestsHome)) {
    $resolvedSelected = Get-ResolvedCleanupPath $selected
    if ((Test-SameOrInsidePath $selected $Preserved) -or (Test-SameOrInsidePath $Preserved $selected) -or
        (Test-SameOrInsidePath $resolvedSelected $resolvedPreserved) -or (Test-SameOrInsidePath $resolvedPreserved $resolvedSelected)) {
      throw "State cleanup overlaps preserved local data: $Preserved. Select and confirm $Scope, or use separate directories."
    }
  }
}

function Assert-RequestedRemovalPaths {
  if ($RemoveConfig) {
    Assert-SafeRemovalPath $ConfigDir | Out-Null
  }
  if ($RemoveWorkspaces) {
    Assert-SafeRemovalPath $WorkspaceRoot | Out-Null
  }
  if ($RemoveState) {
    Assert-SafeRemovalPath $StateHome | Out-Null
    Assert-SafeRemovalPath $CardRequestsHome | Out-Null
    if (-not $RemoveConfig) { Assert-StateCleanupPreservesData $ConfigDir "--remove-config" }
    if (-not $RemoveWorkspaces) { Assert-StateCleanupPreservesData $WorkspaceRoot "--remove-workspaces" }
  }
}

function Assert-CustomPrefixLocalDataCleanup {
  $defaultPrefixForHome = [System.IO.Path]::GetFullPath((Join-Path $SymphonyHome "app"))
  if ((-not $PrefixConfigured) -or [string]::Equals($Prefix, $defaultPrefixForHome, [System.StringComparison]::OrdinalIgnoreCase)) {
    return
  }

  $missing = @()
  if ($RemoveConfig -and (-not $SymphonyHomeConfigured) -and (-not $ConfigDirConfigured)) {
    $missing += "CONFIG: set SYMPHONY_HOME or SYMPHONY_TRELLO_CONFIG_DIR"
  }
  if ($RemoveWorkspaces -and (-not $SymphonyHomeConfigured) -and (-not $WorkspaceRootConfigured)) {
    $missing += "WORKSPACES: set SYMPHONY_HOME or SYMPHONY_TRELLO_WORKSPACE_ROOT"
  }
  if ($RemoveState -and (-not $SymphonyHomeConfigured) -and (-not $StateHomeConfigured)) {
    $missing += "STATE/LOGS: set SYMPHONY_HOME or SYMPHONY_TRELLO_STATE_HOME"
  }
  if ($missing.Count -eq 0) {
    return
  }

  [Console]::Error.WriteLine("Refusing to remove default local data while uninstalling a custom --prefix.`n  $($missing -join "`n  ")`nSet SYMPHONY_HOME to the install home or set the listed local-data environment variables, then rerun.")
  exit 2
}

Assert-AppPaths
Assert-RequestedRemovalPaths
Assert-CommandDirectory
Assert-CustomPrefixLocalDataCleanup

function Test-CommandLineArgument([string]$CommandLine, [string]$Argument) {
  $escaped = [regex]::Escape($Argument)
  return $CommandLine -match "(^|\s)$escaped(\s|$)" -or $CommandLine -match "(^|\s)`"$escaped`"(\s|$)"
}

function Test-ManagedPid([int]$ManagedPid) {
  $marker = "-Dsymphony.trello.managed.app_home=$Prefix"
  $jar = Join-Path $Prefix "target\quarkus-app\quarkus-run.jar"
  $process = Get-CimInstance Win32_Process -Filter "ProcessId = $ManagedPid" -ErrorAction SilentlyContinue
  return $process -and $process.CommandLine -and (Test-CommandLineArgument $process.CommandLine $marker) -and (Test-CommandLineArgument $process.CommandLine $jar)
}

function Stop-AndWaitManagedProcess([int]$ManagedPid) {
  Stop-Process -Id $ManagedPid -ErrorAction SilentlyContinue
  try {
    Wait-Process -Id $ManagedPid -Timeout 15 -ErrorAction Stop
  } catch {
    if (-not (Get-Process -Id $ManagedPid -ErrorAction SilentlyContinue)) {
      return
    }
    Write-Status "KILL" "  pid=$ManagedPid did not stop after SIGTERM"
    Stop-Process -Id $ManagedPid -Force -ErrorAction SilentlyContinue
    try {
      Wait-Process -Id $ManagedPid -Timeout 5 -ErrorAction Stop
    } catch {
      if (Get-Process -Id $ManagedPid -ErrorAction SilentlyContinue) {
        throw
      }
    }
  }
}

# Lifecycle output shows the workflow file name; the trailing 12-hex segment of a pid file name
# is internal state naming, not user-facing context.
function Get-WorkerLabel {
  param([string] $PidFileBaseName)
  if ($PidFileBaseName -match '\.[0-9a-f]{12}$') {
    return $PidFileBaseName.Substring(0, $PidFileBaseName.LastIndexOf('.'))
  }
  return $PidFileBaseName
}

# The helper starts as: java -Dsymphony.trello.card_helper_root=ROOT MAIN_CLASS CONFIG ROOT
# Arguments with spaces are quoted as a whole.
$CardHelperArgumentsPattern = '(?:^|\s)(?:"-Dsymphony\.trello\.card_helper_root=(?<root>[^"]+)"|-Dsymphony\.trello\.card_helper_root=(?<root>\S+))' +
  '\s+ch\.fmartin\.symphony\.trello\.setup\.CardHelperMain\s+(?:"(?<config>[^"]+)"|(?<config>\S+))(?:\s|$)'

function Test-SameDirectory([string]$First, [string]$Second) {
  # Equal spellings need no link lookup, which can fail on cloud-synchronized directories.
  if ((Test-SameOrInsidePath $First $Second) -and (Test-SameOrInsidePath $Second $First)) { return $true }
  return [string]::Equals(
    (Get-ResolvedCleanupPath $First), (Get-ResolvedCleanupPath $Second), [System.StringComparison]::OrdinalIgnoreCase)
}

function Stop-CardHelper {
  $helperHome = Join-Path $StateHome "card-helper"
  # The helper keeps its record next to the state directory it was started with. When the selected state
  # directory is a link, that can be next to the link's target.
  $requestsHomes = @($CardRequestsHome)
  $linkedRequestsHome = (Get-ResolvedCleanupPath $StateHome) + "-card-requests"
  if (-not (Test-SameDirectory $CardRequestsHome $linkedRequestsHome)) { $requestsHomes += $linkedRequestsHome }
  foreach ($directory in @(Get-ChildItem -LiteralPath $requestsHomes -Filter "*-replies" -Directory -ErrorAction SilentlyContinue)) {
    if ($directory.Attributes -band [IO.FileAttributes]::ReparsePoint) { continue }
    $readyPath = Join-Path $directory.FullName "ready.json"
    $readyFile = Get-Item -LiteralPath $readyPath -ErrorAction SilentlyContinue
    if (-not $readyFile -or $readyFile.PSIsContainer -or $readyFile.Length -gt 1024 -or
        ($readyFile.Attributes -band [IO.FileAttributes]::ReparsePoint)) { continue }
    try {
      $ready = Get-Content -LiteralPath $readyPath -Raw | ConvertFrom-Json -ErrorAction Stop
      $helperPid = 0
      if (-not [int]::TryParse([string]$ready.pid, [ref]$helperPid) -or $helperPid -le 0) { continue }
    } catch { continue }
    $process = $null
    try {
      $process = Get-CimInstance Win32_Process -Filter "ProcessId = $helperPid" -ErrorAction Stop
    } catch { $process = $null }
    if (-not $process -or [string]::IsNullOrWhiteSpace($process.CommandLine)) {
      if (Get-Process -Id $helperPid -ErrorAction SilentlyContinue) {
        throw "cannot verify card helper: inspect the recorded process from a trusted terminal before retrying uninstall"
      }
      continue
    }
    # The helper records normalized paths, but the uninstaller may select them by another spelling.
    if ($process.CommandLine -notmatch $CardHelperArgumentsPattern) { continue }
    $recordedRoot = $Matches["root"]
    $recordedConfig = $Matches["config"]
    $helperId = $directory.Name -replace '-replies$', ''
    if (-not (Test-SameDirectory $recordedRoot (Join-Path $helperHome $helperId)) -or
        -not (Test-SameDirectory $recordedConfig $ConfigDir)) { continue }
    if ($DryRun) {
      Write-Status "WOULD STOP" "  trusted card helper pid=$helperPid"
    } else {
      Write-Status "STOP" "  trusted card helper pid=$helperPid"
      Stop-AndWaitManagedProcess $helperPid
    }
  }
}

function Stop-ManagedProcesses {
  $pidFiles = @(Get-ChildItem -LiteralPath $StateHome -Filter "*.pid" -ErrorAction SilentlyContinue)
  foreach ($pidFile in $pidFiles) {
    $pidText = Get-Content -LiteralPath $pidFile.FullName -Raw -ErrorAction SilentlyContinue
    $managedPid = 0
    if (($null -eq $pidText) -or (-not [int]::TryParse($pidText.Trim(), [ref]$managedPid))) {
      Write-Status "SKIP" "  invalid stale pid: $(Get-WorkerLabel $pidFile.BaseName)"
      if (-not $DryRun) {
        Remove-Item -LiteralPath $pidFile.FullName -Force
      }
      continue
    }
    $process = Get-Process -Id $managedPid -ErrorAction SilentlyContinue
    if ($process -and (Test-ManagedPid $managedPid)) {
      if ($DryRun) {
        Write-Status "WOULD STOP" "  $(Get-WorkerLabel $pidFile.BaseName) pid=$managedPid"
      } else {
        Write-Status "STOP" "  $(Get-WorkerLabel $pidFile.BaseName) pid=$managedPid"
        Stop-AndWaitManagedProcess $managedPid
        Remove-Item -LiteralPath $pidFile.FullName -Force
      }
    } elseif ($process) {
      Write-Status "SKIP" "  stale pid does not belong to this install: $(Get-WorkerLabel $pidFile.BaseName) pid=$managedPid"
    } elseif (-not $DryRun) {
      Remove-Item -LiteralPath $pidFile.FullName -Force
    }
  }
}

function Remove-WindowsAutostart {
  $hasStartupCommand = Test-Path -LiteralPath $StartupCommandPath
  $hasAutostartScript = Test-Path -LiteralPath $AutostartScriptPath
  $hasAutostartEnvironment = Test-Path -LiteralPath $AutostartEnvironmentPath
  if ($DryRun) {
    Write-Status "WOULD" " remove Windows Scheduled Task: $ScheduledTaskName"
    if ($hasStartupCommand) {
      Write-Status "WOULD" " remove Windows Startup command: $StartupCommandPath"
    }
    if ($hasAutostartScript) {
      Write-Status "WOULD" " remove Windows autostart launcher: $AutostartScriptPath"
    }
    if ($hasAutostartEnvironment) {
      Write-Status "WOULD" " remove autostart environment snapshot: $AutostartEnvironmentPath"
    }
    return
  }
  if (Get-Command schtasks.exe -ErrorAction SilentlyContinue) {
    Write-Status "STOP" "  Windows Scheduled Task: $ScheduledTaskName"
    Invoke-NativeCommand { & schtasks.exe /End /TN $ScheduledTaskName } | Out-Null
    Invoke-NativeCommand { & schtasks.exe /Delete /TN $ScheduledTaskName /F } | Out-Null
  }
  if ($hasStartupCommand) {
    Remove-ManagedPath $StartupCommandPath
  }
  if ($hasAutostartScript) {
    Remove-ManagedPath $AutostartScriptPath
  }
  if ($hasAutostartEnvironment) {
    Remove-ManagedPath $AutostartEnvironmentPath
  }
}

function Write-WindowsAutostartRemovalPlan {
  Write-Status "SCHEDULED TASK" "  $ScheduledTaskName"
  if (Test-Path -LiteralPath $StartupCommandPath) {
    Write-Status "STARTUP COMMAND" " $StartupCommandPath"
  }
  if (Test-Path -LiteralPath $AutostartScriptPath) {
    Write-Status "AUTOSTART" "       $AutostartScriptPath"
  }
  if (Test-Path -LiteralPath $AutostartEnvironmentPath) {
    Write-Status "AUTOSTART ENV" "   $AutostartEnvironmentPath"
  }
}

Write-Heading "Symphony for Trello uninstall"
Write-Host
Write-Host "App checkout: $Prefix"
Write-Host "Installed CLI: $(Join-Path $BinDir "symphony-trello.ps1")"
Write-Host
if ($DryRun) {
  Write-Heading "Dry run: no files changed."
  Write-Host
}
Write-Heading "Will remove if present:"
Write-Status "APP FILES" "       $Prefix"
Write-Status "CLI EXECUTABLE" "  $(Join-Path $BinDir "symphony-trello.ps1")"
Write-WindowsAutostartRemovalPlan
Write-ManagedCodexRemovalPlan
if (Test-InstallerManagedCodexSkill) { Write-Status "CODEX SKILL" "     $CodexSkillDir" }
Write-Status "WORKERS" "         Managed Symphony workers are stopped before removal"
if ($RemoveConfig) { Write-Status "CONFIG" "          $ConfigDir" }
if ($RemoveWorkspaces) { Write-Status "WORKSPACES" "      $WorkspaceRoot" }
if ($RemoveState) {
  Write-Status "STATE/LOGS" "      $StateHome"
  Write-Status "CARD REQUESTS" "   $CardRequestsHome"
}
Write-Host
Write-Heading "Will preserve:"
if (-not $RemoveConfig) { Write-Status "CONFIG" "          $ConfigDir" }
if (-not $RemoveWorkspaces) { Write-Status "WORKSPACES" "      $WorkspaceRoot" }
if (-not $RemoveState) {
  Write-Status "STATE/LOGS" "      $StateHome"
  Write-Status "CARD REQUESTS" "   $CardRequestsHome"
}
Write-Status "AUTH" "            Codex login/auth files and GitHub auth"
Write-Status "TRELLO" "          Trello boards are not deleted or archived"
Write-Host
if (Confirm-Step "Remove installer-managed app files and CLI executable?" $Yes) {
  if ((Test-Path -LiteralPath $Prefix) -and (-not (Test-Path -LiteralPath (Join-Path $Prefix ".symphony-trello-install")))) {
    throw "Refusing to remove app directory without Symphony installer marker: $Prefix"
  }
  Assert-AppRemovalPreservesCurrentData
  Stop-CardHelper
  Stop-ManagedProcesses
  Remove-WindowsAutostart
  Remove-ManagedPath (Join-Path $BinDir "symphony-trello.ps1")
  Remove-ManagedPath (Join-Path $BinDir "symphony-trello.cmd")
  Remove-ManagedCodexArtifacts
  if (Test-InstallerManagedCodexSkill) { Remove-ManagedPath $CodexSkillDir }
  Remove-ManagedPath $Prefix
} else {
  Write-Host "Skipped installer-managed files."
}

if ($RemoveConfig -and (Test-Path -LiteralPath $ConfigDir)) {
  Write-Host
  if (Confirm-Step "Remove local config, .env files, workflows, and connected-board manifest?" $YesLocalData) {
    Remove-ManagedPath $ConfigDir
  } else {
    Write-Host "Kept local config: $ConfigDir"
  }
}

if ($RemoveWorkspaces -and (Test-Path -LiteralPath $WorkspaceRoot)) {
  Write-Host
  if (Confirm-Step "Remove per-card workspaces?" $YesLocalData) {
    Remove-ManagedPath $WorkspaceRoot
  } else {
    Write-Host "Kept workspaces: $WorkspaceRoot"
  }
}

if ($RemoveState -and ((Test-Path -LiteralPath $StateHome) -or (Test-Path -LiteralPath $CardRequestsHome))) {
  Write-Host
  if (Confirm-Step "Remove local state and logs?" $YesLocalData) {
    if (-not $DryRun) {
      if (Test-Path -LiteralPath $ConfigDir) { Assert-StateCleanupPreservesData $ConfigDir "--remove-config" }
      if (Test-Path -LiteralPath $WorkspaceRoot) { Assert-StateCleanupPreservesData $WorkspaceRoot "--remove-workspaces" }
    }
    Remove-ManagedPath $StateHome
    Remove-ManagedPath $CardRequestsHome
  } else {
    Write-Host "Kept local state and logs: $StateHome"
  }
}

Write-Host
Write-Host "Trello boards were not deleted or archived."
