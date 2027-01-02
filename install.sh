#!/usr/bin/env bash
set -euo pipefail

ORIGINAL_PATH="$PATH"
DEFAULT_VERSION="2.0.0" # x-release-please-version
VERSION="${SYMPHONY_TRELLO_VERSION:-$DEFAULT_VERSION}"
RELEASE_TAG="${SYMPHONY_TRELLO_RELEASE_TAG:-v$VERSION}"
RELEASE_BASE_URL="${SYMPHONY_TRELLO_RELEASE_BASE_URL:-https://github.com/martin-francois/symphony-trello/releases/download/$RELEASE_TAG}"
REPO_URL="${SYMPHONY_TRELLO_REPO_URL:-https://github.com/martin-francois/symphony-trello.git}"
DEFAULT_REF="v$DEFAULT_VERSION"
REF="${SYMPHONY_TRELLO_REF:-$DEFAULT_REF}"
# The signer identity pins the release workflow and branch, so a valid Sigstore bundle from another
# workflow, branch, or repository still fails. ADR 0103 explains the choice.
RELEASE_REPOSITORY="martin-francois/symphony-trello"
RELEASE_SIGNER_IDENTITY="https://github.com/$RELEASE_REPOSITORY/.github/workflows/release-please.yml@refs/heads/main"
FIRST_SIGNED_RELEASE_VERSION="1.2.0"
SECURITY_REPORT_URL="https://github.com/$RELEASE_REPOSITORY/security/advisories/new"
if [[ -n "${SYMPHONY_TRELLO_INSTALL_SOURCE:-}" ]]; then
  INSTALL_SOURCE="$SYMPHONY_TRELLO_INSTALL_SOURCE"
elif [[ -n "${SYMPHONY_TRELLO_REPO_URL:-}" || -n "${SYMPHONY_TRELLO_REF:-}" ]]; then
  INSTALL_SOURCE="source-checkout"
else
  INSTALL_SOURCE="release-archive"
fi
HOME="${HOME:-}"
if [[ -z "$HOME" ]]; then
  echo "HOME must be set to a user home directory before running the installer." >&2
  exit 2
fi
SYMPHONY_HOME_CONFIGURED=false
CONFIG_DIR_CONFIGURED=false
WORKSPACE_ROOT_CONFIGURED=false
STATE_HOME_CONFIGURED=false
BIN_DIR_CONFIGURED=false
APP_DIR_FROM_CONTEXT=false
CONFIG_DIR_FROM_CONTEXT=false
WORKSPACE_ROOT_FROM_CONTEXT=false
STATE_HOME_FROM_CONTEXT=false
BIN_DIR_FROM_CONTEXT=false
SYSTEMD_USER_DIR_FROM_CONTEXT=false
SYSTEMD_SERVICE_PATH_FROM_CONTEXT=false
AUTOSTART_ENV_PATH_FROM_CONTEXT=false
# Names of the location inputs an earlier install recorded; kept when its locations are reused.
INSTALL_OVERRIDES_FROM_CONTEXT=""
[[ -n "${SYMPHONY_HOME:-}" ]] && SYMPHONY_HOME_CONFIGURED=true
[[ -n "${SYMPHONY_TRELLO_CONFIG_DIR:-}" ]] && CONFIG_DIR_CONFIGURED=true
[[ -n "${SYMPHONY_TRELLO_WORKSPACE_ROOT:-}" ]] && WORKSPACE_ROOT_CONFIGURED=true
[[ -n "${SYMPHONY_TRELLO_STATE_HOME:-}" ]] && STATE_HOME_CONFIGURED=true
SYMPHONY_HOME="${SYMPHONY_HOME:-$HOME/.local/share/symphony-trello}"
APP_DIR="$SYMPHONY_HOME/app"
CONFIG_DIR="${SYMPHONY_TRELLO_CONFIG_DIR:-$SYMPHONY_HOME/config}"
WORKSPACE_ROOT="${SYMPHONY_TRELLO_WORKSPACE_ROOT:-$SYMPHONY_HOME/workspaces}"
STATE_HOME="${SYMPHONY_TRELLO_STATE_HOME:-$SYMPHONY_HOME/state}"
BIN_DIR="$HOME/.local/bin"
PREFIX_CONFIGURED=false
LAYOUT_MODE="legacy-xdg"
HOME_LOGICAL="$HOME"
HOME_REAL="$HOME"
CACHE_DIR="$SYMPHONY_HOME/cache"
MICROOS_VAR_ROOT=""
MICROOS_VAR_ROOT_CREATED=false
DRY_RUN=false
DRY_RUN_STOPS_AFTER_PREREQUISITES=false
NO_ONBOARD=false
SKIP_PATH_SETUP=false
OS_NAME=""
OS_ARCH=""
BREW_OPENJDK_BIN=""
CODEX_NPM_PREFIX="$SYMPHONY_HOME/npm"
APT_UPDATED=false
PATH_BLOCK_START="# >>> Symphony for Trello PATH >>>"
PATH_BLOCK_END="# <<< Symphony for Trello PATH <<<"
SYSTEMD_USER_DIR="$HOME/.config/systemd/user"
SYSTEMD_SERVICE_NAME="symphony-trello.service"
SYSTEMD_SERVICE_PATH="$SYSTEMD_USER_DIR/$SYSTEMD_SERVICE_NAME"
AUTOSTART_ENV_PATH="$HOME/.config/symphony-trello/autostart.env"
LAUNCH_AGENT_DIR="$HOME/Library/LaunchAgents"
LAUNCH_AGENT_LABEL="ch.fmartin.symphony-trello"
LAUNCH_AGENT_PATH="$LAUNCH_AGENT_DIR/$LAUNCH_AGENT_LABEL.plist"
INSTALLER_COMPLETION_ENV="SYMPHONY_TRELLO_INSTALLER_COMPLETION"
# Codex reads personal skills from $CODEX_HOME/skills. The marker file tells a later install or the
# uninstaller that this installer owns the skill directory, so a directory the user made stays.
CODEX_SKILL_NAME="symphony-trello-board-cards"
CODEX_SKILL_DIR="${CODEX_HOME:-$HOME/.codex}/skills/$CODEX_SKILL_NAME"
CODEX_SKILL_MARKER=".symphony-trello-install"

# >>> output style >>>
# Colors only accent words that already carry the meaning (OK, NOTE, RUN, ...), so plain output says
# the same thing. NO_COLOR turns color off, CLICOLOR_FORCE turns it on for any output, and otherwise
# color needs a terminal on stdout, CLICOLOR other than 0, and a TERM other than dumb. ADR 0128
# records the palette contrast and this precedence. Keep this block identical in install.sh and
# uninstall.sh.
STYLE_RESET=""
STYLE_ACCENT=""
STYLE_SUCCESS=""
STYLE_ATTENTION=""

output_color_enabled() {
  if [[ -n "${NO_COLOR:-}" ]]; then
    return 1
  fi
  if [[ -n "${CLICOLOR_FORCE:-}" && "$CLICOLOR_FORCE" != 0 ]]; then
    return 0
  fi
  [[ "${CLICOLOR:-}" != 0 && -t 1 && -n "${TERM:-}" && "$TERM" != dumb ]]
}

if output_color_enabled; then
  STYLE_RESET=$'\033[0m'
  STYLE_ACCENT=$'\033[1;38;5;32m'
  STYLE_SUCCESS=$'\033[1;38;5;64m'
  STYLE_ATTENTION=$'\033[1;38;5;166m'
fi

print_heading() {
  printf '%s%s%s\n' "$STYLE_ACCENT" "$1" "$STYLE_RESET"
}

# Prints two spaces, the styled LABEL, then TEXT unchanged. TEXT starts with its own separator so
# the plain output keeps its column layout.
print_status() {
  local label="$1"
  local text="$2"
  local style="$STYLE_ACCENT"
  case "$label" in
  OK) style="$STYLE_SUCCESS" ;;
  NEEDED | NOTE | SKIP | KILL) style="$STYLE_ATTENTION" ;;
  esac
  printf '  %s%s%s%s\n' "$style" "$label" "$STYLE_RESET" "$text"
}
# <<< output style <<<

usage() {
  cat <<USAGE
Usage:
  curl -fsSL https://symphony-trello.fmartin.ch/install.sh | bash
  curl -fsSL https://symphony-trello.fmartin.ch/install.sh | bash -s -- --dry-run

Options:
  --dry-run          Print planned actions without changing files.
  --no-onboard      Install or update the command without running setup-local.
  --no-update-path   Do not edit shell profile files.
  --prefix PATH     App install path. Default: \$SYMPHONY_HOME/app
  --bin-dir PATH    Command directory. Default: ~/.local/bin
  --version VERSION Release version to install without leading v. Default: ${DEFAULT_VERSION}
  --from-source     Install from a Git checkout instead of release assets.
  --repo URL        Git repository URL for --from-source.
  --ref REF         Git ref for --from-source. Default: ${DEFAULT_REF}
  --help            Show this help.

Environment:
  SYMPHONY_HOME      Override the local app/workspace data home.
  SYMPHONY_TRELLO_CONFIG_DIR
                     Override local config and .env directory.
  SYMPHONY_TRELLO_WORKSPACE_ROOT
                     Override per-card workspace directory.
  SYMPHONY_TRELLO_STATE_HOME
                     Override local state and logs directory.
USAGE
}

while [[ $# -gt 0 ]]; do
  case "$1" in
  --dry-run) DRY_RUN=true ;;
  --no-onboard) NO_ONBOARD=true ;;
  --no-update-path) SKIP_PATH_SETUP=true ;;
  --from-source)
    INSTALL_SOURCE="source-checkout"
    ;;
  --version)
    if [[ $# -lt 2 ]]; then
      echo "Missing value for --version" >&2
      exit 2
    fi
    if [[ "$2" == -* ]]; then
      echo "Missing value for --version" >&2
      exit 2
    fi
    VERSION="$2"
    RELEASE_TAG="v$VERSION"
    RELEASE_BASE_URL="${SYMPHONY_TRELLO_RELEASE_BASE_URL:-https://github.com/martin-francois/symphony-trello/releases/download/$RELEASE_TAG}"
    shift
    ;;
  --prefix)
    if [[ $# -lt 2 ]]; then
      echo "Missing value for --prefix" >&2
      exit 2
    fi
    APP_DIR="$2"
    PREFIX_CONFIGURED=true
    shift
    ;;
  --bin-dir)
    if [[ $# -lt 2 ]]; then
      echo "Missing value for --bin-dir" >&2
      exit 2
    fi
    BIN_DIR="$2"
    BIN_DIR_CONFIGURED=true
    shift
    ;;
  --repo)
    if [[ $# -lt 2 ]]; then
      echo "Missing value for --repo" >&2
      exit 2
    fi
    if [[ "$2" == -* ]]; then
      echo "Missing value for --repo" >&2
      exit 2
    fi
    REPO_URL="$2"
    INSTALL_SOURCE="source-checkout"
    shift
    ;;
  --ref)
    if [[ $# -lt 2 ]]; then
      echo "Missing value for --ref" >&2
      exit 2
    fi
    if [[ "$2" == -* ]]; then
      echo "Missing value for --ref" >&2
      exit 2
    fi
    REF="$2"
    INSTALL_SOURCE="source-checkout"
    shift
    ;;
  --help | -h)
    usage
    exit 0
    ;;
  *)
    echo "Unknown option: $1" >&2
    exit 2
    ;;
  esac
  shift
done

# Progress output: one plan, numbered phases, and one result line per milestone. Routine commands
# run without a RUN line and name themselves only when they fail. Commands the user approves or
# answers interactively still print RUN first. ADR 0122 records this output contract.
PLANNED_PHASES=()
PHASE_INDEX=0
PHASE_TITLE=""
PHASE_RECOVERY=""

begin_phase() {
  # The [n/N] total comes from PLANNED_PHASES, so a phase missing from the plan must fail loudly.
  if [[ "${PLANNED_PHASES[$PHASE_INDEX]:-}" != "$1" ]]; then
    printf 'Installer bug: phase "%s" is not next in the planned phases.\n' "$1" >&2
    exit 70
  fi
  PHASE_INDEX=$((PHASE_INDEX + 1))
  PHASE_TITLE="$1"
  PHASE_RECOVERY="$2"
  echo
  print_heading "[$PHASE_INDEX/${#PLANNED_PHASES[@]}] $PHASE_TITLE"
}

# start --all exits with this status when the workers run and only the card helper is missing.
# ADR 0171 records why the two are reported separately.
CARD_HELPER_NOT_STARTED=3
CARD_HELPER_RECOVERY="card-helper start"
CARD_HELPER_RESTART_FAILED=false

report_failed_phase() {
  local status=$?
  if [[ "$status" -ne 0 && -n "$PHASE_TITLE" ]]; then
    {
      echo
      if [[ "$status" -eq "$CARD_HELPER_NOT_STARTED" && "$PHASE_TITLE" == "$WORKER_PHASE_TITLE" ]]; then
        echo "The managed workers were started, but the card helper was not, so symphony-trello card commands are unavailable."
        printf 'Fix the problem above, then run: %s %s\n' "$INSTALLED_COMMAND" "$CARD_HELPER_RECOVERY"
      else
        printf 'Installer stopped during [%s/%s] %s.\n' "$PHASE_INDEX" "${#PLANNED_PHASES[@]}" "$PHASE_TITLE"
        printf '%s\n' "$PHASE_RECOVERY"
      fi
    } >&2
  fi
  finish_interrupted_update "$status"
  release_update_lock
  if [[ -n "${SOURCE_INPUT_MANIFEST:-}" ]] && ! rm -f "$SOURCE_INPUT_MANIFEST"; then
    printf 'cannot remove source input inventory "%s": remove it manually after the installer stops\n' "$SOURCE_INPUT_MANIFEST" >&2
  fi
  if [[ -n "${SOURCE_CHECKOUT:-}" ]] && ! rm -rf "$SOURCE_CHECKOUT"; then
    printf 'cannot remove temporary source checkout "%s": remove it manually after the installer stops\n' "$SOURCE_CHECKOUT" >&2
  fi
  if [[ -n "${STAGING_DIR:-}" ]] && ! rm -rf "$STAGING_DIR"; then
    printf 'cannot remove temporary staging directory "%s": remove it manually after the installer stops\n' "$STAGING_DIR" >&2
  fi
  return "$status"
}

run_with_label() {
  local label="$1" status=0
  shift
  if [[ "$DRY_RUN" == true ]]; then
    return 0
  fi
  "$@" || status=$?
  if [[ "$status" -ne 0 ]]; then
    printf 'Command failed with exit code %s: %s\n' "$status" "$label" >&2
  fi
  return "$status"
}

run() {
  run_with_label "$*" "$@"
}

terminal_available() {
  [[ -e /dev/tty ]] && { : </dev/tty; } 2>/dev/null
}

require_terminal() {
  if ! terminal_available; then
    echo "This step needs an interactive terminal. Rerun the installer from a terminal or pass --no-onboard." >&2
    exit 2
  fi
}

run_interactive() {
  if [[ "$DRY_RUN" == true ]]; then
    return 0
  fi
  require_terminal
  print_status RUN "  $*"
  "$@" </dev/tty
}

run_setup_local_with_deferred_completion() {
  local -x "$INSTALLER_COMPLETION_ENV=defer"
  run_interactive "$BIN_DIR/symphony-trello" setup-local
}

print_installer_completion() {
  local -x "$INSTALLER_COMPLETION_ENV=print"
  run "$BIN_DIR/symphony-trello" setup-local
}

offer_installer_tutorial() {
  # Installation is complete; optional tutorial cancellation must not report a failed worker phase.
  PHASE_TITLE=""
  if [[ "$DRY_RUN" == true || ! -t 1 ]] || ! terminal_available; then
    return 0
  fi
  if ! run_interactive "$BIN_DIR/symphony-trello" tutorial --offer; then
    print_status NOTE "  Installation is complete. Start the tutorial again with: $INSTALLED_COMMAND tutorial"
  fi
}

# Honor a disable request from the beginning of an unattended installation: the stored preference
# covers every later worker, not only processes that inherit the variable. The truthy values repeat
# TelemetryEnvironment in Java because the installer must decide whether to run Java at all, also in
# dry runs and before Java is verified.
apply_telemetry_environment_preference() {
  # Java strips surrounding whitespace, so a value such as "1\r" from a CRLF .env file disables
  # every Java process; trimming here keeps the stored preference in step with that.
  local requested="${SYMPHONY_TRELLO_TELEMETRY_DISABLED:-}"
  requested="${requested#"${requested%%[![:space:]]*}"}"
  requested="${requested%"${requested##*[![:space:]]}"}"
  # Case patterns instead of a lowercase expansion: macOS ships Bash 3, which lacks case conversion.
  case "$requested" in
  1 | [Tt][Rr][Uu][Ee] | [Yy][Ee][Ss] | [Oo][Nn]) ;;
  *) return ;;
  esac
  if [[ "$DRY_RUN" == true ]]; then
    print_status WOULD " run: $BIN_DIR/symphony-trello telemetry disable --yes"
    return
  fi
  if "$BIN_DIR/symphony-trello" telemetry disable --yes </dev/null >/dev/null 2>&1; then
    print_status OK "  Usage reporting disabled (SYMPHONY_TRELLO_TELEMETRY_DISABLED)"
  else
    print_status WARN "  Could not store the usage-reporting preference; processes that inherit SYMPHONY_TRELLO_TELEMETRY_DISABLED stay disabled."
  fi
}

# The names of the location inputs that shaped this installation, for the usage report: names
# only, never values or paths. Explicit inputs count, and so do the names an applied earlier
# context recorded, because its locations are still in use. The command wrapper exports
# SYMPHONY_TRELLO_CONFIG_DIR, SYMPHONY_TRELLO_WORKSPACE_ROOT and SYMPHONY_TRELLO_STATE_HOME for
# itself and marks that with SYMPHONY_TRELLO_APP_HOME, so under the wrapper those three are not
# the user's inputs.
install_override_names() {
  local names="" name
  local under_wrapper=false
  [[ -n "${SYMPHONY_TRELLO_APP_HOME:-}" ]] && under_wrapper=true
  for name in SYMPHONY_HOME SYMPHONY_TRELLO_CONFIG_DIR SYMPHONY_TRELLO_WORKSPACE_ROOT SYMPHONY_TRELLO_STATE_HOME --prefix --bin-dir microos-var; do
    local explicit=false
    case "$name" in
    SYMPHONY_HOME) [[ "$SYMPHONY_HOME_CONFIGURED" == true ]] && explicit=true ;;
    SYMPHONY_TRELLO_CONFIG_DIR) [[ "$CONFIG_DIR_CONFIGURED" == true && "$under_wrapper" != true ]] && explicit=true ;;
    SYMPHONY_TRELLO_WORKSPACE_ROOT) [[ "$WORKSPACE_ROOT_CONFIGURED" == true && "$under_wrapper" != true ]] && explicit=true ;;
    SYMPHONY_TRELLO_STATE_HOME) [[ "$STATE_HOME_CONFIGURED" == true && "$under_wrapper" != true ]] && explicit=true ;;
    --prefix) [[ "$PREFIX_CONFIGURED" == true ]] && explicit=true ;;
    --bin-dir) [[ "$BIN_DIR_CONFIGURED" == true ]] && explicit=true ;;
    microos-var) [[ "$LAYOUT_MODE" == "microos-var" ]] && explicit=true ;;
    esac
    case ",$INSTALL_OVERRIDES_FROM_CONTEXT," in
    *",$name,"*) explicit=true ;;
    esac
    if [[ "$explicit" == true ]]; then
      names="${names:+$names,}$name"
    fi
  done
  printf '%s\n' "$names"
}

write_install_context() {
  if [[ "$DRY_RUN" == true ]]; then
    return
  fi
  mkdir -p "$CONFIG_DIR" "$STATE_HOME" 2>/dev/null || return
  local app_version source_commit_value
  app_version="$(installed_app_version)"
  source_commit_value="$(installed_source_commit)"
  local context_content
  context_content="$(
    {
      printf 'installer=install.sh\n'
      printf 'install_format_version=2\n'
      printf 'layout_mode=%s\n' "$LAYOUT_MODE"
      printf 'home_logical=%s\n' "$HOME_LOGICAL"
      printf 'home_real=%s\n' "$HOME_REAL"
      printf 'install_source=%s\n' "$INSTALL_SOURCE"
      printf 'app_version=%s\n' "$app_version"
      if [[ "$INSTALL_SOURCE" == "release-archive" ]]; then
        printf 'release_tag=%s\n' "$RELEASE_TAG"
        printf 'release_base_url=%s\n' "$RELEASE_BASE_URL"
      elif [[ -n "$source_commit_value" ]]; then
        printf 'source_commit=%s\n' "$source_commit_value"
      fi
      printf 'platform=%s\n' "$(platform_name)"
      printf 'os_name=%s\n' "$OS_NAME"
      printf 'os_arch=%s\n' "$OS_ARCH"
      printf 'repo_url=%s\n' "$REPO_URL"
      printf 'ref=%s\n' "$REF"
      printf 'app_dir=%s\n' "$APP_DIR"
      printf 'config_dir=%s\n' "$CONFIG_DIR"
      printf 'workspace_root=%s\n' "$WORKSPACE_ROOT"
      printf 'state_home=%s\n' "$STATE_HOME"
      printf 'cache_dir=%s\n' "$CACHE_DIR"
      printf 'bin_dir=%s\n' "$BIN_DIR"
      printf 'systemd_user_dir=%s\n' "$SYSTEMD_USER_DIR"
      printf 'systemd_service_path=%s\n' "$SYSTEMD_SERVICE_PATH"
      printf 'autostart_env_path=%s\n' "$AUTOSTART_ENV_PATH"
      printf 'microos_var_root=%s\n' "$MICROOS_VAR_ROOT"
      printf 'created_microos_var_root=%s\n' "$MICROOS_VAR_ROOT_CREATED"
      printf 'install_overrides=%s\n' "$(install_override_names)"
      printf 'dry_run=%s\n' "$DRY_RUN"
      printf 'no_onboard=%s\n' "$NO_ONBOARD"
      printf 'apt_updated=%s\n' "$APT_UPDATED"
      printf 'codex_npm_prefix=%s\n' "$CODEX_NPM_PREFIX"
      printf 'codex_skill_dir=%s\n' "$CODEX_SKILL_DIR"
      printf 'git_available=%s\n' "$(if need git; then echo yes; else echo no; fi)"
      printf 'java_25_available=%s\n' "$(if jdk_compatible; then echo yes; else echo no; fi)"
      printf 'npm_available=%s\n' "$(if need npm; then echo yes; else echo no; fi)"
      printf 'codex_available=%s\n' "$(if need codex; then echo yes; else echo no; fi)"
      printf 'gh_available=%s\n' "$(if need gh; then echo yes; else echo no; fi)"
      printf 'package_manager=%s\n' "$(detected_package_manager)"
    }
  )"
  local context_file
  for context_file in "$INSTALL_CONTEXT_FILE" "$CONFIG_INSTALL_CONTEXT_FILE"; do
    write_install_context_file "$context_file" "$context_content"
  done
  for context_file in "$(default_state_install_context_file)" "$(default_config_install_context_file)"; do
    stable_install_context_file_safe "$context_file" || continue
    write_install_context_file "$context_file" "$context_content"
  done
}

write_install_context_file() {
  local context_file="$1" context_content="$2"
  mkdir -p "$(path_parent "$context_file")" 2>/dev/null || return 0
  printf '%s\n' "$context_content" >"$context_file" || true
}

stable_install_context_file_safe() {
  local context_file="$1" context_dir context_dir_resolved
  context_dir="$(path_parent "$context_file")"
  context_dir_resolved="$(canonicalize_existing_or_future_path "$context_dir")"
  is_broad_system_path "$context_dir_resolved" && return 1
  if path_has_symlink_component "$context_file" && ! trusted_path_root "$context_file"; then
    return 1
  fi
  return 0
}

command_app_version() {
  local output version classpath
  need java || return 1
  classpath="$APP_DIR/target/quarkus-app/quarkus-run.jar:$APP_DIR/target/quarkus-app/app/*:$APP_DIR/target/quarkus-app/lib/main/*:$APP_DIR/target/quarkus-app/quarkus/*"
  output="$(java "-Dsymphony.trello.app.home=$APP_DIR" "-Dsymphony.trello.config.dir=$CONFIG_DIR" -cp "$classpath" ch.fmartin.symphony.trello.setup.TrelloBoardSetupMain --version 2>/dev/null)" || return 1
  version="${output#symphony-trello }"
  if [[ -n "$output" && "$output" != *$'\n'* && "$version" != "$output" && -n "$version" ]]; then
    printf '%s\n' "$version"
    return 0
  fi
  return 1
}

installed_app_version() {
  if command_app_version; then
    return
  fi
  if [[ "$INSTALL_SOURCE" == "release-archive" ]]; then
    printf '%s\n' "$VERSION"
  else
    printf 'unknown\n'
  fi
}

installed_source_commit() {
  if [[ "$INSTALL_SOURCE" != "source-checkout" || ! -d "$APP_DIR/.git" ]] || ! need git; then
    return
  fi
  git -C "$APP_DIR" rev-parse --verify HEAD 2>/dev/null || true
}

supported_symphony_version() {
  local version="$1" number
  # SymphonyVersion stores each core component as a signed Java int.
  local max_component=2147483647
  local -a numbers
  [[ "$version" =~ ^[0-9]+[.][0-9]+[.][0-9]+(-[A-Za-z0-9.-]+)?([+][A-Za-z0-9-]+([.][A-Za-z0-9-]+)*)?$ ]] || return 1
  IFS=. read -r -a numbers <<<"${version%%[-+]*}"
  for number in "${numbers[@]}"; do
    number="${number#"${number%%[!0]*}"}"
    if ((${#number} > ${#max_component})) || { ((${#number} == ${#max_component})) && ((number > max_component)); }; then
      return 1
    fi
  done
}

require_previous_app_version() {
  if [[ "$UPDATING_EXISTING_APP" == true ]] && ! supported_symphony_version "$PREVIOUS_APP_VERSION"; then
    echo 'cannot determine installed Symphony version "--version": repair Java or restore the existing runnable app classes so the command reports a supported version, then retry; workers and the app are unchanged' >&2
    exit 2
  fi
}

reject_major_downgrade() {
  [[ "$UPDATING_EXISTING_APP" == true ]] || return 0
  local previous_major="${PREVIOUS_APP_VERSION%%.*}" target_major="${VERSION%%.*}"
  previous_major="${previous_major#"${previous_major%%[!0]*}"}"
  target_major="${target_major#"${target_major%%[!0]*}"}"
  if ((${previous_major:-0} > ${target_major:-0})); then
    echo "Symphony $PREVIOUS_APP_VERSION is installed, and release $VERSION belongs to an older major version." >&2
    echo "Downgrading to an older major version is not supported. Install a $previous_major.x release instead." >&2
    exit 2
  fi
}

check_generated_workflows() {
  local migration_help
  local -a migrate_command=("$BIN_DIR/symphony-trello" migrate-workflows)
  if [[ "$UPDATING_EXISTING_APP" != true ]]; then
    return
  fi
  echo
  print_heading "Checking generated workflows..."
  if ! migration_help="$("$BIN_DIR/symphony-trello" migrate-workflows --help 2>&1)"; then
    printf '%s\n' "$migration_help" >&2
    echo 'cannot check generated workflows "migrate-workflows --help": command failed; repair the installed command before restarting workers' >&2
    exit 2
  fi
  if ! grep -Eq '^Usage:.* migrate-workflows([[:space:]]|$)' <<<"$migration_help"; then
    print_status NOTE "  This Symphony version cannot check generated workflow bodies."
    return
  fi
  if [[ -n "$PREVIOUS_APP_VERSION" ]]; then
    migrate_command+=(--from-version "$PREVIOUS_APP_VERSION")
  fi
  if [[ "$NO_ONBOARD" == false ]] && terminal_available; then
    run_interactive "${migrate_command[@]}"
  else
    run "${migrate_command[@]}" --non-interactive
  fi
}

prompt_from_terminal() {
  local variable_name="$1"
  local prompt="$2"
  local unavailable_message="${3:-This step needs an interactive terminal. Rerun the installer from a terminal or pass --no-onboard.}"
  local answer
  if ! terminal_available; then
    echo "$unavailable_message" >&2
    exit 2
  fi
  read -r -p "$prompt" answer </dev/tty
  printf -v "$variable_name" '%s' "$answer"
}

need() {
  command -v "$1" >/dev/null 2>&1
}

absolutize_path() {
  case "$1" in
  /*) printf '%s\n' "$1" ;;
  *) printf '%s/%s\n' "$PWD" "$1" ;;
  esac
}

normalize_path() {
  local path="$1"
  local -a parts=()
  local -a normalized=()
  local part
  path="$(absolutize_path "$path")"
  path="${path#/}"
  IFS=/ read -r -a parts <<<"$path"
  for part in ${parts[@]+"${parts[@]}"}; do
    case "$part" in
    "" | .) ;;
    ..)
      if ((${#normalized[@]} > 0)); then
        unset "normalized[$((${#normalized[@]} - 1))]"
      fi
      ;;
    *) normalized+=("$part") ;;
    esac
  done
  if ((${#normalized[@]} == 0)); then
    printf '/\n'
  else
    local IFS=/
    printf '/%s\n' "${normalized[*]}"
  fi
}

same_or_inside_path() {
  local child="$1"
  local parent="$2"
  if [[ "$parent" == "/" ]]; then
    [[ "$child" == /* ]]
    return
  fi
  [[ "$child" == "$parent" || "$child" == "$parent"/* ]]
}

path_parent() {
  local path="$1"
  path="${path%/}"
  if [[ "$path" != */* ]]; then
    printf '.\n'
  elif [[ "$path" == /* && "${path%/*}" == "" ]]; then
    printf '/\n'
  else
    printf '%s\n' "${path%/*}"
  fi
}

script_checkout_dir() {
  local source="${BASH_SOURCE[0]:-}"
  local script_dir script_path
  case "$source" in
  "" | bash | -*) return 1 ;;
  esac
  script_path="$(absolutize_path "$source")"
  script_dir="$(path_parent "$script_path")"
  script_dir="$(normalize_path "$script_dir")"
  if [[ -d "$script_dir/.git" || -f "$script_dir/pom.xml" ]]; then
    printf '%s\n' "$script_dir"
  fi
}

canonicalize_existing_or_future_path() {
  local path directory basename probe suffix depth
  path="$(absolutize_path "$1")"
  depth="${2:-0}"
  if ((depth > 40)); then
    normalize_path "$path"
    return
  fi
  if [[ -e "$path" && ! -L "$path" ]]; then
    if [[ -d "$path" ]]; then
      normalize_path "$(cd -P "$path" && pwd -P)"
    else
      directory="$(path_parent "$path")"
      basename="${path##*/}"
      if [[ -d "$directory" ]]; then
        normalize_path "$(cd -P "$directory" && pwd -P)/$basename"
      else
        normalize_path "$path"
      fi
    fi
    return
  fi
  if [[ -L "$path" ]] && need readlink; then
    local target
    target="$(readlink "$path" || true)"
    if [[ -n "$target" ]]; then
      case "$target" in
      /*) canonicalize_existing_or_future_path "$target" "$((depth + 1))" ;;
      *) canonicalize_existing_or_future_path "$(normalize_path "$(path_parent "$path")/$target")" "$((depth + 1))" ;;
      esac
      return
    fi
  fi
  probe="$path"
  suffix=""
  while [[ ! -e "$probe" && "$probe" != "/" ]]; do
    basename="${probe##*/}"
    suffix="/$basename$suffix"
    probe="$(path_parent "$probe")"
  done
  if [[ -d "$probe" ]]; then
    normalize_path "$(cd -P "$probe" && pwd -P)$suffix"
  elif [[ -e "$probe" ]]; then
    directory="$(path_parent "$probe")"
    basename="${probe##*/}"
    normalize_path "$(cd -P "$directory" && pwd -P)/$basename$suffix"
  else
    normalize_path "$path"
  fi
}

install_context_value() {
  local file="$1" key="$2"
  [[ -f "$file" ]] || return 1
  local line value=""
  while IFS= read -r line || [[ -n "$line" ]]; do
    case "$line" in
    "$key="*) value="${line#"$key="}" ;;
    esac
  done <"$file"
  [[ -n "$value" ]] || return 1
  printf '%s\n' "$value"
}

configured_install_context_candidates() {
  if [[ "$SYMPHONY_HOME_CONFIGURED" == true ]]; then
    printf '%s/state/install-context.properties\n' "$SYMPHONY_HOME"
    printf '%s/config/install-context.properties\n' "$SYMPHONY_HOME"
  fi
  if [[ "$STATE_HOME_CONFIGURED" == true ]]; then
    printf '%s/install-context.properties\n' "$STATE_HOME"
  fi
  if [[ "$CONFIG_DIR_CONFIGURED" == true ]]; then
    printf '%s/install-context.properties\n' "$CONFIG_DIR"
  fi
}

default_state_install_context_file() {
  printf '%s/.local/state/symphony-trello/install-context.properties\n' "$HOME"
}

default_config_install_context_file() {
  printf '%s/.config/symphony-trello/install-context.properties\n' "$HOME"
}

default_systemd_user_dir() {
  local config_home
  config_home="$(absolutize_path "${XDG_CONFIG_HOME:-$HOME/.config}")"
  printf '%s/systemd/user\n' "$config_home"
}

legacy_state_install_context_file() {
  printf '%s/.local/share/symphony-trello/state/install-context.properties\n' "$HOME"
}

default_install_context_candidates() {
  configured_install_context_candidates
  default_state_install_context_file
  default_config_install_context_file
  legacy_state_install_context_file
  local username var_users_root
  if username="$(current_username 2>/dev/null)"; then
    var_users_root="$(microos_var_users_root)"
    printf '%s/%s/state/install-context.properties\n' "$var_users_root" "$username"
    printf '%s/%s/config/install-context.properties\n' "$var_users_root" "$username"
  fi
}

find_existing_install_context() {
  local candidate
  while IFS= read -r candidate; do
    [[ -n "$candidate" && -f "$candidate" ]] || continue
    install_context_candidate_safe "$candidate" || continue
    install_context_replayable "$candidate" || continue
    printf '%s\n' "$candidate"
    return 0
  done < <(default_install_context_candidates)
  return 1
}

install_context_candidate_safe() {
  local candidate="$1"
  case "$candidate" in
  "$(default_state_install_context_file)" | "$(default_config_install_context_file)" | "$(legacy_state_install_context_file)")
    stable_install_context_file_safe "$candidate"
    ;;
  *) return 0 ;;
  esac
}

install_context_replayable() {
  local context_file="$1" format_version key
  format_version="$(install_context_value "$context_file" install_format_version || true)"
  for key in app_dir config_dir workspace_root state_home bin_dir codex_npm_prefix; do
    install_context_value "$context_file" "$key" >/dev/null 2>&1 || return 1
  done
  [[ "$format_version" != "2" ]] || install_context_value "$context_file" cache_dir >/dev/null 2>&1
}

apply_install_context() {
  local context_file="$1" format_version value
  format_version="$(install_context_value "$context_file" install_format_version || true)"
  INSTALL_OVERRIDES_FROM_CONTEXT="$(install_context_value "$context_file" install_overrides || true)"
  value="$(install_context_value "$context_file" layout_mode || true)"
  [[ -n "$value" ]] && LAYOUT_MODE="$value"
  value="$(install_context_value "$context_file" home_logical || true)"
  [[ -n "$value" ]] && HOME_LOGICAL="$value"
  value="$(install_context_value "$context_file" home_real || true)"
  [[ -n "$value" ]] && HOME_REAL="$value"
  if [[ "$PREFIX_CONFIGURED" != true ]]; then
    value="$(install_context_value "$context_file" app_dir || true)"
    if [[ -n "$value" ]]; then
      APP_DIR="$value"
      APP_DIR_FROM_CONTEXT=true
    fi
  fi
  if [[ "$CONFIG_DIR_CONFIGURED" != true ]]; then
    value="$(install_context_value "$context_file" config_dir || true)"
    if [[ -n "$value" ]]; then
      CONFIG_DIR="$value"
      CONFIG_DIR_FROM_CONTEXT=true
    fi
  fi
  if [[ "$WORKSPACE_ROOT_CONFIGURED" != true ]]; then
    value="$(install_context_value "$context_file" workspace_root || true)"
    if [[ -n "$value" ]]; then
      WORKSPACE_ROOT="$value"
      WORKSPACE_ROOT_FROM_CONTEXT=true
    fi
  fi
  if [[ "$STATE_HOME_CONFIGURED" != true ]]; then
    value="$(install_context_value "$context_file" state_home || true)"
    if [[ -n "$value" ]]; then
      STATE_HOME="$value"
      STATE_HOME_FROM_CONTEXT=true
    fi
  fi
  if [[ "$BIN_DIR_CONFIGURED" != true ]]; then
    value="$(install_context_value "$context_file" bin_dir || true)"
    if [[ -n "$value" ]]; then
      BIN_DIR="$value"
      BIN_DIR_FROM_CONTEXT=true
    fi
  fi
  local cache_value=""
  cache_value="$(install_context_value "$context_file" cache_dir || true)"
  [[ -n "$cache_value" ]] && CACHE_DIR="$cache_value"
  value="$(install_context_value "$context_file" codex_npm_prefix || true)"
  if [[ -n "$value" ]]; then
    CODEX_NPM_PREFIX="$value"
    [[ -n "$cache_value" ]] || CACHE_DIR="$value"
  fi
  value="$(install_context_value "$context_file" microos_var_root || true)"
  [[ -n "$value" ]] && MICROOS_VAR_ROOT="$value"
  value="$(install_context_value "$context_file" created_microos_var_root || true)"
  [[ -n "$value" ]] && MICROOS_VAR_ROOT_CREATED="$value"
  value="$(install_context_value "$context_file" systemd_user_dir || true)"
  if [[ -n "$value" ]]; then
    SYSTEMD_USER_DIR="$value"
    SYSTEMD_USER_DIR_FROM_CONTEXT=true
  fi
  value="$(install_context_value "$context_file" systemd_service_path || true)"
  if [[ -n "$value" ]]; then
    SYSTEMD_SERVICE_PATH="$value"
    SYSTEMD_SERVICE_PATH_FROM_CONTEXT=true
  fi
  value="$(install_context_value "$context_file" autostart_env_path || true)"
  if [[ -n "$value" ]]; then
    AUTOSTART_ENV_PATH="$value"
    AUTOSTART_ENV_PATH_FROM_CONTEXT=true
  elif [[ "$CONFIG_DIR_CONFIGURED" != true ]]; then
    AUTOSTART_ENV_PATH="$HOME/.config/symphony-trello/autostart.env"
    AUTOSTART_ENV_PATH_FROM_CONTEXT=true
  fi
  if [[ "$format_version" != "2" ]]; then
    if [[ "$SYSTEMD_USER_DIR_FROM_CONTEXT" != true ]]; then
      SYSTEMD_USER_DIR="$HOME/.config/systemd/user"
      SYSTEMD_USER_DIR_FROM_CONTEXT=true
    fi
    if [[ "$SYSTEMD_SERVICE_PATH_FROM_CONTEXT" != true ]]; then
      SYSTEMD_SERVICE_PATH="$SYSTEMD_USER_DIR/$SYSTEMD_SERVICE_NAME"
      SYSTEMD_SERVICE_PATH_FROM_CONTEXT=true
    fi
    if [[ "$AUTOSTART_ENV_PATH_FROM_CONTEXT" != true ]]; then
      AUTOSTART_ENV_PATH="$HOME/.config/symphony-trello/autostart.env"
      AUTOSTART_ENV_PATH_FROM_CONTEXT=true
    fi
  fi
  if [[ "$LAYOUT_MODE" == "microos-var" && -z "$MICROOS_VAR_ROOT" ]]; then
    if [[ -n "$CACHE_DIR" ]]; then
      MICROOS_VAR_ROOT="$(path_parent "$CACHE_DIR")"
    elif [[ -n "$WORKSPACE_ROOT" ]]; then
      MICROOS_VAR_ROOT="$(path_parent "$WORKSPACE_ROOT")"
    elif [[ -n "$STATE_HOME" ]]; then
      MICROOS_VAR_ROOT="$(path_parent "$STATE_HOME")"
    else
      MICROOS_VAR_ROOT="$(path_parent "$CONFIG_DIR")"
    fi
  fi
}

refresh_service_manager_paths() {
  if [[ "$SYSTEMD_USER_DIR_FROM_CONTEXT" != true ]]; then
    SYSTEMD_USER_DIR="$(default_systemd_user_dir)"
  fi
  if [[ "$SYSTEMD_SERVICE_PATH_FROM_CONTEXT" != true ]]; then
    SYSTEMD_SERVICE_PATH="$SYSTEMD_USER_DIR/$SYSTEMD_SERVICE_NAME"
  fi
  if [[ "$AUTOSTART_ENV_PATH_FROM_CONTEXT" != true ]]; then
    AUTOSTART_ENV_PATH="$CONFIG_DIR/autostart.env"
  fi
  SYSTEMD_USER_DIR="$(absolutize_path "$SYSTEMD_USER_DIR")"
  SYSTEMD_SERVICE_PATH="$(absolutize_path "$SYSTEMD_SERVICE_PATH")"
  AUTOSTART_ENV_PATH="$(absolutize_path "$AUTOSTART_ENV_PATH")"
}

install_context_app_matches_selected_app() {
  local context_file="$1" context_app
  context_app="$(install_context_value "$context_file" app_dir || true)"
  [[ -n "$context_app" ]] || return 1
  [[ "$(canonicalize_existing_or_future_path "$context_app")" == "$(canonicalize_existing_or_future_path "$APP_DIR")" ]]
}

current_username() {
  local username
  if [[ -n "${SYMPHONY_TRELLO_TEST_USER:-}" ]]; then
    username="$SYMPHONY_TRELLO_TEST_USER"
  else
    username="$(id -un)"
  fi
  if [[ -z "$username" || "$username" == "." || "$username" == ".." || "$username" == */* ||
    "$username" != "${username//[$'\001'-$'\037'$'\177']/}" ]]; then
    echo "Could not determine a safe local username for the MicroOS data root." >&2
    exit 2
  fi
  printf '%s\n' "$username"
}

current_groupname() {
  if [[ -n "${SYMPHONY_TRELLO_TEST_GROUP:-}" ]]; then
    printf '%s\n' "$SYMPHONY_TRELLO_TEST_GROUP"
  else
    id -gn
  fi
}

microos_var_path() {
  printf '%s\n' "${SYMPHONY_TRELLO_TEST_VAR_PATH:-/var}"
}

microos_var_users_root() {
  printf '%s\n' "${SYMPHONY_TRELLO_TEST_VAR_USERS_ROOT:-$(microos_var_path)/lib/symphony-trello/users}"
}

path_is_under_microos_var() {
  local path var_path
  path="$(canonicalize_existing_or_future_path "$1")"
  var_path="$(canonicalize_existing_or_future_path "$(microos_var_path)")"
  same_or_inside_path "$path" "$var_path"
}

filesystem_probe_path() {
  local path="$1"
  while [[ ! -e "$path" && "$path" != "/" ]]; do
    path="$(path_parent "$path")"
  done
  printf '%s\n' "$path"
}

filesystem_source_for_path() {
  local name="$1" path="$2"
  local override="SYMPHONY_TRELLO_TEST_${name}_FS_SOURCE"
  if [[ -n "${!override:-}" ]]; then
    printf '%s\n' "${!override}"
    return
  fi
  df -P "$(filesystem_probe_path "$path")" 2>/dev/null | awk 'NR == 2 { print $1 }'
}

filesystem_size_kb_for_path() {
  local name="$1" path="$2"
  local override="SYMPHONY_TRELLO_TEST_${name}_SIZE_KB"
  if [[ -n "${!override:-}" ]]; then
    printf '%s\n' "${!override}"
    return
  fi
  df -Pk "$(filesystem_probe_path "$path")" 2>/dev/null | awk 'NR == 2 { print $2 }'
}

microos_storage_like() {
  [[ "$OS_NAME" == "Linux" ]] || return 1
  [[ "${SYMPHONY_TRELLO_TEST_VAR_WRITABLE:-true}" == true ]] || return 1
  local home_source root_source var_source home_size var_size
  home_source="$(filesystem_source_for_path HOME "$HOME")"
  root_source="$(filesystem_source_for_path ROOT /)"
  var_source="$(filesystem_source_for_path VAR "$(microos_var_path)")"
  home_size="$(filesystem_size_kb_for_path HOME "$HOME")"
  var_size="$(filesystem_size_kb_for_path VAR "$(microos_var_path)")"
  [[ -n "$home_source" && -n "$root_source" && -n "$var_source" ]] || return 1
  [[ "$home_source" == "$root_source" && "$var_source" != "$root_source" ]] || return 1
  [[ "$home_size" =~ ^[0-9]+$ && "$var_size" =~ ^[0-9]+$ ]] || return 1
  ((var_size > home_size))
}

microos_distribution_like() {
  [[ "$OS_NAME" == "Linux" ]] || return 1
  local id id_like pretty
  id="$(os_release_id)"
  id_like="$(os_release_id_like)"
  pretty="$(os_release_pretty_name)"
  case " $id $id_like $pretty " in
  *[Mm]icro[Oo][Ss]* | *[Ll]eap-[Mm]icro* | *[Ll]eap\ [Mm]icro* | *[Ss][Ll]-[Mm]icro* | *[Aa]eon* | *[Kk]alpa* | *"SLE Micro"* | *"SUSE Linux Enterprise Micro"*) return 0 ;;
  *) return 1 ;;
  esac
}

microos_like_layout() {
  microos_distribution_like
}

apply_generic_xdg_layout() {
  local data_home config_home state_home_base cache_home
  data_home="${XDG_DATA_HOME:-$HOME/.local/share}"
  config_home="${XDG_CONFIG_HOME:-$HOME/.config}"
  state_home_base="${XDG_STATE_HOME:-$HOME/.local/state}"
  cache_home="${XDG_CACHE_HOME:-$HOME/.cache}"
  LAYOUT_MODE="${LAYOUT_MODE:-generic-xdg}"
  if [[ "$SYMPHONY_HOME_CONFIGURED" != true ]]; then
    SYMPHONY_HOME="$data_home/symphony-trello"
  fi
  if [[ "$PREFIX_CONFIGURED" != true ]]; then
    APP_DIR="$SYMPHONY_HOME/app"
  fi
  if [[ "$SYMPHONY_HOME_CONFIGURED" == true ]]; then
    [[ "$CONFIG_DIR_CONFIGURED" == true ]] || CONFIG_DIR="$SYMPHONY_HOME/config"
    [[ "$WORKSPACE_ROOT_CONFIGURED" == true ]] || WORKSPACE_ROOT="$SYMPHONY_HOME/workspaces"
    [[ "$STATE_HOME_CONFIGURED" == true ]] || STATE_HOME="$SYMPHONY_HOME/state"
    CACHE_DIR="$SYMPHONY_HOME/cache"
  else
    [[ "$CONFIG_DIR_CONFIGURED" == true ]] || CONFIG_DIR="$config_home/symphony-trello"
    [[ "$WORKSPACE_ROOT_CONFIGURED" == true ]] || WORKSPACE_ROOT="$SYMPHONY_HOME/workspaces"
    [[ "$STATE_HOME_CONFIGURED" == true ]] || STATE_HOME="$state_home_base/symphony-trello"
    CACHE_DIR="$cache_home/symphony-trello"
  fi
  [[ "$BIN_DIR_CONFIGURED" == true ]] || BIN_DIR="$HOME/.local/bin"
  if [[ "$SYMPHONY_HOME_CONFIGURED" == true ]]; then
    CODEX_NPM_PREFIX="$SYMPHONY_HOME/npm"
  else
    CODEX_NPM_PREFIX="$CACHE_DIR/npm"
  fi
}

apply_microos_var_layout() {
  local username root
  username="$(current_username)"
  root="$(microos_var_users_root)/$username"
  MICROOS_VAR_ROOT="$root"
  LAYOUT_MODE="microos-var"
  SYMPHONY_HOME="$root/data"
  [[ "$PREFIX_CONFIGURED" == true ]] || APP_DIR="$SYMPHONY_HOME/app"
  [[ "$CONFIG_DIR_CONFIGURED" == true ]] || CONFIG_DIR="$root/config"
  [[ "$WORKSPACE_ROOT_CONFIGURED" == true ]] || WORKSPACE_ROOT="$root/workspaces"
  [[ "$STATE_HOME_CONFIGURED" == true ]] || STATE_HOME="$root/state"
  CACHE_DIR="$root/cache"
  [[ "$BIN_DIR_CONFIGURED" == true ]] || BIN_DIR="$HOME/.local/bin"
  CODEX_NPM_PREFIX="$CACHE_DIR/npm"
}

choose_default_layout() {
  local existing_context microos_storage=false microos_home_on_var=false
  HOME_LOGICAL="$HOME"
  HOME_REAL="$(canonicalize_existing_or_future_path "$HOME")"
  existing_context="$(find_existing_install_context || true)"
  if [[ -n "$existing_context" ]]; then
    if [[ "$SYMPHONY_HOME_CONFIGURED" != true && "$PREFIX_CONFIGURED" != true ]] ||
      install_context_app_matches_selected_app "$existing_context"; then
      apply_install_context "$existing_context"
      return
    fi
  fi
  if [[ "$SYMPHONY_HOME_CONFIGURED" == true ]]; then
    LAYOUT_MODE="custom-env"
    apply_generic_xdg_layout
    return
  fi
  if microos_storage_like; then
    microos_storage=true
  fi
  if path_is_under_microos_var "$HOME_REAL"; then
    microos_home_on_var=true
  fi
  if [[ "$microos_storage" == true && "$microos_home_on_var" != true ]]; then
    apply_microos_var_layout
    return
  fi
  if [[ "$PREFIX_CONFIGURED" == true ]]; then
    LAYOUT_MODE="custom-flags"
    apply_generic_xdg_layout
    return
  fi
  if [[ "$microos_home_on_var" == true ]] && microos_like_layout; then
    LAYOUT_MODE="microos-home-var"
  else
    LAYOUT_MODE="generic-xdg"
  fi
  apply_generic_xdg_layout
}

trusted_path_root() {
  local path="$1" resolved_path home_real microos_root_real
  resolved_path="$(canonicalize_existing_or_future_path "$path")"
  home_real="$(canonicalize_existing_or_future_path "$HOME")"
  if same_or_inside_path "$resolved_path" "$home_real"; then
    return 0
  fi
  if [[ -n "$MICROOS_VAR_ROOT" ]]; then
    microos_root_real="$(canonicalize_existing_or_future_path "$MICROOS_VAR_ROOT")"
    same_or_inside_path "$resolved_path" "$microos_root_real" && return 0
  fi
  return 1
}

validate_symlinked_path_target() {
  local raw_path="$1" message="$2" explicit="${3:-false}"
  if path_has_symlink_component "$raw_path"; then
    local resolved_path
    resolved_path="$(canonicalize_existing_or_future_path "$raw_path")"
    if is_broad_system_path "$resolved_path"; then
      echo "$message" >&2
      exit 2
    fi
    [[ "$explicit" == true ]] && return
    if ! trusted_path_root "$raw_path"; then
      echo "$message" >&2
      exit 2
    fi
  fi
}

path_has_symlink_component() {
  local path="$1"
  local current="/"
  local part
  local -a parts=()
  path="$(absolutize_path "$path")"
  path="${path#/}"
  IFS=/ read -r -a parts <<<"$path"
  for part in ${parts[@]+"${parts[@]}"}; do
    case "$part" in
    "" | .) continue ;;
    ..)
      current="${current%/*}"
      [[ -n "$current" ]] || current="/"
      continue
      ;;
    esac
    current="${current%/}/$part"
    if [[ -L "$current" ]]; then
      return 0
    fi
    if [[ ! -e "$current" ]]; then
      return 1
    fi
  done
  return 1
}

is_blank() {
  local value="$1"
  value="${value// /}"
  value="${value//$'\t'/}"
  value="${value//$'\n'/}"
  value="${value//$'\r'/}"
  value="${value//$'\v'/}"
  value="${value//$'\f'/}"
  [[ -z "$value" ]]
}

has_space_or_control() {
  local value="$1"
  case "$value" in
  *" "* | *$'\t'* | *$'\n'* | *$'\r'* | *$'\v'* | *$'\f'*) return 0 ;;
  esac
  [[ "$value" != "${value//[$'\001'-$'\037'$'\177']/}" ]]
}

has_control() {
  local value="$1"
  [[ "$value" != "${value//[$'\001'-$'\037'$'\177']/}" ]]
}

has_space() {
  [[ "$1" == *" "* ]]
}

validate_bin_dir_option_value() {
  if is_blank "$BIN_DIR"; then
    echo "--bin-dir must not be blank." >&2
    exit 2
  fi
  if has_control "$BIN_DIR"; then
    echo "--bin-dir must not contain control characters." >&2
    exit 2
  fi
  case "$BIN_DIR" in
  /*) ;;
  *)
    echo "--bin-dir must be an absolute path." >&2
    exit 2
    ;;
  esac
}

validate_app_path_option_values() {
  if is_blank "$APP_DIR"; then
    echo "--prefix must not be blank." >&2
    exit 2
  fi
  if has_control "$SYMPHONY_HOME" || has_control "$APP_DIR" || has_control "$CONFIG_DIR" || has_control "$WORKSPACE_ROOT" || has_control "$STATE_HOME"; then
    echo "Installer app, config, workspace, and state paths must not contain control characters." >&2
    exit 2
  fi
  if [[ "$PREFIX_CONFIGURED" == true ]]; then
    case "$APP_DIR" in
    /*) ;;
    *)
      echo "--prefix must be an absolute path." >&2
      exit 2
      ;;
    esac
  fi
}

is_broad_system_path() {
  local path="$1" directory
  # A path below / that was joined from its parent starts with two slashes.
  while [[ "$path" == //* ]]; do path="${path#/}"; done
  case "$path" in
  / | /bin | /boot | /dev | /etc | /home | /lib | /lib64 | /opt | /proc | /root | /run | /sbin | /sys | /tmp | /usr | /usr/bin | /usr/lib | /usr/lib64 | /usr/sbin | /var) return 0 ;;
  esac
  [[ "${SYMPHONY_TRELLO_TEST_OS:-$(uname -s)}" == Darwin ]] || return 1
  # macOS reaches these directories by several names: it ignores case, links /etc, /tmp and /var into
  # /private, and shows the data volume at /. Therefore compare the directories, not only the names.
  for directory in / /Applications /Library /System /System/Volumes /System/Volumes/Data /Users /Volumes \
    /bin /dev /etc /home /opt /private /private/etc /private/tmp /private/var /sbin /tmp /usr /usr/bin \
    /usr/lib /usr/sbin /var; do
    if [[ "$path" == "$directory" || "$path" -ef "$directory" ]]; then
      return 0
    fi
  done
  return 1
}

validate_app_paths() {
  local raw_app_dir app_dir app_dir_resolved app_dir_explicit home_dir home_dir_resolved symphony_home symphony_home_resolved
  local checkout_dir checkout_dir_resolved root root_resolved root_explicit
  local cache_dir cache_dir_resolved codex_npm_prefix codex_npm_prefix_resolved cache_explicit
  raw_app_dir="$APP_DIR"
  app_dir="$(normalize_path "$APP_DIR")"
  app_dir_resolved="$(canonicalize_existing_or_future_path "$raw_app_dir")"
  app_dir_explicit=false
  [[ "$SYMPHONY_HOME_CONFIGURED" == true || "$PREFIX_CONFIGURED" == true || "$APP_DIR_FROM_CONTEXT" == true ]] &&
    app_dir_explicit=true
  home_dir="$(normalize_path "$HOME")"
  home_dir_resolved="$(canonicalize_existing_or_future_path "$HOME")"
  symphony_home="$(normalize_path "$SYMPHONY_HOME")"
  symphony_home_resolved="$(canonicalize_existing_or_future_path "$SYMPHONY_HOME")"
  checkout_dir="$(script_checkout_dir || true)"
  checkout_dir_resolved=""
  [[ -n "$checkout_dir" ]] && checkout_dir_resolved="$(canonicalize_existing_or_future_path "$checkout_dir")"
  if is_broad_system_path "$app_dir" ||
    is_broad_system_path "$app_dir_resolved" ||
    is_broad_system_path "$symphony_home" ||
    is_broad_system_path "$symphony_home_resolved" ||
    [[ "$app_dir" == "$home_dir" || "$symphony_home" == "$home_dir" ||
      "$app_dir_resolved" == "$home_dir_resolved" || "$symphony_home_resolved" == "$home_dir_resolved" ||
      (-n "$checkout_dir" && "$app_dir" == "$checkout_dir") ||
      (-n "$checkout_dir_resolved" && "$app_dir_resolved" == "$checkout_dir_resolved") ]]; then
    echo "--prefix must point to a dedicated app checkout directory." >&2
    exit 2
  fi
  if [[ -L "$raw_app_dir" || -L "$app_dir" ]]; then
    echo "--prefix must not be a symlink." >&2
    exit 2
  fi
  validate_symlinked_path_target "$raw_app_dir" "--prefix must resolve inside the user home or Symphony MicroOS data root." "$app_dir_explicit"
  validate_symlinked_path_target "$app_dir" "--prefix must resolve inside the user home or Symphony MicroOS data root." "$app_dir_explicit"
  if [[ -e "$app_dir" && ! -d "$app_dir" ]]; then
    echo "--prefix must be a directory." >&2
    exit 2
  fi
  for root in "$CONFIG_DIR" "$WORKSPACE_ROOT" "$STATE_HOME"; do
    root_resolved="$(canonicalize_existing_or_future_path "$root")"
    root="$(normalize_path "$root")"
    if is_broad_system_path "$root_resolved"; then
      echo "Symphony config, workspace, and state paths must point to dedicated directories." >&2
      exit 2
    fi
    root_explicit=false
    case "$root" in
    "$(normalize_path "$CONFIG_DIR")")
      [[ "$SYMPHONY_HOME_CONFIGURED" == true || "$CONFIG_DIR_CONFIGURED" == true || "$CONFIG_DIR_FROM_CONTEXT" == true ]] &&
        root_explicit=true
      ;;
    "$(normalize_path "$WORKSPACE_ROOT")")
      [[ "$SYMPHONY_HOME_CONFIGURED" == true || "$WORKSPACE_ROOT_CONFIGURED" == true || "$WORKSPACE_ROOT_FROM_CONTEXT" == true ]] &&
        root_explicit=true
      ;;
    "$(normalize_path "$STATE_HOME")")
      [[ "$SYMPHONY_HOME_CONFIGURED" == true || "$STATE_HOME_CONFIGURED" == true || "$STATE_HOME_FROM_CONTEXT" == true ]] &&
        root_explicit=true
      ;;
    esac
    validate_symlinked_path_target "$root" "Symphony config, workspace, and state paths must resolve inside the user home or Symphony MicroOS data root." "$root_explicit"
    if same_or_inside_path "$app_dir_resolved" "$root_resolved" || same_or_inside_path "$root_resolved" "$app_dir_resolved"; then
      echo "--prefix must not overlap Symphony config, workspace, or state directories." >&2
      exit 2
    fi
  done
  cache_dir="$(normalize_path "$CACHE_DIR")"
  cache_dir_resolved="$(canonicalize_existing_or_future_path "$CACHE_DIR")"
  codex_npm_prefix="$(normalize_path "$CODEX_NPM_PREFIX")"
  codex_npm_prefix_resolved="$(canonicalize_existing_or_future_path "$CODEX_NPM_PREFIX")"
  if is_broad_system_path "$cache_dir" ||
    is_broad_system_path "$cache_dir_resolved" ||
    is_broad_system_path "$codex_npm_prefix" ||
    is_broad_system_path "$codex_npm_prefix_resolved" ||
    [[ "$cache_dir" == "$home_dir" || "$codex_npm_prefix" == "$home_dir" ||
      "$cache_dir_resolved" == "$home_dir_resolved" || "$codex_npm_prefix_resolved" == "$home_dir_resolved" ]]; then
    echo "Symphony cache and managed npm paths must point to dedicated directories." >&2
    exit 2
  fi
  cache_explicit=false
  [[ "$SYMPHONY_HOME_CONFIGURED" == true ]] && cache_explicit=true
  validate_symlinked_path_target "$CACHE_DIR" "Symphony cache and managed npm paths must resolve inside the user home or Symphony MicroOS data root." "$cache_explicit"
  validate_symlinked_path_target "$CODEX_NPM_PREFIX" "Symphony cache and managed npm paths must resolve inside the user home or Symphony MicroOS data root." "$cache_explicit"
  for root in "$APP_DIR" "$CONFIG_DIR" "$WORKSPACE_ROOT" "$STATE_HOME"; do
    root_resolved="$(canonicalize_existing_or_future_path "$root")"
    if [[ "$root_resolved" == "$app_dir_resolved" &&
      "$SYMPHONY_HOME_CONFIGURED" == true &&
      "$app_dir_resolved" == "$symphony_home_resolved" ]]; then
      continue
    fi
    if same_or_inside_path "$cache_dir_resolved" "$root_resolved" ||
      same_or_inside_path "$root_resolved" "$cache_dir_resolved" ||
      same_or_inside_path "$codex_npm_prefix_resolved" "$root_resolved" ||
      same_or_inside_path "$root_resolved" "$codex_npm_prefix_resolved"; then
      echo "Symphony cache and managed npm paths must not overlap Symphony app, config, workspace, or state directories." >&2
      exit 2
    fi
  done
}

validate_command_directory() {
  local bin_dir bin_dir_resolved bin_dir_explicit home_dir home_dir_resolved checkout_dir checkout_dir_resolved root root_resolved
  bin_dir="$(normalize_path "$BIN_DIR")"
  bin_dir_resolved="$(canonicalize_existing_or_future_path "$BIN_DIR")"
  home_dir="$(normalize_path "$HOME")"
  home_dir_resolved="$(canonicalize_existing_or_future_path "$HOME")"
  checkout_dir="$(script_checkout_dir || true)"
  checkout_dir_resolved=""
  [[ -n "$checkout_dir" ]] && checkout_dir_resolved="$(canonicalize_existing_or_future_path "$checkout_dir")"
  if [[ "$bin_dir" == "/" || "$bin_dir" == "$home_dir" || "$bin_dir_resolved" == "$home_dir_resolved" ||
    (-n "$checkout_dir" && "$bin_dir" == "$checkout_dir") ||
    (-n "$checkout_dir_resolved" && "$bin_dir_resolved" == "$checkout_dir_resolved") ]]; then
    echo "--bin-dir must point to a dedicated command directory." >&2
    exit 2
  fi
  if is_broad_system_path "$bin_dir_resolved" || is_broad_system_path "$bin_dir"; then
    echo "--bin-dir must point to a dedicated command directory." >&2
    exit 2
  fi
  bin_dir_explicit=false
  [[ "$BIN_DIR_CONFIGURED" == true || "$BIN_DIR_FROM_CONTEXT" == true ]] && bin_dir_explicit=true
  validate_symlinked_path_target "$BIN_DIR" "--bin-dir must resolve inside the user home or Symphony MicroOS data root." "$bin_dir_explicit"
  validate_symlinked_path_target "$bin_dir" "--bin-dir must resolve inside the user home or Symphony MicroOS data root." "$bin_dir_explicit"
  if [[ -e "$bin_dir" && ! -d "$bin_dir" ]]; then
    echo "--bin-dir must be a directory." >&2
    exit 2
  fi
  for root in "$APP_DIR" "$CONFIG_DIR" "$WORKSPACE_ROOT" "$STATE_HOME"; do
    root_resolved="$(canonicalize_existing_or_future_path "$root")"
    if same_or_inside_path "$bin_dir_resolved" "$root_resolved" || same_or_inside_path "$root_resolved" "$bin_dir_resolved"; then
      echo "--bin-dir must not overlap Symphony app, config, workspace, or state directories." >&2
      exit 2
    fi
  done
}

is_local_git_repo() {
  local value="$1"
  [[ -d "$value" && (-e "$value/.git" || (-f "$value/HEAD" && -d "$value/objects")) ]]
}

validate_repo_source() {
  local value="$1"
  if is_blank "$value"; then
    echo "--repo must not be blank." >&2
    exit 2
  fi
  if [[ "$value" == -* ]]; then
    echo "Missing value for --repo" >&2
    exit 2
  fi
  if has_control "$value"; then
    echo "--repo must be a URL or local Git path without whitespace or control characters." >&2
    exit 2
  fi
  if is_local_git_repo "$value"; then
    return
  fi
  if has_space "$value"; then
    echo "--repo must be a URL or local Git path without whitespace or control characters." >&2
    exit 2
  fi
  case "$value" in
  *://* | *@*:*) return ;;
  esac
  echo "--repo must be a URL or existing local Git repository path." >&2
  exit 2
}

validate_ref_source() {
  local value="$1"
  if is_blank "$value"; then
    echo "--ref must not be blank." >&2
    exit 2
  fi
  if [[ "$value" == -* ]]; then
    echo "Missing value for --ref" >&2
    exit 2
  fi
  if has_space_or_control "$value"; then
    echo "--ref must not contain whitespace or control characters." >&2
    exit 2
  fi
  if [[ "$value" == refs/* || "$value" == origin/* || "$value" == /* || "$value" == */ || "$value" == *..* || "$value" == *//* || "$value" == *./* || "$value" == *. || "$value" == .* || "$value" == */.* || "$value" == *.lock || "$value" == *.lock/* || "$value" == *"@{"* ]]; then
    echo "--ref must be a branch, tag, or commit without Git namespace prefixes or path traversal." >&2
    exit 2
  fi
  if [[ ! "$value" =~ ^[A-Za-z0-9][A-Za-z0-9._/+,%=@-]*$ ]]; then
    echo "--ref contains unsupported characters." >&2
    exit 2
  fi
}

validate_source_inputs() {
  validate_repo_source "$REPO_URL"
  validate_ref_source "$REF"
}

validate_release_inputs() {
  case "$INSTALL_SOURCE" in
  release | release-archive) INSTALL_SOURCE="release-archive" ;;
  source | source-checkout) INSTALL_SOURCE="source-checkout" ;;
  *)
    echo "SYMPHONY_TRELLO_INSTALL_SOURCE must be release-archive or source-checkout." >&2
    exit 2
    ;;
  esac
  if [[ "$INSTALL_SOURCE" == "source-checkout" ]]; then
    return
  fi
  if is_blank "$VERSION"; then
    echo "--version must not be blank." >&2
    exit 2
  fi
  if has_space_or_control "$VERSION" || [[ ! "$VERSION" =~ ^[0-9]+[.][0-9]+[.][0-9]+([-+][A-Za-z0-9._-]+)?$ ]]; then
    echo "--version must be a semantic version without the leading v." >&2
    exit 2
  fi
  if is_blank "$RELEASE_BASE_URL" || has_space_or_control "$RELEASE_BASE_URL"; then
    echo "SYMPHONY_TRELLO_RELEASE_BASE_URL must be a URL without whitespace or control characters." >&2
    exit 2
  fi
  if [[ "$RELEASE_BASE_URL" != *://* && "$RELEASE_BASE_URL" != file://* ]]; then
    echo "SYMPHONY_TRELLO_RELEASE_BASE_URL must be a URL." >&2
    exit 2
  fi
}

display_repo_source() {
  local value="$1"
  local scheme rest userinfo
  if [[ "$value" == *://* ]]; then
    scheme="${value%%://*}"
    rest="${value#*://}"
    userinfo="${rest%%@*}"
    if [[ "$rest" == *@* && "$userinfo" != */* ]]; then
      printf '%s://<redacted>@%s\n' "$scheme" "${rest#*@}"
      return
    fi
  fi
  printf '%s\n' "$value"
}

assert_existing_checkout_safe() {
  if [[ -f "$APP_DIR/.symphony-trello-install" ]]; then
    return
  fi
  local origin_url display_repo
  origin_url="$(git -C "$APP_DIR" remote get-url origin 2>/dev/null || true)"
  if [[ "$origin_url" == "$REPO_URL" ]]; then
    return
  fi
  display_repo="$(display_repo_source "$REPO_URL")"
  echo "Refusing to update existing Git checkout without Symphony installer marker: $APP_DIR" >&2
  echo "Use a dedicated app checkout path, or pass a checkout whose origin remote is $display_repo." >&2
  exit 2
}

ensure_checkout_origin() {
  local origin_url display_repo
  origin_url="$(git -C "$APP_DIR" remote get-url origin 2>/dev/null || true)"
  if [[ "$origin_url" == "$REPO_URL" ]]; then
    return
  fi
  display_repo="$(display_repo_source "$REPO_URL")"
  print_status NOTE "  Setting the app checkout origin to $display_repo"
  if [[ -z "$origin_url" ]]; then
    run_with_label "git -C $APP_DIR remote add origin $display_repo" git -C "$APP_DIR" remote add origin "$REPO_URL"
  else
    run_with_label "git -C $APP_DIR remote set-url origin $display_repo" git -C "$APP_DIR" remote set-url origin "$REPO_URL"
  fi
}

assert_existing_app_safe() {
  if [[ ! -e "$APP_DIR" || -f "$APP_DIR/.symphony-trello-install" ]]; then
    return
  fi
  echo "Refusing to replace existing app directory without Symphony installer marker: $APP_DIR" >&2
  echo "Use a dedicated app install path or remove the directory manually after backing up anything important." >&2
  exit 2
}

source_project_version() {
  # Only the root project's explicit version identifies the fetched application.
  # Parent, plugin, and dependency versions must never authorize a downgrade.
  awk '
NR == 1 { sub(/^\357\273\277/, "") }
{ xml = xml $0 "\n" }
END {
  while ((start = index(xml, "<!--")) > 0) {
    rest = substr(xml, start + 4)
    end = index(rest, "-->")
    if (!end) exit 1
    xml = substr(xml, 1, start - 1) substr(rest, end + 3)
  }
  while ((start = index(xml, "<")) > 0) {
    text = substr(xml, 1, start - 1)
    if (depth == 0 && text !~ /^[[:space:]]*$/) exit 1
    xml = substr(xml, start + 1)
    end = index(xml, ">")
    if (!end) exit 1
    tag = substr(xml, 1, end - 1)
    xml = substr(xml, end + 1)
    if (tag ~ /^\?xml[[:space:]]/ && depth == 0 && roots == 0) continue
    if (tag ~ /^[!?]/) exit 1
    if (tag ~ /^\//) {
      name = substr(tag, 2)
      gsub(/^[[:space:]]+|[[:space:]]+$/, "", name)
      if (depth == 0 || stack[depth] != name) exit 1
      if (depth == 2 && name == "version") {
        gsub(/^[[:space:]]+|[[:space:]]+$/, "", text)
        version = text
        versions++
      }
      depth--
    } else {
      if (depth == 2 && stack[depth] == "version") exit 1
      name = tag
      sub(/[[:space:]\/].*$/, "", name)
      if (depth == 0 && (name != "project" || roots++)) exit 1
      stack[++depth] = name
      if (tag ~ /\/[[:space:]]*$/) depth--
    }
  }
  if (xml !~ /^[[:space:]]*$/ || depth != 0 || roots != 1 || versions != 1 || version !~ /^[0-9]+[.][0-9]+[.][0-9]+(-[A-Za-z0-9.-]+)?([+][A-Za-z0-9-]+([.][A-Za-z0-9-]+)*)?$/) exit 1
  print version
}
  '
}

source_name_matches() (
  # Match filesystem lookup rules without changing the caller's shell options.
  shopt -u nocasematch
  if [[ "$3" == true ]]; then
    shopt -s nocasematch
  fi
  # The supplied selector is deliberately a glob, including application*.properties.
  # shellcheck disable=SC2053
  [[ "$1" == $2 ]]
)

checkout_case_folding() {
  local entry alternate=.GIT
  local -a names=()
  for entry in "$APP_DIR"/.[gG][iI][tT]; do
    [[ -e "$entry" || -L "$entry" ]] || continue
    names+=("${entry##*/}")
  done
  ((${#names[@]} > 0)) || return 1
  if ((${#names[@]} > 1)); then
    printf 'false\n'
    return
  fi
  if source_name_matches "${names[0]}" .GIT false; then
    alternate=.git
  fi
  if [[ -e "$APP_DIR/$alternate" ]]; then
    printf 'true\n'
  else
    printf 'false\n'
  fi
}

collect_source_build_inputs() {
  local ignore_case="$1" entry child name path_match=-path
  # find interprets path predicates as globs, including the checkout prefix.
  local checkout_pattern="${APP_DIR//\\/\\\\}"
  checkout_pattern="${checkout_pattern//\*/\\*}"
  checkout_pattern="${checkout_pattern//\?/\\?}"
  checkout_pattern="${checkout_pattern//\[/\\[}"
  if [[ "$ignore_case" == true ]]; then
    path_match=-ipath
  fi
  for entry in "$APP_DIR/"* "$APP_DIR/".[!.]* "$APP_DIR/"..?*; do
    [[ -e "$entry" || -L "$entry" ]] || continue
    name="${entry##*/}"
    if source_name_matches "$name" src "$ignore_case" || source_name_matches "$name" .mvn "$ignore_case"; then
      find "$entry" \( "$path_match" "$checkout_pattern/.mvn/wrapper/dists" -o "$path_match" "$checkout_pattern/.mvn/wrapper/maven-wrapper.jar" \) -prune -o ! -type d -print0 || return 1
    elif source_name_matches "$name" oss-fuzz "$ignore_case"; then
      if [[ -L "$entry" ]]; then
        printf '%s\0' "$entry"
      elif [[ -d "$entry" ]]; then
        [[ -r "$entry" && -x "$entry" ]] || return 1
        for child in "$entry/"*; do
          if source_name_matches "${child##*/}" corpora "$ignore_case" && [[ -e "$child" || -L "$child" ]]; then
            find "$child" ! -type d -print0 || return 1
          fi
        done
      fi
    elif source_name_matches "$name" .codex "$ignore_case"; then
      if [[ -L "$entry" ]]; then
        printf '%s\0' "$entry"
      elif [[ -d "$entry" ]]; then
        [[ -r "$entry" && -x "$entry" ]] || return 1
        for child in "$entry/"*; do
          if source_name_matches "${child##*/}" skills "$ignore_case" && [[ -e "$child" || -L "$child" ]]; then
            collect_bundled_skill_inputs "$child" || return 1
          fi
        done
      fi
    elif source_name_matches "$name" config "$ignore_case"; then
      if [[ -L "$entry" ]]; then
        printf '%s\0' "$entry"
      elif [[ -d "$entry" ]]; then
        [[ -r "$entry" && -x "$entry" ]] || return 1
        for child in "$entry/"*; do
          if source_name_matches "${child##*/}" 'application*.properties' "$ignore_case" && [[ -f "$child" || -L "$child" ]]; then
            printf '%s\0' "$child"
          fi
        done
      fi
    elif source_name_matches "$name" .env "$ignore_case" || source_name_matches "$name" '.env-*' "$ignore_case"; then
      if [[ -f "$entry" || -L "$entry" ]]; then
        printf '%s\0' "$entry"
      fi
    fi
  done
}

collect_bundled_skill_inputs() {
  local skills="$1" skill resource
  if [[ -L "$skills" ]]; then
    printf '%s\0' "$skills"
    return
  fi
  [[ -d "$skills" ]] || return 0
  [[ -r "$skills" && -x "$skills" ]] || return 1
  # Maven's resource patterns are case-sensitive, including on a folding filesystem.
  for skill in "$skills/"* "$skills/".[!.]* "$skills/"..?*; do
    [[ -d "$skill" ]] || continue
    if source_name_matches "${skill##*/}" 'tessl__*' false || source_name_matches "${skill##*/}" 'tessl:*' false; then
      continue
    fi
    if [[ -L "$skill" ]]; then
      printf '%s\0' "$skill"
      continue
    fi
    [[ -r "$skill" && -x "$skill" ]] || return 1
    for resource in "$skill/"*; do
      if source_name_matches "${resource##*/}" SKILL.md false && [[ -f "$resource" || -L "$resource" ]]; then
        printf '%s\0' "$resource"
      fi
    done
  done
}

assert_source_build_inputs_tracked() {
  local ignore_case input relative batch_chars=0 untracked=false
  local max_batch_chars=8192
  local -a batch=()
  if ! ignore_case="$(checkout_case_folding)"; then
    echo 'cannot inspect source build inputs ".git": expected a readable checkout directory' >&2
    exit 2
  fi
  SOURCE_INPUT_MANIFEST="$(mktemp)"
  if ! collect_source_build_inputs "$ignore_case" >"$SOURCE_INPUT_MANIFEST"; then
    echo 'cannot enumerate source build inputs "checkout": restore read access before rerunning the installer' >&2
    exit 2
  fi
  while IFS= read -r -d '' input; do
    relative="${input#"$APP_DIR/"}"
    batch+=("$relative")
    batch_chars=$((batch_chars + ${#relative} + 1))
    if ((batch_chars >= max_batch_chars)); then
      if ! git --literal-pathspecs -C "$APP_DIR" ls-files --error-unmatch -- "${batch[@]}" >/dev/null 2>&1; then
        untracked=true
        break
      fi
      batch=()
      batch_chars=0
    fi
  done <"$SOURCE_INPUT_MANIFEST"
  if [[ "$untracked" == false ]] && ((${#batch[@]} > 0)) &&
    ! git --literal-pathspecs -C "$APP_DIR" ls-files --error-unmatch -- "${batch[@]}" >/dev/null 2>&1; then
    untracked=true
  fi
  if [[ "$untracked" == true ]]; then
    echo 'cannot update source checkout "build inputs": source checkout has untracked build inputs or unrecorded case-only renames; move local additions outside the app checkout or restore recorded file casing before retrying; ignored files are included and no local files were removed' >&2
    exit 2
  fi
  rm -f "$SOURCE_INPUT_MANIFEST"
  SOURCE_INPUT_MANIFEST=""
}

prepare_source_checkout() {
  if [[ -d "$APP_DIR/.git" ]]; then
    UPDATING_CHECKOUT=true
    assert_existing_checkout_safe
    local local_changes index_flags
    if ! index_flags="$(git -C "$APP_DIR" ls-files -v)"; then
      echo "cannot inspect source checkout index flags: check the repository before rerunning the installer" >&2
      exit 2
    fi
    if LC_ALL=C grep -Eq '^[a-zS] ' <<<"$index_flags"; then
      echo "cannot update source checkout: tracked files use assume-unchanged or skip-worktree" >&2
      echo "Clear those index flags, disable sparse checkout if enabled, then save or restore local edits before rerunning the installer." >&2
      exit 2
    fi
    if ! local_changes="$(git -C "$APP_DIR" status --porcelain --untracked-files=no)"; then
      echo "cannot inspect source checkout: check the repository before rerunning the installer" >&2
      exit 2
    fi
    if [[ -n "$local_changes" ]]; then
      echo "cannot update source checkout: source checkout has local changes" >&2
      echo "Commit tracked changes on a separate branch, or save a patch and restore the files, before rerunning the installer." >&2
      exit 2
    fi
    assert_source_build_inputs_tracked
    # Beside the app the finished build only needs renaming. An app directory in a folder that
    # accepts no new entries can still be updated from the temporary directory.
    SOURCE_CHECKOUT="$(mktemp -d "$(dirname "$APP_DIR")/.symphony-source.XXXXXX" 2>/dev/null || mktemp -d)"
  else
    assert_existing_app_safe
    run mkdir -p "$(dirname "$APP_DIR")"
    SOURCE_CHECKOUT="$(mktemp -d "$(dirname "$APP_DIR")/.symphony-source.XXXXXX")"
  fi
  run_with_label "git clone -q --no-checkout $(display_repo_source "$REPO_URL") $SOURCE_CHECKOUT" git clone -q --no-checkout "$REPO_URL" "$SOURCE_CHECKOUT"
  SOURCE_BRANCH=false
  local revision="$REF"
  if git -C "$SOURCE_CHECKOUT" show-ref --verify --quiet "refs/remotes/origin/$REF"; then
    SOURCE_BRANCH=true
    revision="refs/remotes/origin/$REF"
  fi
  SOURCE_COMMIT="$(git -C "$SOURCE_CHECKOUT" rev-parse --verify "$revision^{commit}")"
  if ! VERSION="$(git -C "$SOURCE_CHECKOUT" show "$SOURCE_COMMIT:pom.xml" | source_project_version)" || ! supported_symphony_version "$VERSION"; then
    echo "cannot read source project/version: expected an explicit semantic version in the root pom.xml" >&2
    echo "Choose a source ref with a resolved project version, then rerun the installer." >&2
    exit 2
  fi
  if [[ "$UPDATING_CHECKOUT" == true ]]; then
    assert_source_checkout_target_applies
  fi
}

print_git_lines() {
  local line
  [[ -n "$1" ]] || return 0
  while IFS= read -r line; do
    printf '  git: %s\n' "$line" >&2
  done <<<"$1"
}

# Git before 2.34 reads only per-directory .gitignore files in read-tree, while git checkout also
# replaces files ignored through .git/info/exclude or core.excludesFile. A refusal over such a path
# proves no collision, so the checkout after the worker stop decides, as it did before preflight.
checkout_collision_ignored() {
  local kind="$1" path="$2" untracked
  if [[ "$kind" == directory ]]; then
    untracked="$(git --literal-pathspecs -C "$APP_DIR" ls-files --others --exclude-standard -- "$path")" || return 1
    [[ -z "$untracked" ]]
  else
    git -C "$APP_DIR" check-ignore -q -- "$path"
  fi
}

# Git reads this environment variable as a path list, with C-style quoting for each entry.
git_object_directory_entry() {
  local path="$1"
  path="${path//\\/\\\\}"
  path="${path//\"/\\\"}"
  path="${path//$'\a'/\\a}"
  path="${path//$'\b'/\\b}"
  path="${path//$'\t'/\\t}"
  path="${path//$'\n'/\\n}"
  path="${path//$'\v'/\\v}"
  path="${path//$'\f'/\\f}"
  path="${path//$'\r'/\\r}"
  printf '"%s"' "$path"
}

assert_source_checkout_target_applies() {
  local refusal status=0 kind="" path="" alternates
  local file_refusal="^error: Untracked working tree file '(.+)' would be (overwritten|removed) by merge\.$"
  local directory_refusal="^error: Updating '(.+)' would lose untracked files in it$"
  local -a trees=("$SOURCE_COMMIT")
  # A checkout without commits switches from no tree, so Git checks the target tree alone.
  if git -C "$APP_DIR" rev-parse --verify -q HEAD >/dev/null; then
    trees=(HEAD "$SOURCE_COMMIT")
  fi
  # A dry-run merge makes the same overwrite checks as the later git checkout, including its
  # permission to replace ignored files. Reading objects from the staged clone keeps the installed
  # checkout unchanged until workers have stopped. LC_ALL=C keeps the refusal text parseable.
  alternates="$(git_object_directory_entry "$SOURCE_CHECKOUT/.git/objects")"
  if [[ -n "${GIT_ALTERNATE_OBJECT_DIRECTORIES:-}" ]]; then
    alternates+=":$GIT_ALTERNATE_OBJECT_DIRECTORIES"
  fi
  refusal="$(LC_ALL=C GIT_ALTERNATE_OBJECT_DIRECTORIES="$alternates" \
    git -C "$APP_DIR" read-tree -n -m -u --exclude-per-directory=.gitignore "${trees[@]}" 2>&1)" || status=$?
  if ((status == 0)); then
    return
  fi
  if [[ "$refusal" =~ $file_refusal ]]; then
    kind="file"
    path="${BASH_REMATCH[1]}"
  elif [[ "$refusal" =~ $directory_refusal ]]; then
    kind="directory"
    path="${BASH_REMATCH[1]}"
  fi
  if [[ -z "$kind" ]]; then
    echo 'cannot check source checkout "local files": Git could not compare the requested version with the app checkout; fix the problem Git reports below, then rerun the installer; if Git names an index.lock file, make sure no other Git command runs in the app checkout before you delete that file; no local files were changed' >&2
    print_git_lines "$refusal"
    exit 2
  fi
  if checkout_collision_ignored "$kind" "$path"; then
    print_status NOTE "  This Git version cannot check ignored local files before workers stop; the checkout after the stop reports any collision. Git 2.34 or later checks this first."
    return
  fi
  echo 'cannot update source checkout "local files": the requested version would overwrite or remove an untracked local path; move or back up the path Git names below, and any other path a rerun reports, outside the app checkout before retrying; no local files were changed' >&2
  print_git_lines "$refusal"
  exit 2
}

checkout_source_commit() {
  local directory="$1"
  # Install the commit whose version passed preflight, even if the remote ref moves.
  if [[ "$SOURCE_BRANCH" == true ]]; then
    run git -C "$directory" checkout -q -B "$REF" "$SOURCE_COMMIT"
  else
    run git -C "$directory" checkout -q --detach "$SOURCE_COMMIT"
  fi
}

# Builds the checked commit outside the installed app, so workers keep running until it succeeded.
stage_source_checkout() {
  checkout_source_commit "$SOURCE_CHECKOUT"
  print_status OK "  Source checked out"
  (cd "$SOURCE_CHECKOUT" && run "$SOURCE_CHECKOUT/mvnw" -q -f "$SOURCE_CHECKOUT/pom.xml" -DskipTests clean package)
  if [[ ! -f "$SOURCE_CHECKOUT/target/quarkus-app/quarkus-run.jar" ]]; then
    echo "The source build did not create target/quarkus-app/quarkus-run.jar." >&2
    exit 2
  fi
  if [[ "$UPDATING_CHECKOUT" == true ]]; then
    # An existing checkout keeps its local files, so only its runnable app is replaced.
    LIVE_APP="$CHECKOUT_APP"
    PREVIOUS_APP="$CHECKOUT_PREVIOUS_APP"
    run mkdir -p "$APP_DIR/target"
    STAGING_DIR="$(mktemp -d "$APP_DIR/target/.symphony-staging.XXXXXX")"
    STAGED_APP="$STAGING_DIR/quarkus-app"
    run cp -R "$SOURCE_CHECKOUT/target/quarkus-app" "$STAGED_APP"
  else
    STAGED_APP="$SOURCE_CHECKOUT"
  fi
  print_status OK "  App built with Maven wrapper"
}

update_existing_checkout() {
  ensure_checkout_origin
  run git -C "$APP_DIR" fetch -q "$SOURCE_CHECKOUT" "$SOURCE_COMMIT"
  checkout_source_commit "$APP_DIR"
}

# An update takes the installed app offline by renaming it, and puts it back when the update cannot
# finish. LIVE_APP is what the commands run, PREVIOUS_APP is where it waits, and STAGED_APP is the
# verified replacement. A checkout swaps only its build output. ADR 0166 explains the order.
LIVE_APP=""
APP_SIBLING_PREFIX=""
STAGED_APP=""
PREVIOUS_APP=""
RELEASE_PREVIOUS_APP=""
CHECKOUT_APP=""
CHECKOUT_PREVIOUS_APP=""
APP_TAKEN_OFFLINE=false
APP_REPLACED=false
# True when the app was a source checkout before the slow steps, which passed the checks for one.
UPDATING_CHECKOUT=false

resolve_app_swap_paths() {
  local resolved
  LIVE_APP="$APP_DIR"
  # Each spelling of the prefix must find the same lock and the same set-aside app.
  resolved="$(canonicalize_existing_or_future_path "$APP_DIR")"
  APP_SIBLING_PREFIX="$(path_parent "$resolved")/.${resolved##*/}"
  RELEASE_PREVIOUS_APP="$APP_SIBLING_PREFIX.symphony-previous"
  CHECKOUT_APP="$APP_DIR/target/quarkus-app"
  CHECKOUT_PREVIOUS_APP="$CHECKOUT_APP.symphony-previous"
  PREVIOUS_APP="$RELEASE_PREVIOUS_APP"
}

INSTALLER_MARKER=".symphony-trello-install"

installer_owns() {
  [[ ! -L "$1" && -f "$1/$INSTALLER_MARKER" ]]
}

mark_installer_owned() {
  printf 'symphony-trello installer-managed app directory\n' >"$1/$INSTALLER_MARKER"
}

refuse_foreign_path() {
  if [[ -e "$1" || -L "$1" ]] && ! installer_owns "$1"; then
    echo "cannot update the installed app: the installer needs the name of a path it did not create; move or rename it, then rerun the installer: $1" >&2
    exit 2
  fi
}

# Renames a directory. A plain mv would move it into a directory that already has the new name. mv on
# macOS has no option against that, but macOS has perl.
rename_directory() {
  if [[ -e "$2" || -L "$2" ]]; then
    echo "cannot replace the installed app: the installer needs the name of a path that it did not create; move or rename it, then rerun the installer: $2" >&2
    return 2
  fi
  if [[ "$OS_NAME" == "Darwin" ]]; then
    perl -e 'rename($ARGV[0], $ARGV[1]) or die "cannot rename $ARGV[0]: $!\n"' "$1" "$2"
  else
    mv -T "$1" "$2"
  fi
}

# Deletes a directory of the installer under a new, unique name. A deletion that stops halfway can
# then not leave a directory without its mark under the name that the next run needs.
discard_directory() {
  local garbage
  installer_owns "$1" || return 1
  garbage="$(mktemp -d "$(path_parent "$1")/.symphony-removed.XXXXXX")" || return 1
  if ! mv "$1" "$garbage/"; then
    rmdir "$garbage" || true
    return 1
  fi
  rm -rf "$garbage" || print_status NOTE "  Could not remove the replaced app: $garbage"
}

# Replacing an app deletes the old one, which must not reach into something mounted below it.
refuse_mount_in_live_app() {
  local live mount
  [[ -e "$LIVE_APP" && -r /proc/self/mountinfo ]] || return 0
  live="$(canonicalize_existing_or_future_path "$LIVE_APP")"
  while read -r _ _ _ _ mount _; do
    # The kernel writes spaces and other special characters as octal escapes.
    printf -v mount '%b' "$mount"
    if same_or_inside_path "$mount" "$live"; then
      echo "cannot replace the installed app: unmount this path, then rerun the installer: $mount" >&2
      exit 2
    fi
  done </proc/self/mountinfo
}

# Staging can take minutes. A directory that another program created or replaced at the app path in the
# meantime gets no mark of the installer, which would allow deleting it.
refuse_unexpected_live_app() {
  [[ -e "$LIVE_APP" || -L "$LIVE_APP" ]] || return 0
  if [[ "$UPDATING_EXISTING_APP" == true ]]; then
    installer_owns "$LIVE_APP" && return 0
    # The build output of a checkout has no mark before its first update.
    [[ "$UPDATING_CHECKOUT" == true && -d "$APP_DIR/.git" ]] && return 0
  fi
  echo "cannot install the new app: another program created or replaced this path while the installer prepared the app; move or rename it, then rerun the installer: $LIVE_APP" >&2
  exit 2
}

# Prints when a process started, which tells it from a later process with the same PID. Fails when it
# is gone or only waits for its parent to collect it.
process_start() {
  local state start
  local -a fields=()
  if [[ -r "/proc/$1/stat" ]]; then
    IFS= read -r start <"/proc/$1/stat" || return 1
    # The command name before the last parenthesis can contain spaces.
    read -r -a fields <<<"${start##*) }"
    state="${fields[0]}"
    start="${fields[19]}"
  else
    read -r state start <<<"$(LC_ALL=C TZ=UTC ps -o stat= -o lstart= -p "$1" 2>/dev/null)"
  fi
  [[ -n "$start" && "$state" != Z* ]] || return 1
  printf '%s\n' "${start//[^A-Za-z0-9]/}"
}

# One installer at a time may recover, stage, and replace an app. The lock is a symbolic link that
# names its owner: creating one is atomic, and macOS has no flock. A killed installer leaves it
# behind, so the next run takes over a lock whose owner is gone.
UPDATE_LOCK=""
UPDATE_LOCK_OWNER=""
OTHER_INSTALLER_RUNS=false

lock_app_update() {
  local parent holder start abandoned
  parent="$(path_parent "$APP_DIR")"
  run mkdir -p "$parent"
  UPDATE_LOCK="$APP_SIBLING_PREFIX.symphony-lock"
  if [[ ! -w "$parent" && -d "$APP_DIR/.git" ]]; then
    # A checkout in a folder that accepts no new entries can still be updated.
    UPDATE_LOCK="$APP_DIR/target/.symphony-lock"
    run mkdir -p "$APP_DIR/target"
  fi
  UPDATE_LOCK_OWNER="$$-$(process_start "$$" || true)"
  until ln -sn "$UPDATE_LOCK_OWNER" "$UPDATE_LOCK" 2>/dev/null; do
    if ! holder="$(readlink "$UPDATE_LOCK")"; then
      [[ -w "${UPDATE_LOCK%/*}" && ! -e "$UPDATE_LOCK" ]] && continue
      echo "cannot lock the app for this update: make sure that the installer can create this path, then rerun it: $UPDATE_LOCK" >&2
      exit 2
    fi
    if start="$(process_start "${holder%%-*}")" && [[ "$start" == "${holder#*-}" ]]; then
      OTHER_INSTALLER_RUNS=true
      echo "another installer is already updating this app (process ${holder%%-*}): wait until it has finished, then rerun this installer if you still need it" >&2
      exit 2
    fi
    # Renaming gives an abandoned lock to one of several waiting installers. Give a new lock back.
    abandoned="$UPDATE_LOCK.$$"
    if mv "$UPDATE_LOCK" "$abandoned" 2>/dev/null; then
      if [[ "$(readlink "$abandoned")" != "$holder" ]]; then
        ln -sn "$(readlink "$abandoned")" "$UPDATE_LOCK" 2>/dev/null || true
      fi
      rm -f "$abandoned"
    fi
  done
}

holds_update_lock() {
  [[ -n "$UPDATE_LOCK_OWNER" && "$(readlink "$UPDATE_LOCK" 2>/dev/null)" == "$UPDATE_LOCK_OWNER" ]]
}

release_update_lock() {
  # The next run takes over a lock that stays behind, so a failure here must not end the cleanup.
  if holds_update_lock; then
    rm -f "$UPDATE_LOCK" || true
  fi
}

interrupted_app_replacement() {
  [[ ! -e "$APP_DIR" ]] && installer_owns "$RELEASE_PREVIOUS_APP"
}

app_or_interrupted_app_exists() {
  [[ -d "$APP_DIR" ]] || interrupted_app_replacement
}

# A stopped machine or a killed installer can leave the old app renamed. Put it back when nothing
# took its place, and drop it when the replacement was already complete. Only the mark, which the new
# app gets before its last rename, tells that app from a directory of another program.
settle_previous_app() {
  local previous="$1" live="$2"
  refuse_foreign_path "$previous"
  [[ -e "$previous" ]] || return 0
  if [[ -e "$live" || -L "$live" ]]; then
    if ! installer_owns "$live"; then
      echo "cannot finish the interrupted update: this path is not an app of this installer: $live" >&2
      echo "The previous app is kept at: $previous" >&2
      echo "Move or rename the first path, then rerun the installer, which puts the previous app back and updates it." >&2
      exit 2
    fi
    if ! discard_directory "$previous"; then
      echo "cannot remove the app that an earlier update replaced: delete it, then rerun the installer: $previous" >&2
      exit 2
    fi
  else
    rename_directory "$previous" "$live"
    print_status NOTE "  Restored the app that an interrupted update left aside"
  fi
}

finish_interrupted_replacement() {
  settle_previous_app "$RELEASE_PREVIOUS_APP" "$APP_DIR"
  settle_previous_app "$CHECKOUT_PREVIOUS_APP" "$CHECKOUT_APP"
}

# Every tracked worker has stopped by now, so a live one started during this update.
refuse_workers_started_during_update() {
  [[ "$UPDATING_EXISTING_APP" == true ]] || return 0
  refresh_managed_state_roots
  [[ "${#MANAGED_STATE_ROOTS[@]}" -gt 0 ]] || return 0
  refuse_foreign_legacy_workers "${MANAGED_STATE_ROOTS[@]}"
  if any_live_managed_pid_files "${MANAGED_STATE_ROOTS[@]}"; then
    echo "cannot replace the installed app: a managed worker started during this update; rerun the installer to include it" >&2
    exit 2
  fi
}

replace_app() {
  refuse_workers_started_during_update
  # The mark lets a later run recognize an app that it may restore or delete.
  mark_installer_owned "$STAGED_APP"
  refuse_unexpected_live_app
  if [[ -e "$LIVE_APP" ]]; then
    if [[ "$INSTALL_SOURCE" == "source-checkout" && "$UPDATING_CHECKOUT" == false ]]; then
      print_status NOTE "  Replacing the installed release archive app with a Git checkout"
    fi
    mark_installer_owned "$LIVE_APP"
    if ! holds_update_lock; then
      echo "cannot replace the installed app: another installer took over this update; rerun the installer" >&2
      exit 2
    fi
    APP_TAKEN_OFFLINE=true
    rename_directory "$LIVE_APP" "$PREVIOUS_APP"
    refuse_workers_started_during_update
  fi
  if [[ "$UPDATING_CHECKOUT" == true ]]; then
    update_existing_checkout
  fi
  run mkdir -p "$(path_parent "$LIVE_APP")"
  APP_REPLACED=true
  if ! rename_directory "$STAGED_APP" "$LIVE_APP"; then
    APP_REPLACED=false
    exit 2
  fi
  if [[ "$APP_TAKEN_OFFLINE" == true ]] && ! discard_directory "$PREVIOUS_APP"; then
    print_status NOTE "  Could not remove the replaced app: $PREVIOUS_APP"
  fi
}

restore_previous_app() {
  [[ "$APP_TAKEN_OFFLINE" == true && "$APP_REPLACED" == false ]] || return 0
  # Its own mark shows that the app was never renamed.
  if installer_owns "$LIVE_APP" || rename_directory "$PREVIOUS_APP" "$LIVE_APP"; then
    return 0
  fi
  printf 'cannot put the previous app back: move "%s" to "%s", or rerun the installer\n' "$PREVIOUS_APP" "$LIVE_APP" >&2
  return 1
}

download_file() {
  local url="$1"
  local output="$2"
  if need curl; then
    run curl -fsSL "$url" -o "$output"
  elif need wget; then
    run wget -q -O "$output" "$url"
  else
    echo "curl or wget is required to download release assets." >&2
    echo "Install curl or wget, then rerun this installer." >&2
    exit 2
  fi
}

sha3_256_file() {
  local file="$1"
  local helper_dir helper
  helper_dir="$(mktemp -d)"
  trap 'rm -rf "$helper_dir"' RETURN
  helper="$helper_dir/Sha3File.java"
  cat >"$helper" <<'JAVA'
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
JAVA
  java "$helper" "$file"
  rm -rf "$helper_dir"
  trap - RETURN
}

verify_release_archive_checksum() {
  local archive="$1"
  local checksums="$2"
  local archive_name expected actual
  archive_name="$(basename "$archive")"
  expected="$(awk -v name="$archive_name" '$2 == name { print $1 }' "$checksums" | head -1)"
  if [[ -z "$expected" ]]; then
    echo "checksums.txt does not contain $archive_name." >&2
    exit 2
  fi
  actual="$(sha3_256_file "$archive")"
  if [[ "$actual" != "$expected" ]]; then
    echo "Release archive checksum verification failed for $archive_name." >&2
    exit 2
  fi
}

release_signature_bundle_name() {
  printf 'symphony-trello-%s.intoto.jsonl\n' "$VERSION"
}

padded_release_version() {
  local major minor patch
  IFS=. read -r major minor patch <<<"${1%%[-+]*}"
  printf '%06d%06d%06d\n' "$((10#$major))" "$((10#$minor))" "$((10#$patch))"
}

# Prints verify, unsigned-release, or no-github-cli.
github_cli_supports_release_signatures() {
  local version
  need gh || return 1
  version="$(GH_TELEMETRY=false gh --version 2>/dev/null)" || return 1
  version="${version#gh version }"
  version="${version%% *}"
  [[ "$version" =~ ^([0-9]+\.[0-9]+\.[0-9]+)([-+].*)?$ ]] || return 1
  version="${BASH_REMATCH[1]}"
  [[ "$(padded_release_version "$version")" < "$(padded_release_version 2.65.0)" ]] && return 1
  GH_TELEMETRY=false gh attestation verify --help >/dev/null 2>&1
}

release_signature_check_mode() {
  if [[ "$(padded_release_version "$VERSION")" < "$(padded_release_version "$FIRST_SIGNED_RELEASE_VERSION")" ]]; then
    echo "unsigned-release"
  elif github_cli_supports_release_signatures; then
    echo "verify"
  else
    echo "no-github-cli"
  fi
}

release_signature_skip_reason() {
  case "$1" in
  unsigned-release) echo "release $VERSION predates signed release assets" ;;
  *) echo "install GitHub CLI (gh) 2.65 or newer to check it" ;;
  esac
}

verify_release_archive_signature() {
  local archive="$1"
  local temp_dir="$2"
  local mode archive_name bundle_name bundle output
  mode="$(release_signature_check_mode)"
  if [[ "$mode" != "verify" ]]; then
    print_status NOTE "  Release signature not checked: $(release_signature_skip_reason "$mode"). SHA3-256 checksum verified."
    return
  fi
  archive_name="$(basename "$archive")"
  bundle_name="$(release_signature_bundle_name)"
  bundle="$temp_dir/$bundle_name"
  if ! download_file "$RELEASE_BASE_URL/$bundle_name" "$bundle"; then
    echo "Could not download the release signature bundle: $RELEASE_BASE_URL/$bundle_name" >&2
    echo "Symphony for Trello was not installed or updated. Check your network and rerun the installer." >&2
    exit 2
  fi
  if ! output="$(GH_HOST=github.com gh attestation verify "$archive" --bundle "$bundle" --repo "$RELEASE_REPOSITORY" --cert-identity "$RELEASE_SIGNER_IDENTITY" 2>&1)"; then
    echo "Release signature verification failed. Symphony for Trello was not installed or updated. Archive:" >&2
    echo "  $archive_name" >&2
    if [[ -n "$output" ]]; then
      sed -e '/^ *$/d' -e 's/^/  gh: /' <<<"$output" >&2
    fi
    echo "GitHub CLI could not confirm that the $RELEASE_REPOSITORY release workflow built this archive." >&2
    echo "If gh could not reach Sigstore, check your network and rerun the installer." >&2
    echo "Otherwise, do not install this archive and report it privately:" >&2
    echo "  $SECURITY_REPORT_URL" >&2
    exit 2
  fi
  print_status OK "  Release signature verified with GitHub CLI"
}

# Downloads and verifies the release next to the app, so workers keep running until it is ready.
stage_release_archive() {
  local archive_name archive checksums
  assert_existing_app_safe
  archive_name="symphony-trello-$VERSION.tar.gz"
  run mkdir -p "$(dirname "$APP_DIR")"
  STAGING_DIR="$(mktemp -d "$(dirname "$APP_DIR")/.symphony-release.XXXXXX")"
  archive="$STAGING_DIR/$archive_name"
  checksums="$STAGING_DIR/checksums.txt"
  download_file "$RELEASE_BASE_URL/$archive_name" "$archive"
  download_file "$RELEASE_BASE_URL/checksums.txt" "$checksums"
  verify_release_archive_checksum "$archive" "$checksums"
  verify_release_archive_signature "$archive" "$STAGING_DIR"
  mkdir -p "$STAGING_DIR/extract"
  run tar -xzf "$archive" -C "$STAGING_DIR/extract"
  STAGED_APP="$STAGING_DIR/extract/symphony-trello-$VERSION"
  if [[ ! -f "$STAGED_APP/target/quarkus-app/quarkus-run.jar" ]]; then
    echo "Release archive is missing target/quarkus-app/quarkus-run.jar." >&2
    exit 2
  fi
  print_status OK "  Release verified and unpacked"
}

# Succeeds when $CODEX_SKILL_DIR belongs to the user: a symbolic link, a directory without the
# installer marker, or a directory whose marker or SKILL.md is a link that a write would follow out
# of the directory. install.ps1 and both uninstallers repeat this marker rule; ADR 0134 explains why
# it stays in the scripts.
codex_skill_owned_by_user() {
  [[ -L "$CODEX_SKILL_DIR" ]] && return 0
  [[ -e "$CODEX_SKILL_DIR" ]] || return 1
  [[ ! -f "$CODEX_SKILL_DIR/$CODEX_SKILL_MARKER" || -L "$CODEX_SKILL_DIR/$CODEX_SKILL_MARKER" || -L "$CODEX_SKILL_DIR/SKILL.md" ]]
}

# Copies the board-cards skill into the Codex skills directory unless that directory belongs to the
# user.
install_codex_skill() {
  local source="$APP_DIR/.codex/skills/$CODEX_SKILL_NAME/SKILL.md"
  if [[ ! -f "$source" ]]; then
    print_status SKIP "  Codex skill: this app version has none"
    return 0
  fi
  if codex_skill_owned_by_user; then
    print_status SKIP "  Codex skill: $CODEX_SKILL_DIR exists and was not made by this installer"
    return 0
  fi
  # The skill only helps agents; a Codex directory the installer cannot write must not fail the install.
  # The marker goes first, so a half-written directory still counts as the installer's own.
  if ! { mkdir -p "$CODEX_SKILL_DIR" &&
    printf 'symphony-trello installer-managed Codex skill\n' >"$CODEX_SKILL_DIR/$CODEX_SKILL_MARKER" &&
    cp "$source" "$CODEX_SKILL_DIR/SKILL.md"; } 2>/dev/null; then
    print_status SKIP "  Codex skill: could not write $CODEX_SKILL_DIR"
    return 0
  fi
  print_status OK "  Codex skill installed: $CODEX_SKILL_DIR"
}

shell_literal() {
  # The bash 3.2 of macOS keeps backslashes from a replacement written inline.
  local value="$1" quote="'\\''"
  value=${value//\'/"$quote"}
  printf "'%s'" "$value"
}

xml_escape() {
  printf '%s' "$1" |
    sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g' -e 's/"/\&quot;/g' -e "s/'/\&apos;/g"
}

systemd_quote() {
  local value="$1"
  value="${value//\\/\\\\}"
  value="${value//\"/\\\"}"
  value="${value//%/%%}"
  printf '"%s"' "$value"
}

systemd_environment_file_path() {
  local value="$1"
  value="${value//\\/\\\\}"
  value="${value//%/%%}"
  value="${value//$'\t'/\\x09}"
  value="${value//$'\n'/\\x0a}"
  value="${value//$'\r'/\\x0d}"
  value="${value// /\\x20}"
  printf '%s' "$value"
}

environment_file_quote() {
  local value="$1"
  value="${value//\\/\\\\}"
  value="${value//\"/\\\"}"
  printf '"%s"' "$value"
}

autostart_environment_name() {
  local name="$1"
  [[ "$name" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || return 1
  [[ "$name" != "$INSTALLER_COMPLETION_ENV" ]] || return 1
  case "$name" in
  TRELLO_* | SYMPHONY_* | CODEX_* | GITHUB_* | GH_* | OPENAI_* | ANTHROPIC_* | QUARKUS_*) return 0 ;;
  *) return 1 ;;
  esac
}

has_control_character() {
  local value="$1"
  case "$value" in
  *$'\n'*) return 0 ;;
  esac
  printf '%s' "$value" | LC_ALL=C grep -q '[[:cntrl:]]'
}

write_autostart_environment_file() {
  local name parent temp value
  if [[ "$DRY_RUN" == true ]]; then
    print_status WOULD " write autostart environment snapshot: $AUTOSTART_ENV_PATH"
    return
  fi
  parent="$(dirname "$AUTOSTART_ENV_PATH")"
  run mkdir -p "$parent"
  temp="$(mktemp "$parent/.autostart.env.XXXXXX")"
  chmod 600 "$temp"
  {
    printf '# Installer-managed Symphony for Trello autostart environment.\n'
    printf '# Contains only prefixed runtime variables from the installer session.\n'
    while IFS= read -r name; do
      autostart_environment_name "$name" || continue
      value="${!name-}"
      [[ -n "$value" ]] || continue
      has_control_character "$value" && continue
      printf '%s=%s\n' "$name" "$(environment_file_quote "$value")"
    done < <(compgen -e | LC_ALL=C sort)
  } >"$temp"
  mv "$temp" "$AUTOSTART_ENV_PATH"
  chmod 600 "$AUTOSTART_ENV_PATH"
}

xml_autostart_environment_entries() {
  local name value
  printf '    <key>PATH</key>\n'
  printf '    <string>%s</string>\n' "$(xml_escape "$PATH")"
  while IFS= read -r name; do
    autostart_environment_name "$name" || continue
    value="${!name-}"
    [[ -n "$value" ]] || continue
    has_control_character "$value" && continue
    printf '    <key>%s</key>\n' "$(xml_escape "$name")"
    printf '    <string>%s</string>\n' "$(xml_escape "$value")"
  done < <(compgen -e | LC_ALL=C sort)
}

path_contains() {
  local search_path="${2:-$PATH}"
  case ":$search_path:" in
  *":$1:"*) return 0 ;;
  *) return 1 ;;
  esac
}

# Shell-correct command for next-step hints. The bare name works only when this shell already
# finds the command directory on PATH; profile changes apply to new shells.
installed_command_display() {
  if path_contains "$BIN_DIR" "$ORIGINAL_PATH"; then
    printf 'symphony-trello\n'
  else
    printf '%s\n' "$(shell_literal "$BIN_DIR/symphony-trello")"
  fi
}

path_setup_line() {
  local current_path
  current_path="\"\$PATH\""
  printf 'export PATH=%s:%s\n' "$(shell_literal "$BIN_DIR")" "$current_path"
}

likely_shell_profiles() {
  local shell_name
  shell_name="${SHELL##*/}"
  case "$shell_name" in
  bash)
    local login_profile candidate
    printf '%s/.bashrc\n' "$HOME"
    for candidate in "$HOME/.bash_profile" "$HOME/.bash_login" "$HOME/.profile"; do
      if [[ -e "$candidate" ]]; then
        login_profile="$candidate"
        break
      fi
    done
    login_profile="${login_profile:-$HOME/.profile}"
    if [[ "$login_profile" != "$HOME/.bashrc" ]]; then
      printf '%s\n' "$login_profile"
    fi
    ;;
  zsh) printf '%s/.zshrc\n' "$HOME" ;;
  sh | dash | ksh) printf '%s/.profile\n' "$HOME" ;;
  *) return 1 ;;
  esac
}

print_path_setup_instructions() {
  local profile profiles=()
  print_status NOTE "  $BIN_DIR is not on PATH for this shell."
  echo "        Add this line to a shell profile file so future shells can run symphony-trello:"
  echo "        $(path_setup_line)"
  if [[ -n "${HOME:-}" ]]; then
    while IFS= read -r profile; do
      profiles+=("$profile")
    done < <(likely_shell_profiles 2>/dev/null || true)
  fi
  if [[ "${#profiles[@]}" -gt 0 ]]; then
    echo "        Suggested profile files:"
    printf '        %s\n' "${profiles[@]}"
  elif [[ -n "${HOME:-}" ]]; then
    echo "        Profile file candidates:"
    echo "        $HOME/.bashrc"
    echo "        $HOME/.zshrc"
    echo "        $HOME/.profile"
  else
    echo "        The installer could not determine HOME, so it did not choose a profile file."
  fi
}

append_path_setup_to_profile() {
  local line profile profiles=()
  if [[ -n "${HOME:-}" ]]; then
    while IFS= read -r profile; do
      profiles+=("$profile")
    done < <(likely_shell_profiles 2>/dev/null || true)
  fi
  if [[ -z "${HOME:-}" ]] || [[ "${#profiles[@]}" -eq 0 ]]; then
    print_status NOTE "  Could not safely choose a shell profile file."
    print_path_setup_instructions
    return
  fi
  line="$(path_setup_line)"
  for profile in "${profiles[@]}"; do
    if [[ -f "$profile" ]] && grep -Fqx "$line" "$profile"; then
      continue
    fi
    if [[ "$DRY_RUN" == true ]]; then
      print_status WOULD " add $BIN_DIR to PATH in $profile"
      echo "        Line: $line"
      continue
    fi
    if ! mkdir -p "$(dirname "$profile")"; then
      print_status NOTE "  Could not update PATH in $profile."
      print_path_setup_instructions
      continue
    fi
    if {
      printf '\n'
      printf '%s\n' "$PATH_BLOCK_START"
      printf '%s\n' "$line"
      printf '%s\n' "$PATH_BLOCK_END"
    } >>"$profile"; then
      print_status OK "  Added $BIN_DIR to PATH in $profile"
    else
      print_status NOTE "  Could not update PATH in $profile."
      print_path_setup_instructions
    fi
  done
}

offer_path_setup() {
  if path_contains "$BIN_DIR" "$ORIGINAL_PATH"; then
    return
  fi
  if [[ "$SKIP_PATH_SETUP" == true ]]; then
    print_path_setup_instructions
    return
  fi
  append_path_setup_to_profile
}

activate_managed_codex_path() {
  local codex_npm_bin="$CODEX_NPM_PREFIX/bin"
  if [[ ! -x "$BIN_DIR/codex" && ! -x "$codex_npm_bin/codex" ]]; then
    return
  fi
  path_contains "$codex_npm_bin" || export PATH="$codex_npm_bin:$PATH"
  path_contains "$BIN_DIR" || export PATH="$BIN_DIR:$PATH"
}

managed_pid_files() {
  local state_root="$1" pid_file pid
  [[ -d "$state_root" ]] || return 0
  while IFS= read -r -d '' pid_file; do
    if [[ "$state_root" -ef "$(legacy_state_home)" ]]; then
      [[ "${pid_file##*/}" =~ ^.+\.[0-9a-f]{12}\.pid$ ]] || continue
      pid="$(tr -d '[:space:]' <"$pid_file" 2>/dev/null || true)"
      if [[ "$pid" =~ ^[0-9]+$ && ! "$pid" =~ ^0+$ ]] &&
        ps -p "$pid" -o pid= >/dev/null 2>&1 && ! is_live_managed_pid "$pid"; then
        continue
      fi
    fi
    printf '%s\0' "$pid_file"
  done < <(find -H "$state_root" -maxdepth 1 -type f -name '*.pid' -print0)
}

has_managed_pid_files() {
  local pid_file
  while IFS= read -r -d '' pid_file; do
    return 0
  done < <(managed_pid_files "$1")
  return 1
}

legacy_state_home() {
  printf '%s/state\n' "$(path_parent "$CONFIG_DIR")"
}

managed_state_roots_with_pid() {
  local legacy_state
  legacy_state="$(legacy_state_home)"
  has_managed_pid_files "$STATE_HOME" && printf '%s\n' "$STATE_HOME"
  if [[ ! "$legacy_state" -ef "$STATE_HOME" ]]; then
    has_managed_pid_files "$legacy_state" && printf '%s\n' "$legacy_state"
  fi
  return 0
}

has_live_card_helper_pid() {
  local requests_home ready pid
  requests_home="$(normalize_path "$STATE_HOME")-card-requests"
  for ready in "$requests_home"/*-replies/ready.json; do
    [[ -f "$ready" && ! -L "$ready" && ! -L "${ready%/ready.json}" ]] || continue
    pid="$(head -c 1024 "$ready" | sed -nE 's/.*"pid"[ ]*:[ ]*([0-9]+).*/\1/p')"
    if [[ "$pid" =~ ^[1-9][0-9]*$ ]] && kill -0 "$pid" >/dev/null 2>&1; then
      return 0
    fi
  done
  return 1
}

# Version 1.2.0 answers an unknown command with status 0 and the help of symphony-trello itself.
launcher_knows_card_helper() {
  local help
  [[ -x "$BIN_DIR/symphony-trello" ]] &&
    help="$("$BIN_DIR/symphony-trello" card-helper --help 2>/dev/null)" &&
    grep -Eq '^Usage:.* card-helper( |$)' <<<"$help"
}

pid_command_line() {
  local pid="$1"
  if [[ -r "/proc/$pid/cmdline" ]]; then
    tr '\0' ' ' <"/proc/$pid/cmdline"
  else
    ps -ww -p "$pid" -o command= 2>/dev/null || true
  fi
}

is_live_managed_pid() {
  local pid="$1"
  local command_line marker jar normalized_app_dir
  if [[ ! "$pid" =~ ^[0-9]+$ || "$pid" =~ ^0+$ ]] || ! kill -0 "$pid" >/dev/null 2>&1; then
    return 1
  fi
  normalized_app_dir="$(normalize_path "$APP_DIR")"
  marker="-Dsymphony.trello.managed.app_home=$normalized_app_dir"
  jar="$normalized_app_dir/target/quarkus-app/quarkus-run.jar"
  command_line="$(pid_command_line "$pid")"
  [[ "$command_line" == *"$marker"* && "$command_line" == *"$jar"* ]]
}

has_live_managed_pid_files() {
  local state_root="$1" pid_file pid
  if [[ ! -d "$state_root" ]]; then
    return 1
  fi
  while IFS= read -r -d '' pid_file; do
    pid="$(tr -d '[:space:]' <"$pid_file" 2>/dev/null || true)"
    if is_live_managed_pid "$pid"; then
      return 0
    fi
  done < <(managed_pid_files "$state_root")
  return 1
}

any_live_managed_pid_files() {
  local state_root
  for state_root in "$@"; do
    if has_live_managed_pid_files "$state_root"; then
      return 0
    fi
  done
  return 1
}

remove_stale_managed_pid_files() {
  local state_root="$1" pid_file pid
  if [[ ! -d "$state_root" ]]; then
    return
  fi
  while IFS= read -r -d '' pid_file; do
    pid="$(tr -d '[:space:]' <"$pid_file" 2>/dev/null || true)"
    if ! is_live_managed_pid "$pid"; then
      rm -f "$pid_file"
    fi
  done < <(managed_pid_files "$state_root")
}

# Fails when a workflowPath value holds an escape that a path string never needs.
load_selected_workflow_paths() {
  local rest character value
  SELECTED_WORKFLOW_PATHS=()
  [[ -f "$CONNECTED_BOARDS_PATH" ]] || return 0
  rest="$(cat "$CONNECTED_BOARDS_PATH")" || return 1
  while [[ "$rest" == *'"workflowPath"'* ]]; do
    rest="${rest#*\"workflowPath\"}"
    rest="${rest#"${rest%%[![:space:]]*}"}"
    # Without a colon the match was a string value, such as a board named workflowPath.
    [[ "$rest" == :* ]] || continue
    rest="${rest#:}"
    rest="${rest#"${rest%%[![:space:]]*}"}"
    # A board without a workflow has no worker to match.
    [[ "$rest" == null* ]] && continue
    [[ "$rest" == \"* ]] || return 1
    rest="${rest#\"}"
    value=""
    while true; do
      [[ -n "$rest" ]] || return 1
      character="${rest:0:1}"
      rest="${rest:1}"
      case "$character" in
      '"') break ;;
      \\)
        character="${rest:0:1}"
        rest="${rest:1}"
        case "$character" in
        '"' | \\ | /) value+="$character" ;;
        *) return 1 ;;
        esac
        ;;
      *) value+="$character" ;;
      esac
    done
    SELECTED_WORKFLOW_PATHS+=("$value")
  done
}

# Workers receive the workflow as their last argument.
pid_has_last_argument() {
  local pid="$1" expected="$2" argument last=""
  if [[ -r "/proc/$pid/cmdline" ]]; then
    while IFS= read -r -d '' argument; do
      last="$argument"
    done <"/proc/$pid/cmdline"
    [[ "$last" == "$expected" ]]
    return
  fi
  # ps joins arguments with spaces, so only the end of the command line identifies the workflow.
  [[ "$(ps -ww -p "$pid" -o command= 2>/dev/null || true)" == *" $expected" ]]
}

# Java's Path.of collapses repeated and trailing slashes but keeps . and .. segments.
java_path_spelling() {
  local path="$1"
  while [[ "$path" == *//* ]]; do
    path="${path//\/\//\/}"
  done
  [[ "$path" == / ]] || path="${path%/}"
  printf '%s\n' "$path"
}

# start --all passes the manifest path through Path.of; start --workflow normalizes it.
pid_runs_selected_workflow() {
  local pid="$1" workflow
  for workflow in ${SELECTED_WORKFLOW_PATHS[@]+"${SELECTED_WORKFLOW_PATHS[@]}"}; do
    if pid_has_last_argument "$pid" "$(java_path_spelling "$workflow")" ||
      pid_has_last_argument "$pid" "$(normalize_path "$workflow")"; then
      return 0
    fi
  done
  return 1
}

# Configurations sharing an app prefix share the legacy state root, and start --all restarts only the
# selected manifest's boards. Refuse before stopping anything when a live worker belongs elsewhere.
refuse_foreign_legacy_workers() {
  local state_root pid_file pid manifest_readable=true
  load_selected_workflow_paths || manifest_readable=false
  for state_root in "$@"; do
    while IFS= read -r -d '' pid_file; do
      pid="$(tr -d '[:space:]' <"$pid_file" 2>/dev/null || true)"
      is_live_managed_pid "$pid" || continue
      if [[ "$manifest_readable" == false ]]; then
        echo "cannot migrate managed worker state: cannot read the workflow paths in $CONNECTED_BOARDS_PATH; stop the running workers through their own configuration before retrying" >&2
        exit 2
      fi
      if ! pid_runs_selected_workflow "$pid"; then
        echo "cannot migrate managed worker state: a live worker (process $pid) runs a workflow outside the selected configuration's connected boards; stop it with symphony-trello stop --workflow, with the same path and --config-dir that started it, before retrying" >&2
        exit 2
      fi
    done < <(managed_pid_files "$state_root")
  done
}

# Without connected boards, every version of the command stops exactly the workers whose PID files it
# finds. Copies in an empty state home therefore limit it to the workers that this update recorded, and
# keep it away from shared state. A worker that starts later keeps running, and the check before the
# replacement refuses it.
stop_managed_workers_in_root() (
  local state_root="$1" temporary_state pid_file copied_pid pid found=false
  temporary_state="$(mktemp -d)"
  trap 'rm -rf "$temporary_state"' EXIT
  mkdir "$temporary_state/config" "$temporary_state/state" "$temporary_state/original"
  while IFS= read -r -d '' pid_file; do
    update_stops_pid_file "$state_root" "$pid_file" || continue
    found=true
    cp "$pid_file" "$temporary_state/original/"
    cp "$temporary_state/original/${pid_file##*/}" "$temporary_state/state/"
  done < <(managed_pid_files "$state_root")
  [[ "$found" == true ]] || return 0
  # A second configuration can start while the first root stops. Check the actual snapshot too.
  refuse_foreign_legacy_workers "$state_root" "$temporary_state/state"
  unset SYMPHONY_TRELLO_MANIFEST
  run "$BIN_DIR/symphony-trello" stop --config-dir "$temporary_state/config" --state-home "$temporary_state/state"
  for copied_pid in "$temporary_state/original/"*.pid; do
    [[ -f "$copied_pid" ]] || continue
    pid_file="$state_root/${copied_pid##*/}"
    if [[ -e "$temporary_state/state/${copied_pid##*/}" ]]; then
      echo "cannot stop managed workers: stop left a PID record; inspect the state directory before retrying: $state_root" >&2
      exit 2
    fi
    if [[ -e "$pid_file" ]] && ! cmp -s "$pid_file" "$copied_pid"; then
      echo "cannot stop managed workers: a managed worker started during this update; rerun the installer to include it" >&2
      exit 2
    fi
    pid="$(tr -d '[:space:]' <"$copied_pid")"
    if is_live_managed_pid "$pid"; then
      echo "cannot stop managed workers: worker $pid is still running after stop; inspect its logs before retrying" >&2
      exit 2
    fi
    rm -f "$pid_file"
  done
)

update_stops_pid_file() {
  local state_root="$1" pid_file="$2" known pid
  [[ "$RESTART_WORKFLOWS_KNOWN" == true ]] || return 0
  for known in ${UPDATE_PID_FILES[@]+"${UPDATE_PID_FILES[@]}"}; do
    [[ "$known" == "$pid_file" ]] && return 0
  done
  # The migration of the legacy directory also removes the records of ended workers.
  [[ "$state_root" -ef "$(legacy_state_home)" ]] || return 1
  pid="$(tr -d '[:space:]' <"$pid_file" 2>/dev/null || true)"
  ! is_live_managed_pid "$pid"
}

# RESTART_WORKFLOWS holds the workflows whose workers this update restarts, in the spelling of the
# connected-board manifest. The record file repeats them from before the first stop until they run
# again, so a rerun after an interruption still knows them. The CLI drops a workflow from the record
# when someone starts or stops it by hand. STOPPED_WORKFLOWS holds those that this run itself stops.
# ADR 0166 describes the format.
RESTART_WORKFLOWS=()
STOPPED_WORKFLOWS=()
UPDATE_PID_FILES=()
RESTART_RECORD_NAME="update-restart-workflows.txt"
# False when the manifest cannot be read here, so single workers cannot be told apart.
RESTART_WORKFLOWS_KNOWN=true
UNCLEAR_PID_FILES=()
BOARDS_BEFORE_UPDATE=()
WORKERS_STOPPED=false
CARD_HELPER_STOPPED=false

restart_record() {
  printf '%s/%s\n' "$CONFIG_DIR" "$RESTART_RECORD_NAME"
}

refuse_unusable_restart_record() {
  local record
  record="$(restart_record)"
  if [[ -L "$record" || (-e "$record" && ! -f "$record") ]]; then
    echo "cannot record which boards to start again: the installer needs a regular file at this path; move or rename what is there, then rerun the installer: $record" >&2
    exit 2
  fi
}

restart_workflows_contain() {
  local workflow
  for workflow in ${RESTART_WORKFLOWS[@]+"${RESTART_WORKFLOWS[@]}"}; do
    [[ "$workflow" == "$1" ]] && return 0
  done
  return 1
}

# Prints the selected workflow a PID record belongs to. The state name starts with the file name of
# the resolved workflow, and the start record next to it names the exact one. Versions before that
# record leave only the live command line to tell equal file names apart. Returns 2 when several
# workflows share the name and nothing decides. ManagedProcessStore writes the start record: the
# workflow path, which newer versions follow with a NUL character and the env file path (ADR 0154).
workflow_for_pid_file() {
  local pid_file="$1" name workflow resolved recorded="" pid
  local -a matches=()
  name="${pid_file##*/}"
  [[ "$name" =~ ^(.+)\.[0-9a-f]{12}\.pid$ ]] || return 1
  name="${BASH_REMATCH[1]}"
  if [[ -f "${pid_file%.pid}.workflow" ]]; then
    # Without a NUL character, read stores the whole file and reports its end as a failure.
    IFS= read -r -d '' recorded <"${pid_file%.pid}.workflow" || true
    recorded="${recorded%$'\n'}"
  fi
  for workflow in ${SELECTED_WORKFLOW_PATHS[@]+"${SELECTED_WORKFLOW_PATHS[@]}"}; do
    resolved="$(canonicalize_existing_or_future_path "$workflow")"
    [[ "${resolved##*/}" == "$name" ]] || continue
    if [[ -z "$recorded" ]]; then
      matches+=("$workflow")
    elif [[ "$resolved" == "$(canonicalize_existing_or_future_path "$recorded")" || "$workflow" -ef "$recorded" ]]; then
      printf '%s\n' "$workflow"
      return 0
    fi
  done
  if [[ "${#matches[@]}" -gt 1 ]]; then
    pid="$(tr -d '[:space:]' <"$pid_file" 2>/dev/null || true)"
    for workflow in "${matches[@]}"; do
      if is_live_managed_pid "$pid" && pid_has_last_argument "$pid" "$(java_path_spelling "$workflow")"; then
        printf '%s\n' "$workflow"
        return 0
      fi
    done
    return 2
  fi
  [[ "${#matches[@]}" -eq 1 ]] || return 1
  printf '%s\n' "${matches[0]}"
}

read_restart_record() {
  local workflow
  RESTART_WORKFLOWS=()
  [[ -f "$(restart_record)" ]] || return 0
  while IFS= read -r workflow || [[ -n "$workflow" ]]; do
    if selected_workflows_contain "$workflow" && ! restart_workflows_contain "$workflow"; then
      RESTART_WORKFLOWS+=("$workflow")
    fi
  done <"$(restart_record)"
}

# Collects the connected workflows that have a PID record or that an interrupted update still owes a
# restart. A worker someone stopped has neither, because stop removes both.
collect_restart_workflows() {
  local state_root pid_file workflow status
  RESTART_WORKFLOWS=()
  STOPPED_WORKFLOWS=()
  UPDATE_PID_FILES=()
  UNCLEAR_PID_FILES=()
  RESTART_WORKFLOWS_KNOWN=true
  if ! load_selected_workflow_paths; then
    RESTART_WORKFLOWS_KNOWN=false
    return 0
  fi
  read_restart_record
  for state_root in ${MANAGED_STATE_ROOTS[@]+"${MANAGED_STATE_ROOTS[@]}"}; do
    while IFS= read -r -d '' pid_file; do
      status=0
      workflow="$(workflow_for_pid_file "$pid_file")" || status=$?
      [[ "$status" -eq 1 ]] || UPDATE_PID_FILES+=("$pid_file")
      if [[ "$status" -eq 2 ]]; then
        UNCLEAR_PID_FILES+=("$pid_file")
      elif [[ "$status" -eq 0 ]]; then
        STOPPED_WORKFLOWS+=("$workflow")
        restart_workflows_contain "$workflow" || RESTART_WORKFLOWS+=("$workflow")
      fi
    done < <(managed_pid_files "$state_root")
  done
}

selected_workflows_contain() {
  local workflow
  for workflow in ${SELECTED_WORKFLOW_PATHS[@]+"${SELECTED_WORKFLOW_PATHS[@]}"}; do
    [[ "$workflow" == "$1" ]] && return 0
  done
  return 1
}

# Succeeds when a connected board was stopped before the update, so start --all would start it.
some_workers_stay_stopped() {
  local workflow
  [[ "$RESTART_WORKFLOWS_KNOWN" == true && "${#RESTART_WORKFLOWS[@]}" -gt 0 ]] || return 1
  for workflow in ${BOARDS_BEFORE_UPDATE[@]+"${BOARDS_BEFORE_UPDATE[@]}"}; do
    restart_workflows_contain "$workflow" || return 0
  done
  return 1
}

# Prints the recorded workflows that this run does not manage. Several manifests can share a config
# directory, and an interrupted update of another one still owes its boards a restart. Boards of the
# selected manifest that guided setup disconnected during this run are not among them.
restart_entries_of_other_manifests() {
  local entry board
  [[ -f "$(restart_record)" ]] || return 0
  while IFS= read -r entry || [[ -n "$entry" ]]; do
    [[ -n "$entry" ]] || continue
    ! selected_workflows_contain "$entry" || continue
    for board in ${BOARDS_BEFORE_UPDATE[@]+"${BOARDS_BEFORE_UPDATE[@]}"}; do
      [[ "$board" != "$entry" ]] || continue 2
    done
    printf '%s\n' "$entry"
  done <"$(restart_record)"
}

# Replaces the record only with a complete one. Callers can run it where errexit is off, so every step
# reports its own failure.
write_restart_record() {
  local record temporary others
  record="$(restart_record)"
  others="$(restart_entries_of_other_manifests)" || return 1
  if [[ "${#RESTART_WORKFLOWS[@]}" -eq 0 && -z "$others" ]]; then
    rm -f "$record"
    return
  fi
  temporary="$(mktemp "$CONFIG_DIR/.$RESTART_RECORD_NAME.XXXXXX")" || return 1
  if ! {
    { [[ "${#RESTART_WORKFLOWS[@]}" -eq 0 ]] || printf '%s\n' "${RESTART_WORKFLOWS[@]}"; } &&
      { [[ -z "$others" ]] || printf '%s\n' "$others"; }
  } >"$temporary" || ! mv -f "$temporary" "$record"; then
    rm -f "$temporary"
    echo "cannot update the list of boards to start again, so it stays as it was; check the free disk space and the permissions, then rerun the installer: $record" >&2
    return 1
  fi
}

# Call it once everything that this update stopped runs again.
forget_restart_record() {
  WORKERS_STOPPED=false
  CARD_HELPER_STOPPED=false
  RESTART_WORKFLOWS=()
  # When the manifest cannot be read here, the command has removed each board that it started.
  ! load_selected_workflow_paths || write_restart_record
}

# Status 3 means that the workers run and only the card helper failed, so it needs no error line here.
run_start() {
  local status=0
  "$BIN_DIR/symphony-trello" start "$@" || status=$?
  if [[ "$status" -ne 0 && "$status" -ne "$CARD_HELPER_NOT_STARTED" ]]; then
    printf 'Command failed with exit code %s: %s\n' "$status" "$BIN_DIR/symphony-trello start $*" >&2
  fi
  return "$status"
}

# Starts exactly the given workflows and takes each started one out of the record. One worker that
# fails does not keep the others stopped. Every start also tries the card helper, so the last one
# decides whether to return status 3.
start_workers() {
  local workflow other status helper_status=0 failed=false
  local -a remaining=()
  # A failed start can already have moved its board to a managed copy of the workflow and recorded that
  # path. The record keeps the new entry, because the boards are read here, before the starts.
  load_selected_workflow_paths || return 1
  for workflow in "$@"; do
    status=0
    # Guided setup can disconnect a board after the workers stopped.
    if selected_workflows_contain "$workflow"; then
      run_start --workflow "$workflow" || status=$?
      if [[ "$status" -ne 0 && "$status" -ne "$CARD_HELPER_NOT_STARTED" ]]; then
        failed=true
        continue
      fi
      helper_status="$status"
    fi
    remaining=()
    for other in ${RESTART_WORKFLOWS[@]+"${RESTART_WORKFLOWS[@]}"}; do
      [[ "$other" == "$workflow" ]] || remaining+=("$other")
    done
    RESTART_WORKFLOWS=(${remaining[@]+"${remaining[@]}"})
  done
  write_restart_record || failed=true
  [[ "$failed" == false ]] || return 1
  return "$helper_status"
}

print_what_is_stopped() {
  local workflow
  read_restart_record
  if [[ "${#RESTART_WORKFLOWS[@]}" -gt 0 ]]; then
    echo "An update stopped managed workers and did not confirm that they run again."
    echo "Rerunning the installer starts them again. To start them yourself, run:"
    for workflow in "${RESTART_WORKFLOWS[@]}"; do
      echo "  $INSTALLED_COMMAND start --workflow $(shell_literal "$workflow")"
    done
  elif [[ "$WORKERS_STOPPED" == true ]]; then
    echo "This update stopped managed workers and did not confirm that they run again."
    echo "Check them with: $INSTALLED_COMMAND status"
  fi
  if [[ "$CARD_HELPER_STOPPED" == true ]] ||
    { [[ "${#RESTART_WORKFLOWS[@]}" -gt 0 && -d "$STATE_HOME/card-helper" ]] && ! has_live_card_helper_pid && launcher_knows_card_helper; }; then
    echo "The card helper is stopped, so symphony-trello card commands are unavailable. To start it, run:"
    echo "  $INSTALLED_COMMAND card-helper start --all"
  fi
}

# Brings back what this run stopped. Boards that an earlier update left stopped wait for a complete
# update, because the installed app can be a new version whose workflow migration failed.
start_previous_version() {
  local status=0
  start_workers ${STOPPED_WORKFLOWS[@]+"${STOPPED_WORKFLOWS[@]}"} || status=$?
  if [[ "${#STOPPED_WORKFLOWS[@]}" -gt 0 && ("$status" -eq 0 || "$status" -eq "$CARD_HELPER_NOT_STARTED") ]]; then
    WORKERS_STOPPED=false
    echo "The previous version is still installed, and its workers were started again."
  fi
  if [[ "$CARD_HELPER_STOPPED" == true ]] && restart_card_helpers; then
    echo "The card helper of the previous version was started again."
  fi
}

# Runs when the installer exits. After an error between the stop and the replacement, the previous
# app still works, so what this run stopped starts again at once.
finish_interrupted_update() {
  local restored=true
  [[ "$DRY_RUN" == false && "$OTHER_INSTALLER_RUNS" == false ]] || return 0
  if [[ "$1" -eq "$CARD_HELPER_NOT_STARTED" && "$PHASE_TITLE" == "$WORKER_PHASE_TITLE" ]]; then
    # The workers run, and the message above names the command for the card helper.
    forget_restart_record || true
    return 0
  fi
  restore_previous_app || restored=false
  if [[ "$restored" == true && "$APP_REPLACED" == false && ("$WORKERS_STOPPED" == true || "$CARD_HELPER_STOPPED" == true) ]]; then
    start_previous_version >&2
  fi
  print_what_is_stopped >&2
}

user_systemd_available() {
  prepare_user_systemd_environment
  [[ "$OS_NAME" == "Linux" ]] &&
    need systemctl &&
    systemctl --user show-environment >/dev/null 2>&1
}

prepare_user_systemd_environment() {
  local runtime_dir
  if { [[ -z "${XDG_RUNTIME_DIR:-}" ]] || [[ ! -d "${XDG_RUNTIME_DIR:-}" ]]; } && need id; then
    runtime_dir="/run/user/$(id -u)"
    if [[ -d "$runtime_dir" ]]; then
      export XDG_RUNTIME_DIR="$runtime_dir"
    fi
  fi
  if [[ -z "${DBUS_SESSION_BUS_ADDRESS:-}" && -S "${XDG_RUNTIME_DIR:-}/bus" ]]; then
    export DBUS_SESSION_BUS_ADDRESS="unix:path=$XDG_RUNTIME_DIR/bus"
  fi
}

write_user_systemd_service() {
  local command_unit environment_file_unit path_unit
  command_unit="$(systemd_quote "$BIN_DIR/symphony-trello")"
  environment_file_unit="$(systemd_environment_file_path "$AUTOSTART_ENV_PATH")"
  path_unit="$(systemd_quote "PATH=$PATH")"
  run mkdir -p "$SYSTEMD_USER_DIR"
  if [[ "$DRY_RUN" == true ]]; then
    print_status WOULD " write user systemd service: $SYSTEMD_SERVICE_PATH"
    return
  fi
  cat >"$SYSTEMD_SERVICE_PATH" <<EOF
[Unit]
Description=Symphony for Trello managed local workers
Documentation=https://github.com/martin-francois/symphony-trello
StartLimitBurst=12
StartLimitIntervalSec=300

[Service]
Type=oneshot
RemainAfterExit=yes
Environment=$path_unit
EnvironmentFile=-$environment_file_unit
ExecStart=$command_unit start --all
# Only a stop that someone asks for by hand may drop a board from an unfinished update.
ExecStop=/usr/bin/env SYMPHONY_TRELLO_INSTALLER_UPDATE=stop $command_unit stop
Restart=on-failure
RestartSec=10s
# start exits with 3 when only the card helper failed; a failed unit would kill the running workers.
SuccessExitStatus=3

[Install]
WantedBy=default.target
EOF
}

# Without an argument the service also starts every connected board now.
enable_user_systemd_service() {
  local start_now="${1:-true}"
  write_autostart_environment_file
  write_user_systemd_service
  if [[ "$DRY_RUN" == true ]]; then
    print_status WOULD " enable user systemd service: $SYSTEMD_SERVICE_NAME"
    [[ "$start_now" == false ]] || print_status WOULD " start managed workers through user systemd"
    return 0
  fi
  if systemctl --user daemon-reload >/dev/null 2>&1 &&
    systemctl --user enable "$SYSTEMD_SERVICE_NAME" >/dev/null 2>&1 &&
    { [[ "$start_now" == false ]] || systemctl --user restart "$SYSTEMD_SERVICE_NAME" >/dev/null 2>&1; }; then
    print_status OK "  User systemd service enabled: $SYSTEMD_SERVICE_NAME"
    if need loginctl && [[ -n "${USER:-}" ]]; then
      if loginctl enable-linger "$USER" >/dev/null 2>&1; then
        print_status OK "  User lingering enabled for reboot autostart."
      else
        print_status NOTE "  Could not enable user lingering. The service will start when the user session starts."
      fi
    fi
    return 0
  fi
  print_status NOTE "  Could not enable the user systemd service. Falling back to direct start."
  return 1
}

# AbandonProcessGroup: launchd otherwise ends the workers and the card helper when the start command
# that launched them exits.
write_launch_agent() {
  write_autostart_environment_file
  run mkdir -p "$LAUNCH_AGENT_DIR"
  if [[ "$DRY_RUN" == true ]]; then
    print_status WOULD " write macOS LaunchAgent: $LAUNCH_AGENT_PATH"
    return
  fi
  : >"$LAUNCH_AGENT_PATH"
  chmod 600 "$LAUNCH_AGENT_PATH"
  cat >"$LAUNCH_AGENT_PATH" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "https://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>$(xml_escape "$LAUNCH_AGENT_LABEL")</string>
  <key>ProgramArguments</key>
  <array>
    <string>$(xml_escape "$BIN_DIR/symphony-trello")</string>
    <string>start</string>
    <string>--all</string>
  </array>
  <key>EnvironmentVariables</key>
  <dict>
$(xml_autostart_environment_entries)
  </dict>
  <key>RunAtLoad</key>
  <true/>
  <key>KeepAlive</key>
  <false/>
  <key>AbandonProcessGroup</key>
  <true/>
  <key>WorkingDirectory</key>
  <string>$(xml_escape "$HOME")</string>
  <key>StandardOutPath</key>
  <string>$(xml_escape "$STATE_HOME/launchagent.out.log")</string>
  <key>StandardErrorPath</key>
  <string>$(xml_escape "$STATE_HOME/launchagent.err.log")</string>
</dict>
</plist>
EOF
}

# Sets the LaunchAgent up for the next login, when launchd loads this directory. It does not load the
# agent now: launchctl returns before the workers have started, so their result would stay unknown.
enable_launch_agent() {
  write_launch_agent
  if [[ "$DRY_RUN" == true ]]; then
    print_status WOULD " enable macOS LaunchAgent: $LAUNCH_AGENT_LABEL"
    return 0
  fi
  if need launchctl && launchctl enable "gui/$(id -u)/$LAUNCH_AGENT_LABEL" >/dev/null 2>&1; then
    print_status OK "  macOS LaunchAgent enabled: $LAUNCH_AGENT_LABEL"
    return 0
  fi
  print_status NOTE "  Could not enable the macOS LaunchAgent."
  return 1
}

start_managed_workers() {
  local status=0 only_recorded=false autostart=false workflow
  if [[ "$NO_ONBOARD" == true && "$RESTART_WORKFLOWS_KNOWN" == true && "${#RESTART_WORKFLOWS[@]}" -eq 0 ]]; then
    print_status SKIP "  Managed workers: all of them were stopped before the update"
    return
  fi
  if some_workers_stay_stopped; then
    # The autostart services run start --all, which would also start boards that were stopped before
    # the update. Set them up for the next login and start only the recorded boards now.
    only_recorded=true
    if user_systemd_available; then
      enable_user_systemd_service false || true
    elif [[ "$OS_NAME" == "Darwin" ]]; then
      enable_launch_agent || true
    fi
    if [[ "$DRY_RUN" == true ]]; then
      for workflow in "${RESTART_WORKFLOWS[@]}"; do
        print_status WOULD " run: $BIN_DIR/symphony-trello start --workflow $workflow"
      done
      return
    fi
    start_workers "${RESTART_WORKFLOWS[@]}" || status=$?
  else
    if user_systemd_available && enable_user_systemd_service; then
      return
    fi
    if [[ "$OS_NAME" == "Darwin" ]] && enable_launch_agent; then
      autostart=true
    fi
    if [[ "$OS_NAME" == "Linux" ]] && need systemctl; then
      print_status NOTE "  User systemd is unavailable in this session. On headless Linux hosts, enable lingering and make sure the user systemd manager is available."
    fi
    if [[ "$DRY_RUN" == true ]]; then
      if [[ "$autostart" == true ]]; then
        print_status WOULD " start managed workers with: $BIN_DIR/symphony-trello start --all"
      else
        print_status WOULD " skip autostart and start managed workers with: $BIN_DIR/symphony-trello start --all"
      fi
      return
    fi
    if [[ "$autostart" == false ]]; then
      print_status NOTE "  Autostart service was not configured. After reboot or login, run: $INSTALLED_COMMAND start --all"
    fi
    run_start --all || status=$?
  fi
  [[ "$status" -eq 0 || "$status" -eq "$CARD_HELPER_NOT_STARTED" ]] || return "$status"
  print_status OK "  Managed workers started"
  if [[ "$only_recorded" == true ]]; then
    print_status NOTE "  Boards that were stopped before the update stay stopped."
  fi
  # A pending second helper restart decides the result, so do not stop before it.
  [[ "$CARD_HELPER_RESTART_FAILED" == true ]] || return "$status"
}

restart_card_helpers() {
  run "$BIN_DIR/symphony-trello" card-helper start --all --config-dir "$CONFIG_DIR" --state-home "$STATE_HOME" || return
  CARD_HELPER_STOPPED=false
}

# Repeats a restart that failed before the workers were started, because start --all can have started
# the helper of the selected manifest in the meantime.
retry_failed_card_helper_restart() {
  if [[ "$CARD_HELPER_RESTART_FAILED" == true ]] && ! restart_card_helpers; then
    exit "$CARD_HELPER_NOT_STARTED"
  fi
}

start_managed_workers_without_installer_completion() (
  unset "$INSTALLER_COMPLETION_ENV"
  start_managed_workers
)

platform_name() {
  local os arch distro
  os="${SYMPHONY_TRELLO_TEST_OS:-$(uname -s)}"
  arch="${SYMPHONY_TRELLO_TEST_ARCH:-$(uname -m)}"
  case "$arch" in
  x86_64 | amd64) arch="amd64" ;;
  arm64 | aarch64) arch="arm64" ;;
  esac
  case "$os" in
  Darwin) printf 'macOS %s\n' "$arch" ;;
  Linux)
    distro="Linux"
    if [[ -n "${SYMPHONY_TRELLO_TEST_OS_PRETTY_NAME:-}" ]]; then
      distro="$SYMPHONY_TRELLO_TEST_OS_PRETTY_NAME"
    elif [[ -r /etc/os-release ]]; then
      # shellcheck disable=SC1091
      . /etc/os-release
      distro="${PRETTY_NAME:-${NAME:-Linux}}"
    fi
    printf '%s %s\n' "$distro" "$arch"
    ;;
  *) printf '%s %s\n' "$os" "$arch" ;;
  esac
}

detect_supported_platform() {
  OS_NAME="${SYMPHONY_TRELLO_TEST_OS:-$(uname -s)}"
  OS_ARCH="${SYMPHONY_TRELLO_TEST_ARCH:-$(uname -m)}"
  case "$OS_ARCH" in
  x86_64 | amd64) OS_ARCH="amd64" ;;
  arm64 | aarch64) OS_ARCH="arm64" ;;
  esac
  case "$OS_NAME:$OS_ARCH" in
  Darwin:amd64 | Darwin:arm64 | Linux:amd64 | Linux:arm64) return 0 ;;
  *)
    echo "Unsupported platform: $OS_NAME $OS_ARCH" >&2
    echo "Supported platforms: macOS arm64/amd64, Linux arm64/amd64, and WSL2 through the Linux path." >&2
    exit 2
    ;;
  esac
}

prompt_yes_no() {
  local variable_name="$1"
  local prompt="$2"
  local unavailable_message="${3:-}"
  local prompt_answer
  if [[ -n "$unavailable_message" ]]; then
    prompt_from_terminal prompt_answer "$prompt" "$unavailable_message"
  else
    prompt_from_terminal prompt_answer "$prompt"
  fi
  case "$prompt_answer" in
  [yY]*) printf -v "$variable_name" true ;;
  *) printf -v "$variable_name" false ;;
  esac
}

prompt_yes_no_default_yes() {
  local variable_name="$1"
  local prompt="$2"
  local prompt_answer
  prompt_from_terminal prompt_answer "$prompt"
  case "$prompt_answer" in
  "" | [yY]*) printf -v "$variable_name" true ;;
  *) printf -v "$variable_name" false ;;
  esac
}

prepare_microos_var_root() {
  [[ "$LAYOUT_MODE" == "microos-var" ]] || return 0
  [[ -n "$MICROOS_VAR_ROOT" ]] || return 0
  if path_has_symlink_component "$MICROOS_VAR_ROOT"; then
    echo "Recommended MicroOS data root must not contain symlinked path components: $MICROOS_VAR_ROOT" >&2
    exit 2
  fi
  if [[ -d "$MICROOS_VAR_ROOT" ]]; then
    if [[ ! -w "$MICROOS_VAR_ROOT" ]]; then
      echo "Recommended MicroOS data root is not writable: $MICROOS_VAR_ROOT" >&2
      echo "Run:" >&2
      echo "  $(microos_var_root_create_command)" >&2
      exit 2
    fi
    if ! microos_var_root_mode_safe; then
      echo "Recommended MicroOS data root must not be writable by group or other: $MICROOS_VAR_ROOT" >&2
      echo "Run:" >&2
      echo "  $(microos_var_root_create_command)" >&2
      exit 2
    fi
    return
  fi
  echo
  echo "Detected MicroOS-like storage layout."
  echo "Symphony workspaces and dependency caches can become large, so this install will use:"
  echo "  $MICROOS_VAR_ROOT"
  if [[ "$DRY_RUN" == true ]]; then
    print_status WOULD " create MicroOS data root with:"
    echo "          $(microos_var_root_create_command)"
    return
  fi
  if ! terminal_available; then
    echo "Create the recommended MicroOS data root, then rerun this installer:" >&2
    echo "  $(microos_var_root_create_command)" >&2
    exit 2
  fi
  local create_command create_root=false
  create_command="$(microos_var_root_create_command)"
  echo "Create command:"
  echo "  $create_command"
  prompt_yes_no_default_yes create_root "Create this directory now? [Y/n] "
  if [[ "$create_root" != true ]]; then
    echo "Create the recommended MicroOS data root, then rerun this installer:" >&2
    echo "  $create_command" >&2
    exit 2
  fi
  if ! privileged_command_available; then
    echo "Creating the MicroOS data root requires root privileges." >&2
    echo "Install sudo/doas, run as root, or run this command before rerunning the installer:" >&2
    echo "  $create_command" >&2
    exit 2
  fi
  run_shell_command "$create_command"
  MICROOS_VAR_ROOT_CREATED=true
}

microos_var_root_mode_safe() {
  local mode group_digit other_digit
  mode="$(stat -c '%a' "$MICROOS_VAR_ROOT" 2>/dev/null)" || return 1
  mode="${mode: -3}"
  [[ "$mode" =~ ^[0-7][0-7][0-7]$ ]] || return 1
  group_digit="${mode:1:1}"
  other_digit="${mode:2:1}"
  (((8#$group_digit & 2) == 0 && (8#$other_digit & 2) == 0))
}

microos_var_root_create_command() {
  local prefix username groupname
  prefix="$(privileged_command_prefix || true)"
  username="$(current_username)"
  groupname="$(current_groupname)"
  printf '%sinstall -d -m 0750 -o %s -g %s %s' \
    "$prefix" "$(shell_literal "$username")" "$(shell_literal "$groupname")" "$(shell_literal "$MICROOS_VAR_ROOT")"
}

detected_package_manager() {
  if [[ "$OS_NAME" == "Darwin" ]] && need brew; then
    echo brew
  elif transactional_package_system; then
    echo transactional-update
  elif need apt-get; then
    echo apt-get
  elif need dnf; then
    echo dnf
  elif need yum; then
    echo yum
  elif need pacman; then
    echo pacman
  elif need zypper; then
    echo zypper
  else
    echo none
  fi
}

os_release_id() {
  if [[ -n "${SYMPHONY_TRELLO_TEST_OS_ID:-}" ]]; then
    printf '%s\n' "$SYMPHONY_TRELLO_TEST_OS_ID"
    return
  fi
  if [[ -r /etc/os-release ]]; then
    local ID=""
    # shellcheck disable=SC1091
    . /etc/os-release
    printf '%s\n' "$ID"
  fi
}

os_release_id_like() {
  if [[ -n "${SYMPHONY_TRELLO_TEST_OS_ID_LIKE:-}" ]]; then
    printf '%s\n' "$SYMPHONY_TRELLO_TEST_OS_ID_LIKE"
    return
  fi
  if [[ -r /etc/os-release ]]; then
    local ID_LIKE=""
    # shellcheck disable=SC1091
    . /etc/os-release
    printf '%s\n' "$ID_LIKE"
  fi
}

os_release_pretty_name() {
  if [[ -n "${SYMPHONY_TRELLO_TEST_OS_PRETTY_NAME:-}" ]]; then
    printf '%s\n' "$SYMPHONY_TRELLO_TEST_OS_PRETTY_NAME"
    return
  fi
  if [[ -r /etc/os-release ]]; then
    local NAME="" PRETTY_NAME=""
    # shellcheck disable=SC1091
    . /etc/os-release
    printf '%s\n' "${PRETTY_NAME:-${NAME:-}}"
  fi
}

transactional_update_command() {
  if [[ -n "${SYMPHONY_TRELLO_TEST_TRANSACTIONAL_UPDATE:-}" ]]; then
    [[ -x "$SYMPHONY_TRELLO_TEST_TRANSACTIONAL_UPDATE" ]] || return 1
    printf '%s\n' "$SYMPHONY_TRELLO_TEST_TRANSACTIONAL_UPDATE"
    return 0
  fi
  if need transactional-update; then
    printf 'transactional-update\n'
    return 0
  fi
  if [[ -x /usr/sbin/transactional-update ]]; then
    printf '/usr/sbin/transactional-update\n'
    return 0
  fi
  if [[ -x /sbin/transactional-update ]]; then
    printf '/sbin/transactional-update\n'
    return 0
  fi
  return 1
}

transactional_package_system() {
  [[ "$OS_NAME" == "Linux" ]] || return 1
  transactional_update_command >/dev/null || return 1
  local id id_like pretty
  id="$(os_release_id)"
  id_like="$(os_release_id_like)"
  pretty="$(os_release_pretty_name)"
  case " $id $id_like $pretty " in
  *[Mm]icro[Oo][Ss]* | *[Ll]eap-[Mm]icro* | *[Ll]eap\ [Mm]icro* | *[Ss][Ll]-[Mm]icro* | *[Aa]eon* | *[Kk]alpa* | *"SLE Micro"* | *"SUSE Linux Enterprise Micro"*) return 0 ;;
  *) return 1 ;;
  esac
}

effective_uid() {
  printf '%s\n' "${SYMPHONY_TRELLO_TEST_EUID:-$EUID}"
}

privileged_command_prefix() {
  if [[ "$(effective_uid)" == "0" ]]; then
    printf ''
    return 0
  fi
  [[ "${SYMPHONY_TRELLO_TEST_NO_PRIVILEGE_HELPERS:-false}" == true ]] && return 1
  if need sudo; then
    printf 'sudo '
    return 0
  fi
  if need doas; then
    printf 'doas '
    return 0
  fi
  return 1
}

privileged_command_available() {
  if [[ "${SYMPHONY_TRELLO_TEST_NO_PRIVILEGE_HELPERS:-false}" == true ]]; then
    [[ "$(effective_uid)" == "0" ]]
    return
  fi
  [[ "$(effective_uid)" == "0" ]] || need sudo || need doas
}

transactional_package_install_root_command() {
  local transactional_update
  transactional_update="$(transactional_update_command)" || return
  local -a package_names=()
  local package
  for package in "$@"; do
    case "$package" in
    git) package_names+=("git") ;;
    java) package_names+=("java-25-openjdk-devel") ;;
    node) package_names+=("nodejs" "npm") ;;
    gh) package_names+=("gh") ;;
    esac
  done
  if [[ "${#package_names[@]}" -eq 0 ]]; then
    return
  fi
  printf '%s --non-interactive pkg install' "$transactional_update"
  printf ' %s' "${package_names[@]}"
  printf '\n'
}

package_install_root_command() {
  local -a packages=("$@")
  local package="${packages[0]:-}"
  if [[ "${#packages[@]}" -eq 0 ]]; then
    return
  fi
  if [[ "${#packages[@]}" -gt 1 ]]; then
    if transactional_package_system; then
      transactional_package_install_root_command "${packages[@]}"
    fi
    return
  fi
  if [[ "$OS_NAME" == "Darwin" ]]; then
    if need brew; then
      case "$package" in
      git) printf 'brew install git\n' ;;
      java) printf 'brew install openjdk@25\n' ;;
      node) printf 'brew install node\n' ;;
      gh) printf 'brew install gh\n' ;;
      esac
    fi
    return
  fi
  if transactional_package_system; then
    transactional_package_install_root_command "$package"
  elif need apt-get; then
    local apt_prefix=""
    if [[ "$APT_UPDATED" == false ]]; then
      apt_prefix="apt-get update && "
    fi
    case "$package" in
    git) printf '%sapt-get install -y git\n' "$apt_prefix" ;;
    java) printf '%sapt-get install -y openjdk-25-jdk\n' "$apt_prefix" ;;
    node) printf '%sapt-get install -y nodejs npm\n' "$apt_prefix" ;;
    gh) printf '%sapt-get install -y gh\n' "$apt_prefix" ;;
    esac
  elif need dnf; then
    case "$package" in
    git) printf 'dnf install -y git\n' ;;
    java) printf 'dnf install -y java-25-openjdk-devel\n' ;;
    node) printf 'dnf install -y nodejs npm\n' ;;
    gh) printf 'dnf install -y gh\n' ;;
    esac
  elif need yum; then
    case "$package" in
    git) printf 'yum install -y git\n' ;;
    java) printf 'yum install -y java-25-openjdk-devel\n' ;;
    node) printf 'yum install -y nodejs npm\n' ;;
    gh) printf 'yum install -y gh\n' ;;
    esac
  elif need pacman; then
    case "$package" in
    git) printf 'pacman -S --needed git\n' ;;
    java) printf 'pacman -S --needed jdk-openjdk\n' ;;
    node) printf 'pacman -S --needed nodejs npm\n' ;;
    gh) printf 'pacman -S --needed github-cli\n' ;;
    esac
  elif need zypper; then
    case "$package" in
    git) printf 'zypper install -y git\n' ;;
    java) printf 'zypper install -y java-25-openjdk-devel\n' ;;
    node) printf 'zypper install -y nodejs npm\n' ;;
    gh) printf 'zypper install -y gh\n' ;;
    esac
  fi
}

package_install_command() {
  local command root_prefix
  command="$(package_install_root_command "$@")"
  [[ -z "$command" ]] && return
  if [[ "$OS_NAME" == "Darwin" ]]; then
    printf '%s\n' "$command"
    return
  fi
  root_prefix="$(privileged_command_prefix)" || return
  if [[ -z "$root_prefix" ]]; then
    printf '%s\n' "$command"
    return
  fi
  local prefixed=""
  while [[ "$command" == *" && "* ]]; do
    prefixed+="${root_prefix}${command%% && *} && "
    command="${command#* && }"
  done
  prefixed+="${root_prefix}${command}"
  printf '%s\n' "$prefixed"
}

activate_brew_openjdk() {
  if [[ "$OS_NAME" != "Darwin" ]] || ! need brew; then
    return
  fi
  local prefix
  prefix="$(brew --prefix openjdk@25 2>/dev/null || true)"
  if [[ -n "$prefix" && -x "$prefix/bin/java" ]]; then
    BREW_OPENJDK_BIN="$prefix/bin"
    case ":$PATH:" in
    *":$BREW_OPENJDK_BIN:"*) ;;
    *) export PATH="$BREW_OPENJDK_BIN:$PATH" ;;
    esac
  fi
}

run_shell_command() {
  local command="$1"
  print_status RUN "  $command"
  if [[ "$DRY_RUN" == false ]]; then
    bash -c "$command"
  fi
}

mark_package_command_completed() {
  local command="$1"
  if [[ "$command" == *"apt-get update"* ]]; then
    APT_UPDATED=true
  fi
}

package_command_requires_reboot() {
  [[ "$1" == *"transactional-update "* ]]
}

transactional_package_label() {
  case "$1" in
  git) printf 'Git\n' ;;
  java) printf 'Java 25+ JDK\n' ;;
  node) printf 'Node.js/npm for Codex CLI installation\n' ;;
  gh) printf 'GitHub CLI\n' ;;
  *) printf '%s\n' "$1" ;;
  esac
}

collect_missing_transactional_packages() {
  local -a packages=()
  if [[ "$INSTALL_SOURCE" == "source-checkout" ]] && ! need git; then
    packages+=("git")
  fi
  if ! jdk_compatible; then
    packages+=("java")
  fi
  if [[ "$NO_ONBOARD" == false ]] && ! codex_authenticated && ! need codex && ! need npm; then
    packages+=("node")
  fi
  if ((${#packages[@]} > 0)); then
    printf '%s\n' "${packages[@]}"
  fi
}

explain_transactional_reboot_and_exit() {
  echo
  echo "Package installation was scheduled with transactional-update."
  echo "Reboot this machine so the new system snapshot becomes active, then rerun this installer."
  exit 2
}

install_missing_transactional_packages_or_exit() {
  local -a packages=()
  local package command root_command answer
  while IFS= read -r package; do
    [[ -n "$package" ]] && packages+=("$package")
  done < <(collect_missing_transactional_packages)
  if [[ "${#packages[@]}" -eq 0 ]]; then
    return
  fi
  command="$(package_install_command "${packages[@]}" || true)"
  if [[ -z "$command" ]]; then
    root_command="$(package_install_root_command "${packages[@]}")"
    if [[ -n "$root_command" && "$(effective_uid)" != "0" ]]; then
      echo
      echo "Missing prerequisites need OS package installation:"
      for package in "${packages[@]}"; do
        echo "  - $(transactional_package_label "$package")"
      done
      echo "Automatic install requires root, sudo, or doas."
      echo "Run this command as root:"
      echo "  $root_command"
      echo "Then reboot this machine and rerun this installer."
      exit 2
    fi
    return
  fi
  echo
  echo "Missing prerequisites need OS package installation:"
  for package in "${packages[@]}"; do
    echo "  - $(transactional_package_label "$package")"
  done
  echo "Proposed install command:"
  echo "  $command"
  prompt_yes_no \
    answer \
    "Run this command now? [y/N] " \
    "This step needs an interactive terminal. Rerun the installer from a terminal or install the missing prerequisites manually first."
  if [[ "$answer" != true ]]; then
    echo "Install the missing prerequisites, reboot if you used transactional-update, then rerun this installer."
    exit 2
  fi
  run_shell_command "$command"
  mark_package_command_completed "$command"
  explain_transactional_reboot_and_exit
}

install_package_or_exit() {
  local label="$1"
  local package="$2"
  local fallback="$3"
  local command root_command answer
  command="$(package_install_command "$package" || true)"
  if [[ -z "$command" ]]; then
    root_command="$(package_install_root_command "$package")"
    if [[ -n "$root_command" && "$(effective_uid)" != "0" ]]; then
      echo
      echo "$label is missing."
      echo "Automatic install requires root, sudo, or doas."
      echo "Run this command as root:"
      echo "  $root_command"
      echo "Then rerun this installer."
      exit 2
    fi
    echo "$label is required, but this installer does not know a package-manager command for this platform."
    echo "$fallback"
    echo "Then rerun this installer."
    exit 2
  fi
  echo
  echo "$label is missing."
  echo "Proposed install command:"
  echo "  $command"
  prompt_yes_no \
    answer \
    "Run this command now? [y/N] " \
    "This step needs an interactive terminal. Rerun the installer from a terminal or install the missing prerequisite manually first."
  if [[ "$answer" != true ]]; then
    echo "$fallback"
    echo "Then rerun this installer."
    exit 2
  fi
  run_shell_command "$command"
  mark_package_command_completed "$command"
  if package_command_requires_reboot "$command"; then
    explain_transactional_reboot_and_exit
  fi
  print_status OK "  $label installed"
}

codex_authenticated() {
  need codex && codex login status >/dev/null 2>&1
}

install_codex_with_user_local_npm() {
  if ! need npm; then
    local node_command
    node_command="$(package_install_command node || true)"
    [[ -z "$node_command" ]] && explain_manual_node_install_and_exit
    run_shell_command "$node_command"
    mark_package_command_completed "$node_command"
    if package_command_requires_reboot "$node_command"; then
      explain_transactional_reboot_and_exit
    fi
    if ! need npm; then
      echo "Node.js/npm was installed, but npm is not available in this shell yet." >&2
      echo "Open a new terminal with npm on PATH, then rerun this installer." >&2
      exit 2
    fi
    print_status OK "  Node.js/npm installed"
  fi
  run mkdir -p "$CODEX_NPM_PREFIX" "$BIN_DIR"
  run_shell_command "$(codex_npm_install_command)"
  run ln -sf "$CODEX_NPM_PREFIX/bin/codex" "$BIN_DIR/codex"
  export PATH="$BIN_DIR:$CODEX_NPM_PREFIX/bin:$PATH"
}

codex_install_plan() {
  if need npm; then
    printf 'Symphony-managed npm at %s (Node.js/npm installed: yes)\n' "$CODEX_NPM_PREFIX"
  else
    printf 'Symphony-managed npm at %s (Node.js/npm installed: no)\n' "$CODEX_NPM_PREFIX"
  fi
}

codex_npm_install_command() {
  printf 'npm install --global --prefix %s @openai/codex\n' "$(shell_literal "$CODEX_NPM_PREFIX")"
}

print_codex_npm_install_plan() {
  echo "Install Codex CLI with Symphony-managed npm."
  echo "  Install location: $CODEX_NPM_PREFIX"
  echo "  Command link: $BIN_DIR/codex"
  echo "This keeps system-wide npm packages unchanged."
  if need npm; then
    :
  else
    local node_command
    node_command="$(package_install_command node || true)"
    [[ -z "$node_command" ]] && explain_manual_node_install_and_exit
    echo "  Node.js/npm install: $node_command"
  fi
  echo "  Codex CLI install: $(codex_npm_install_command)"
}

explain_manual_node_install_and_exit() {
  local root_command
  root_command="$(package_install_root_command node)"
  echo "Automatic Node.js/npm install requires root, sudo, or doas."
  if [[ -n "$root_command" && "$(effective_uid)" != "0" ]]; then
    echo "Run this command as root:"
    echo "  $root_command"
  else
    echo "Install Node.js with npm from https://nodejs.org/ or your OS package manager."
  fi
  echo "Then rerun this installer."
  exit 2
}

install_codex_or_exit() {
  local answer
  if codex_authenticated; then
    return
  fi
  if need codex; then
    return
  fi
  echo
  if need npm; then
    echo "Codex CLI is missing."
  else
    echo "Codex CLI is missing and needs Node.js with npm."
  fi
  print_codex_npm_install_plan
  prompt_yes_no answer "Run now? [y/N] "
  if [[ "$answer" != true ]]; then
    echo "Install Codex CLI, then rerun this installer."
    echo "The installer will help you log in after it finds Codex CLI."
    exit 2
  fi
  install_codex_with_user_local_npm
  if ! need codex; then
    echo "Codex CLI was installed, but codex is not available in this shell yet." >&2
    echo "Add $BIN_DIR or $CODEX_NPM_PREFIX/bin to PATH, then rerun this installer." >&2
    exit 2
  fi
  print_status OK "  Codex CLI installed"
}

ensure_prerequisites() {
  if transactional_package_system; then
    install_missing_transactional_packages_or_exit
  fi
  if [[ "$INSTALL_SOURCE" == "source-checkout" ]] && ! need git; then
    install_package_or_exit "Git" "git" "Install Git from https://git-scm.com/downloads or your OS package manager."
  fi
  if ! jdk_compatible; then
    install_package_or_exit "Java 25+ JDK" "java" "Install a Java 25 or newer JDK with javac, then make java and javac available on PATH."
    activate_brew_openjdk
    if ! jdk_compatible; then
      echo "Java was installed, but java and javac are not available in this shell yet." >&2
      if [[ -n "$BREW_OPENJDK_BIN" ]]; then
        echo "Add $BREW_OPENJDK_BIN to PATH, then rerun this installer." >&2
      else
        echo "Open a new terminal with Java 25+ on PATH, then rerun this installer." >&2
      fi
      exit 2
    fi
  fi
  prepare_microos_var_root
  if [[ "$NO_ONBOARD" == false ]]; then
    install_codex_or_exit
  fi
}

print_dry_run_package_offer() {
  local label="$1"
  local package="$2"
  local command
  command="$(package_install_command "$package" || true)"
  print_status WOULD " offer to install $label${command:+ with: $command}"
  mark_package_command_completed "$command"
}

print_dry_run_transactional_package_plan() {
  local -a packages=()
  local package command root_command
  while IFS= read -r package; do
    [[ -n "$package" ]] && packages+=("$package")
  done < <(collect_missing_transactional_packages)
  if [[ "${#packages[@]}" -eq 0 ]]; then
    return 1
  fi
  command="$(package_install_command "${packages[@]}" || true)"
  root_command="$(package_install_root_command "${packages[@]}")"
  print_status WOULD " offer to install missing OS packages:"
  for package in "${packages[@]}"; do
    echo "          - $(transactional_package_label "$package")"
  done
  if [[ -n "$command" ]]; then
    echo "          Command: $command"
  elif [[ -n "$root_command" ]]; then
    echo "          Run as root: $root_command"
  fi
  print_status WOULD " stop after transactional-update and ask you to reboot, then rerun this installer."
  return 0
}

print_dry_run_codex_plan() {
  local npm_status
  if need npm; then
    npm_status="yes"
  else
    npm_status="no"
  fi
  print_status WOULD " offer to install Codex CLI with Symphony-managed npm:"
  echo "          Install location: $CODEX_NPM_PREFIX"
  echo "          Command link: $BIN_DIR/codex"
  echo "          Node.js/npm installed: $npm_status"
}

print_dry_run_prerequisite_plan() {
  if transactional_package_system && print_dry_run_transactional_package_plan; then
    DRY_RUN_STOPS_AFTER_PREREQUISITES=true
    return
  fi
  if [[ "$INSTALL_SOURCE" == "source-checkout" ]] && ! need git; then
    print_dry_run_package_offer "Git" git
  fi
  if ! jdk_compatible; then
    print_dry_run_package_offer "Java 25+ JDK" java
  fi
  if [[ "$NO_ONBOARD" == false ]] && ! need codex; then
    print_dry_run_codex_plan
  fi
}

jdk_compatible() {
  if ! need java || ! need javac; then
    return 1
  fi
  local java_version javac_version
  java_version="$(java -version 2>&1 | sed -n 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -1)"
  javac_version="$(javac -version 2>&1 | sed -n 's/javac \([0-9][0-9]*\).*/\1/p' | head -1)"
  [[ -n "$java_version" && -n "$javac_version" && "$java_version" -ge 25 && "$javac_version" -ge 25 ]]
}

validate_release_inputs
if [[ "$INSTALL_SOURCE" == "source-checkout" ]]; then
  validate_source_inputs
fi
detect_supported_platform
choose_default_layout
validate_app_path_option_values
validate_bin_dir_option_value
SYMPHONY_HOME="$(absolutize_path "$SYMPHONY_HOME")"
APP_DIR="$(absolutize_path "$APP_DIR")"
while [[ "$APP_DIR" == ?*/ || "$APP_DIR" == ?*/. ]]; do APP_DIR="${APP_DIR%/*}"; done
CONFIG_DIR="$(absolutize_path "$CONFIG_DIR")"
WORKSPACE_ROOT="$(absolutize_path "$WORKSPACE_ROOT")"
STATE_HOME="$(absolutize_path "$STATE_HOME")"
BIN_DIR="$(absolutize_path "$BIN_DIR")"
CONNECTED_BOARDS_PATH="$(absolutize_path "${SYMPHONY_TRELLO_MANIFEST:-$CONFIG_DIR/connected-boards.json}")"
CACHE_DIR="$(absolutize_path "$CACHE_DIR")"
CODEX_NPM_PREFIX="$(absolutize_path "$CODEX_NPM_PREFIX")"
CODEX_SKILL_DIR="$(absolutize_path "$CODEX_SKILL_DIR")"
refresh_service_manager_paths
validate_app_paths
validate_command_directory
INSTALL_CONTEXT_FILE="$STATE_HOME/install-context.properties"
CONFIG_INSTALL_CONTEXT_FILE="$CONFIG_DIR/install-context.properties"
activate_managed_codex_path
activate_brew_openjdk

resolve_app_swap_paths
UPDATING_EXISTING_APP=false
if app_or_interrupted_app_exists; then
  UPDATING_EXISTING_APP=true
fi
MANAGED_STATE_ROOTS=()
refresh_managed_state_roots() {
  MANAGED_STATE_ROOTS=()
  if [[ "$UPDATING_EXISTING_APP" == true ]]; then
    local state_root ancestor
    for state_root in "$STATE_HOME" "$(legacy_state_home)"; do
      # A failed directory test also means an ancestor denied traversal.
      ancestor="$state_root"
      while [[ ! -e "$ancestor" && ! -L "$ancestor" && "$ancestor" != / && "$ancestor" != . ]]; do
        ancestor="$(path_parent "$ancestor")"
      done
      if [[ ! -d "$ancestor" || ! -x "$ancestor" ]]; then
        echo "Cannot inspect the managed worker state directory: $state_root" >&2
        exit 2
      fi
      if [[ -d "$state_root" ]] && ! find -H "$state_root" -maxdepth 1 -type f -name '*.pid' -print0 >/dev/null; then
        echo "Cannot inspect the managed worker state directory: $state_root" >&2
        exit 2
      fi
    done
    while IFS= read -r state_root; do
      [[ -n "$state_root" ]] && MANAGED_STATE_ROOTS+=("$state_root")
    done < <(managed_state_roots_with_pid)
  fi
}
refresh_managed_state_roots
RESTART_MANAGED_WORKERS=false
if [[ "${#MANAGED_STATE_ROOTS[@]}" -gt 0 && -x "$BIN_DIR/symphony-trello" ]]; then
  RESTART_MANAGED_WORKERS=true
  refuse_foreign_legacy_workers "${MANAGED_STATE_ROOTS[@]}"
fi
collect_restart_workflows
BOARDS_BEFORE_UPDATE=(${SELECTED_WORKFLOW_PATHS[@]+"${SELECTED_WORKFLOW_PATHS[@]}"})
if [[ "$UPDATING_EXISTING_APP" == true ]]; then
  PLAN_TITLE="Update plan"
  APP_PHASE_TITLE="Updating Symphony"
else
  PLAN_TITLE="Install plan"
  APP_PHASE_TITLE="Installing Symphony"
fi
WORKER_PHASE_TITLE="Starting managed workers"
if [[ "$RESTART_MANAGED_WORKERS" == true || "${#RESTART_WORKFLOWS[@]}" -gt 0 ]]; then
  WORKER_PHASE_TITLE="Restarting managed workers"
fi
PREREQUISITES_PHASE_TITLE="Checking prerequisites"
SETUP_PHASE_TITLE="Running setup"
SETUP_PHASE_PLANNED=false
WORKER_PHASE_PLANNED=false
if [[ "$NO_ONBOARD" == false ]]; then
  SETUP_PHASE_PLANNED=true
  WORKER_PHASE_PLANNED=true
elif [[ "${#RESTART_WORKFLOWS[@]}" -gt 0 || ("$RESTART_MANAGED_WORKERS" == true && "$RESTART_WORKFLOWS_KNOWN" == false) ]]; then
  WORKER_PHASE_PLANNED=true
fi
PLANNED_PHASES=("$PREREQUISITES_PHASE_TITLE" "$APP_PHASE_TITLE")
if [[ "$SETUP_PHASE_PLANNED" == true ]]; then
  PLANNED_PHASES+=("$SETUP_PHASE_TITLE")
fi
if [[ "$WORKER_PHASE_PLANNED" == true ]]; then
  PLANNED_PHASES+=("$WORKER_PHASE_TITLE")
fi
INSTALLED_COMMAND="$(installed_command_display)"
PREREQUISITES_RECOVERY="Follow the prerequisite steps above, then rerun the installer."
APP_RECOVERY="Fix the problem above, then rerun the installer."
SETUP_RECOVERY="Fix the problem above, then rerun the installer or run: $INSTALLED_COMMAND setup-local"
workers_recovery() {
  if some_workers_stay_stopped; then
    printf '%s\n' "Fix the problem above, then rerun the installer."
  else
    printf '%s\n' "Fix the problem above, then run: $INSTALLED_COMMAND start --all"
  fi
}

print_heading "Symphony for Trello installer"
echo "Detected $(platform_name)"
echo
print_heading "$PLAN_TITLE"
if [[ "$INSTALL_SOURCE" == "source-checkout" ]]; then
  echo "Source: Git checkout"
  echo "Repository: $(display_repo_source "$REPO_URL")"
  echo "Ref: $REF"
else
  echo "Source: release archive"
  echo "Version: $VERSION"
  echo "Release assets: $RELEASE_BASE_URL"
fi
echo "Install: $APP_DIR"
echo "Config: $CONFIG_DIR"
echo "Workspaces: $WORKSPACE_ROOT"
echo "State/logs: $STATE_HOME"
echo "Command: $BIN_DIR/symphony-trello"
echo "Codex skill: $CODEX_SKILL_DIR"
if [[ "$DRY_RUN" == true ]]; then
  echo
  print_heading "Dry run: no files changed."
fi
trap report_failed_phase EXIT

begin_phase "$PREREQUISITES_PHASE_TITLE" "$PREREQUISITES_RECOVERY"
if [[ "$INSTALL_SOURCE" == "source-checkout" ]]; then
  if need git; then print_status OK "  Git"; else print_status NEEDED "  Git"; fi
fi
if jdk_compatible; then print_status OK "  Java 25+ JDK"; else print_status NEEDED "  Java 25+ JDK"; fi
if need codex; then
  print_status OK "  Codex CLI"
elif [[ "$NO_ONBOARD" == true ]]; then
  print_status SKIP "  Codex CLI (only needed for guided setup; skipped by --no-onboard)"
else
  print_status NEEDED "  Codex CLI"
fi

if [[ "$DRY_RUN" == true ]]; then
  print_dry_run_prerequisite_plan
  if [[ "$DRY_RUN_STOPS_AFTER_PREREQUISITES" == true ]]; then
    exit 0
  fi
  prepare_microos_var_root
  begin_phase "$APP_PHASE_TITLE" "$APP_RECOVERY"
  if [[ "$INSTALL_SOURCE" == "source-checkout" ]]; then
    print_status WOULD " clone or update: $APP_DIR"
    print_status WOULD " build packaged Quarkus app with Maven wrapper"
  else
    print_status WOULD " download release archive: $RELEASE_BASE_URL/symphony-trello-$VERSION.tar.gz"
    print_status WOULD " verify SHA3-256 checksum from: $RELEASE_BASE_URL/checksums.txt"
    signature_check_mode="$(release_signature_check_mode)"
    if [[ "$signature_check_mode" == "verify" ]]; then
      print_status WOULD " verify release signature with GitHub CLI: $RELEASE_BASE_URL/$(release_signature_bundle_name)"
    else
      print_status WOULD " skip release signature check: $(release_signature_skip_reason "$signature_check_mode")"
    fi
    print_status WOULD " unpack release archive into: $APP_DIR"
  fi
  if [[ "$RESTART_MANAGED_WORKERS" == true ]]; then
    print_status WOULD " stop managed workers once the new app is ready"
  fi
  print_status WOULD " install command: $BIN_DIR/symphony-trello"
  if codex_skill_owned_by_user; then
    print_status SKIP " Codex skill: $CODEX_SKILL_DIR exists and was not made by this installer"
  else
    print_status WOULD " install Codex skill: $CODEX_SKILL_DIR"
  fi
  if [[ -d "$APP_DIR" ]]; then
    print_status WOULD " check generated workflows after the update: symphony-trello migrate-workflows"
  fi
  apply_telemetry_environment_preference
  offer_path_setup
  if [[ "$SETUP_PHASE_PLANNED" == true ]]; then
    begin_phase "$SETUP_PHASE_TITLE" "$SETUP_RECOVERY"
    print_status WOULD " run guided setup: $BIN_DIR/symphony-trello setup-local"
  fi
  if [[ "$WORKER_PHASE_PLANNED" == true ]]; then
    begin_phase "$WORKER_PHASE_TITLE" "$(workers_recovery)"
    start_managed_workers
  fi
  exit 0
fi

ensure_prerequisites

if [[ "$NO_ONBOARD" == false ]] && ! codex login status >/dev/null 2>&1; then
  browser=""
  login_command=""
  echo
  echo "Codex CLI is installed but not logged in."
  prompt_from_terminal browser "Can this machine open a browser for Codex login? [Y/n] "
  case "$browser" in
  [nN]*)
    login_command="codex login --device-auth"
    if ! run_interactive codex login --device-auth; then
      echo "Codex login did not complete successfully." >&2
      echo "Run \`$login_command\`, then rerun this installer." >&2
      exit 2
    fi
    ;;
  *)
    login_command="codex login"
    if ! run_interactive codex login; then
      echo "Codex login did not complete successfully." >&2
      echo "Run \`$login_command\`, then rerun this installer." >&2
      exit 2
    fi
    ;;
  esac
  if ! codex login status >/dev/null 2>&1; then
    echo "Codex login did not complete successfully." >&2
    echo "Run \`$login_command\`, then rerun this installer." >&2
    exit 2
  fi
  print_status OK "  Codex CLI logged in"
fi

begin_phase "$APP_PHASE_TITLE" "$APP_RECOVERY"
lock_app_update
if [[ "$UPDATING_EXISTING_APP" != "$(app_or_interrupted_app_exists && echo true || echo false)" ]]; then
  echo "The installed app changed after the plan above. Rerun the installer." >&2
  exit 2
fi
refuse_unusable_restart_record
finish_interrupted_replacement
PREVIOUS_APP_VERSION=""
if [[ "$UPDATING_EXISTING_APP" == true ]]; then
  PREVIOUS_APP_VERSION="$(command_app_version || true)"
fi
require_previous_app_version
if [[ "$INSTALL_SOURCE" == "source-checkout" ]]; then
  prepare_source_checkout
fi
reject_major_downgrade
# Workers keep running until the replacement is complete, so a failed download or build stops nothing.
if [[ "$INSTALL_SOURCE" == "source-checkout" ]]; then
  stage_source_checkout
else
  stage_release_archive
fi
refuse_unexpected_live_app
refuse_mount_in_live_app
# Prompts, downloads, and builds give another configuration time to start a worker in a previously empty root.
refresh_managed_state_roots
if [[ "${#MANAGED_STATE_ROOTS[@]}" -gt 0 ]]; then
  refuse_foreign_legacy_workers "${MANAGED_STATE_ROOTS[@]}"
  if [[ "$RESTART_MANAGED_WORKERS" == false && -x "$BIN_DIR/symphony-trello" ]]; then
    echo "Managed workers appeared after the update plan. Rerun the installer to include them." >&2
    exit 2
  fi
fi
collect_restart_workflows
for unclear_pid_file in ${UNCLEAR_PID_FILES[@]+"${UNCLEAR_PID_FILES[@]}"}; do
  print_status NOTE "  Several connected boards use the workflow file name of this worker record, so the update cannot restart it. Start its board yourself: $unclear_pid_file"
done
if [[ "${#RESTART_WORKFLOWS[@]}" -gt 0 ]]; then
  if [[ "$WORKER_PHASE_PLANNED" == false ]]; then
    echo "Managed workers appeared after the update plan. Rerun the installer to include them." >&2
    exit 2
  fi
  write_restart_record
fi
# A failure from here on has to start the workers again, even one that comes before their stop.
WORKERS_STOPPED="$RESTART_MANAGED_WORKERS"
# The registrations in this directory also make a rerun start the helpers that a killed update stopped.
RESTART_CARD_HELPER=false
if [[ -d "$STATE_HOME/card-helper" ]]; then
  RESTART_CARD_HELPER=true
  if launcher_knows_card_helper; then
    if has_live_card_helper_pid; then
      CARD_HELPER_STOPPED=true
    fi
    run "$BIN_DIR/symphony-trello" card-helper stop --all --config-dir "$CONFIG_DIR" --state-home "$STATE_HOME"
  elif has_live_card_helper_pid; then
    echo "cannot stop card helper: launcher is missing or too old, and a recorded helper PID is still running." >&2
    echo "Restore the launcher or verify and stop the recorded helper, then rerun the installer." >&2
    exit 2
  fi
fi
if [[ "$RESTART_MANAGED_WORKERS" == true ]]; then
  # Temporary state-root migration tracked by https://github.com/martin-francois/symphony-trello/issues/678.
  for state_root in ${MANAGED_STATE_ROOTS[@]+"${MANAGED_STATE_ROOTS[@]}"}; do
    stop_managed_workers_in_root "$state_root"
  done
  print_status OK "  Managed workers stopped for the update"
elif [[ "$UPDATING_EXISTING_APP" == true && "${#MANAGED_STATE_ROOTS[@]}" -gt 0 ]]; then
  if any_live_managed_pid_files "${MANAGED_STATE_ROOTS[@]}"; then
    echo "Cannot stop managed workers because the installed command is missing: $BIN_DIR/symphony-trello" >&2
    echo "Stop the running Symphony worker processes manually, then rerun the installer." >&2
    exit 2
  fi
  if [[ "$DRY_RUN" == false ]]; then
    for state_root in "${MANAGED_STATE_ROOTS[@]}"; do
      remove_stale_managed_pid_files "$state_root"
    done
  fi
  print_status OK "  Removed stale managed worker pid files"
fi
replace_app
print_status OK "  App installed"
run mkdir -p "$BIN_DIR" "$CONFIG_DIR" "$WORKSPACE_ROOT" "$STATE_HOME"
if [[ "$DRY_RUN" == false ]]; then
  APP_DIR_LITERAL="$(shell_literal "$APP_DIR")"
  CONFIG_DIR_LITERAL="$(shell_literal "$CONFIG_DIR")"
  WORKSPACE_ROOT_LITERAL="$(shell_literal "$WORKSPACE_ROOT")"
  STATE_HOME_LITERAL="$(shell_literal "$STATE_HOME")"
  COMMAND_LITERAL="$(shell_literal "$BIN_DIR/symphony-trello")"
  BREW_OPENJDK_BIN_LITERAL="$(shell_literal "$BREW_OPENJDK_BIN")"
  CODEX_NPM_BIN_DIR_LITERAL="$(shell_literal "$CODEX_NPM_PREFIX/bin")"
  BIN_DIR_LITERAL="$(shell_literal "$BIN_DIR")"
  mark_installer_owned "$APP_DIR"
  cat >"$BIN_DIR/symphony-trello" <<EOF
#!/usr/bin/env bash
set -euo pipefail
APP_HOME=$APP_DIR_LITERAL
BIN_DIR=$BIN_DIR_LITERAL
INSTALLED_APP_HOME=$APP_DIR_LITERAL
INSTALLED_CONFIG_DIR=$CONFIG_DIR_LITERAL
INSTALLED_WORKSPACE_ROOT=$WORKSPACE_ROOT_LITERAL
INSTALLED_STATE_HOME=$STATE_HOME_LITERAL
CONFIG_DIR="\${SYMPHONY_TRELLO_CONFIG_DIR:-}"
WORKSPACE_ROOT="\${SYMPHONY_TRELLO_WORKSPACE_ROOT:-}"
STATE_HOME="\${SYMPHONY_TRELLO_STATE_HOME:-}"
if [[ -z "\$CONFIG_DIR" ]]; then CONFIG_DIR=$CONFIG_DIR_LITERAL; fi
if [[ -z "\$WORKSPACE_ROOT" ]]; then WORKSPACE_ROOT=$WORKSPACE_ROOT_LITERAL; fi
if [[ -z "\$STATE_HOME" ]]; then STATE_HOME=$STATE_HOME_LITERAL; fi
BREW_OPENJDK_BIN=$BREW_OPENJDK_BIN_LITERAL
CODEX_NPM_BIN_DIR=$CODEX_NPM_BIN_DIR_LITERAL
if [[ -n "\$BREW_OPENJDK_BIN" && -d "\$BREW_OPENJDK_BIN" ]]; then export PATH="\$BREW_OPENJDK_BIN:\$PATH"; fi
if [[ -d "\$CODEX_NPM_BIN_DIR" ]]; then export PATH="\$CODEX_NPM_BIN_DIR:\$PATH"; fi
export PATH="\$BIN_DIR:\$PATH"
# Card commands run in a sandbox that denies the state home, where even this no-op can fail.
if [[ "\${1:-}" != card ]]; then mkdir -p "\$STATE_HOME"; fi
exec_setup_cli() {
  local classpath="\$APP_HOME/target/quarkus-app/quarkus-run.jar:\$APP_HOME/target/quarkus-app/app/*:\$APP_HOME/target/quarkus-app/lib/main/*:\$APP_HOME/target/quarkus-app/quarkus/*"
  local caller_dir="\$PWD"
  export SYMPHONY_TRELLO_APP_HOME="\$APP_HOME"
  export SYMPHONY_TRELLO_COMMAND=$COMMAND_LITERAL
  export SYMPHONY_TRELLO_CONFIG_DIR="\$CONFIG_DIR"
  export SYMPHONY_TRELLO_WORKSPACE_ROOT="\$WORKSPACE_ROOT"
  export SYMPHONY_TRELLO_STATE_HOME="\$STATE_HOME"
  export SYMPHONY_TRELLO_CALLER_DIR="\$caller_dir"
  export SYMPHONY_TRELLO_DOTENV="\${SYMPHONY_TRELLO_DOTENV:-\$CONFIG_DIR/.env}"
  if ! command -v java >/dev/null 2>&1; then
    echo "Symphony for Trello needs Java 25+ on PATH, but no java command was found." >&2
    echo "Install a Java 25+ JDK or rerun the installer, then try again:" >&2
    echo "  \$BIN_DIR/symphony-trello" >&2
    exit 2
  fi
  exec java --enable-native-access=ALL-UNNAMED -Dsymphony.trello.app.home="\$APP_HOME" -Dsymphony.trello.config.dir="\$CONFIG_DIR" -Dsymphony.trello.installed.app.home="\$INSTALLED_APP_HOME" -Dsymphony.trello.installed.config.dir="\$INSTALLED_CONFIG_DIR" -Dsymphony.trello.installed.workspace.root="\$INSTALLED_WORKSPACE_ROOT" -Dsymphony.trello.installed.state.home="\$INSTALLED_STATE_HOME" -Dsymphony.trello.shell=posix -Dsymphony.trello.command="\$SYMPHONY_TRELLO_COMMAND" -cp "\$classpath" ch.fmartin.symphony.trello.setup.TrelloBoardSetupMain "\$@"
}
exec_setup_cli "\$@"
EOF
  chmod +x "$BIN_DIR/symphony-trello"
fi
print_status OK "  Command installed"
install_codex_skill
write_install_context
apply_telemetry_environment_preference
check_generated_workflows
if [[ "$RESTART_CARD_HELPER" == true ]] && ! launcher_knows_card_helper; then
  RESTART_CARD_HELPER=false
fi
if [[ "$RESTART_CARD_HELPER" == true && "$WORKER_PHASE_PLANNED" == true ]]; then
  # A failed helper must not keep the workers stopped.
  if ! restart_card_helpers; then
    CARD_HELPER_RESTART_FAILED=true
    CARD_HELPER_RECOVERY="card-helper start --all"
    print_status NOTE "  The card helper did not restart. The installer tries again after it started the managed workers."
  fi
elif [[ "$RESTART_CARD_HELPER" == true ]]; then
  restart_card_helpers
fi

offer_path_setup

if [[ "$SETUP_PHASE_PLANNED" == true ]]; then
  begin_phase "$SETUP_PHASE_TITLE" "$SETUP_RECOVERY"
  run_setup_local_with_deferred_completion
  print_status OK "  Setup complete"
  begin_phase "$WORKER_PHASE_TITLE" "$(workers_recovery)"
  start_managed_workers_without_installer_completion
  retry_failed_card_helper_restart
  forget_restart_record
  print_installer_completion
  offer_installer_tutorial
  exit 0
fi
if [[ "$WORKER_PHASE_PLANNED" == true ]]; then
  begin_phase "$WORKER_PHASE_TITLE" "$(workers_recovery)"
  start_managed_workers_without_installer_completion
  retry_failed_card_helper_restart
fi
forget_restart_record
echo
if [[ "$UPDATING_EXISTING_APP" == true ]]; then
  print_heading "Symphony for Trello updated."
else
  print_heading "Symphony for Trello installed."
fi
if [[ "$WORKER_PHASE_PLANNED" == true ]]; then
  echo "Next step: check the managed workers with: $INSTALLED_COMMAND status"
elif [[ "$RESTART_MANAGED_WORKERS" == false && -f "$CONNECTED_BOARDS_PATH" ]]; then
  echo "Next step: start the connected boards with: $INSTALLED_COMMAND start --all"
else
  echo "Next step: connect a Trello board with: $INSTALLED_COMMAND setup-local"
fi
