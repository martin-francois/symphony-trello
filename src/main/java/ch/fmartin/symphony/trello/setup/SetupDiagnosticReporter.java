package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.TextCharacterMatchers.SLASHES;
import static ch.fmartin.symphony.trello.setup.SetupCliOptionNames.STATE_HOME;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.APP_HOME_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.CONFIG_DIR_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.STATE_HOME_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.SYMPHONY_HOME_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.WORKSPACE_ROOT_ENV;
import static ch.fmartin.symphony.trello.setup.SetupReportMarkdown.firstLine;
import static ch.fmartin.symphony.trello.setup.SetupReportMarkdown.line;
import static ch.fmartin.symphony.trello.setup.SetupReportMarkdown.markdownFence;

import ch.fmartin.symphony.trello.SingleLineText;
import ch.fmartin.symphony.trello.TrelloEnvironment;
import ch.fmartin.symphony.trello.config.ConfigException;
import ch.fmartin.symphony.trello.config.ConfigResolver;
import ch.fmartin.symphony.trello.config.EnvironmentReferences;
import ch.fmartin.symphony.trello.config.EnvironmentSources;
import ch.fmartin.symphony.trello.config.LocalEnvironment;
import ch.fmartin.symphony.trello.config.WorkflowServerPortClassification;
import ch.fmartin.symphony.trello.process.ExecutableResolver;
import ch.fmartin.symphony.trello.process.PlatformEnvironment;
import ch.fmartin.symphony.trello.time.ApplicationClock;
import com.google.common.base.Ascii;
import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import com.google.common.collect.Range;
import com.google.common.collect.RangeSet;
import com.google.common.collect.TreeRangeSet;
import com.google.errorprone.annotations.MustBeClosed;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedSet;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import tools.jackson.databind.ObjectMapper;

final class SetupDiagnosticReporter {
    /// Index of the first argument after `card SUBCOMMAND`. No command name is longer than two words.
    private static final int CARD_COMMAND_FIRST_ARGUMENT = 2;
    private static final Pattern COMMAND_NAME = Pattern.compile("[a-z][a-z-]*");
    /// The placeholders that redaction leaves behind. They need no quotes in a reported command.
    private static final Pattern REDACTION_MARKER = Pattern.compile("<(?:redacted|[a-z-]+:[0-9a-f]+)>");
    private static final String APP_HOME = "--app-home";
    private static final DateTimeFormatter FILE_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);
    private static final String HTTP_SCHEME = "http://";
    private static final String HTTPS_SCHEME = "https://";
    private static final String FILE_SCHEME = "file://";
    private static final String SSH_SCHEME = "ssh://";
    private static final String GITHUB_SSH_HOST = "git@github.com";
    private static final int BODY_LIMIT = 4_000;
    private static final int LOG_LINE_LIMIT = 80;
    private static final int LOG_BYTE_LIMIT = 128 * 1024;

    /// More same-second failure reports than this means something is looping; give up instead of
    /// scanning the directory forever. The caller treats the failure as report-write-unavailable.
    private static final int MAX_REPORT_NAME_ATTEMPTS = 100;

    private static final List<String> DIAGNOSTIC_TOOL_COMMANDS =
            List.of("git", "java", "javac", "npm", "node", "codex", "gh", "docker");
    private static final List<String> SETUP_FAILURE_TOOL_COMMANDS = List.of(
            "git", "java", "javac", "mvn", "npm", "node", "codex", "gh", "apt-get", "sudo", "doas", "brew", "winget",
            "dnf", "yum", "pacman", "zypper", "docker");
    private static final Set<String> HASHED_INSTALLER_CONTEXT_KEYS = Set.of("repo_url", "ref", "source_commit");
    /// Installer refs are used as diagnostics redaction terms only when they are distinctive. Common
    /// branch names appear in normal logs and framework thread names, so redacting them would damage
    /// public-safe diagnostics more than it would protect private context.
    private static final Set<String> NON_DISTINCTIVE_INSTALLER_REFS = Set.of("head", "main", "master", "trunk");

    private static final Pattern GIT_COMMIT_ID = Pattern.compile("(?i)[0-9a-f]{7,64}");
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)([\"']?(?:key|token|secret|password|api[_-]?key|api[_-]?token|oauth_consumer_key|oauth_token|authorization|bearer)[\"']?\\s*[:=]\\s*[\"']?)([^\\s,\"'}]+)");
    private static final Pattern QUOTED_SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)([\"']?(?:key|token|secret|password|api[_-]?key|api[_-]?token|oauth_consumer_key|oauth_token|authorization|bearer)[\"']?\\s*[:=]\\s*)([\"'`])");
    private static final Pattern AUTHORIZATION_HEADER = Pattern.compile("(?i)(Authorization\\s*[:=]\\s*)[^\\r\\n]+");
    private static final Pattern BEARER_TOKEN = Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]+");
    private static final Pattern GITHUB_TOKEN =
            Pattern.compile("\\b(?:gh[pousr]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]+)\\b");
    private static final Pattern OPENAI_TOKEN = Pattern.compile("\\bsk-(?:proj-)?[A-Za-z0-9_-]{20,}\\b");
    private static final Pattern TRELLO_TOKEN = Pattern.compile("\\bATTA[A-Za-z0-9_-]{20,}\\b");
    private static final Pattern TRELLO_API_KEY_CONTEXT =
            Pattern.compile("(?i)\\b((?:trello\\s+(?:api\\s+)?key|api[_ -]?key)\\s*[:=]?\\s+)([0-9a-f]{32})\\b");
    private static final Pattern GITHUB_HTTPS_URL = Pattern.compile("(?i)\\bhttps?://github\\.com/[^\\s)>'\"`]+");
    private static final Pattern TRELLO_URL = Pattern.compile("https://trello\\.com/\\S+");
    private static final Pattern TRELLO_CARD_FIELD = Pattern.compile(
            "(?i)([\"']?(?:card[_-]?id|card[_-]?identifier|cardId|cardIdentifier)[\"']?\\s*[:=]\\s*[\"']?)([^\\s,\"'}]+)");
    /// The names of lists and labels in worker log messages and setup errors. The report cannot look
    /// for the names themselves, because only the messages and the workflow file hold them. A name
    /// can contain any character, so the rest of the message is hidden with it where nothing marks its end.
    private static final Pattern LIST_OR_LABEL_NAME_IN_MESSAGE = Pattern.compile(
            "(?<=(?:active|terminal|in-progress|blocked) both use |list selector\\(s\\): )[^\\r\\n]+"
                    + "|(?<=\\.(?:max_concurrent_agents_by_state|priority_labels)\\.)"
                    + "(?:[^\\r\\n]+(?= more than once \\(front matter line \\d)|[^\\r\\n]+(?= \\(front matter line \\d))");
    private static final Pattern YAML_PARSER_CONTINUATION_LINE = Pattern.compile("(?m)^(\\s*\\.\\.\\.\\s+)[^\\r\\n]+$");
    /// Child paths contain spaces and brackets; both private-root sources use the same delimiters.
    /// A quote character between two word characters, as in `O'Neil`, belongs to the name.
    private static final String CHILD_PATH_SUFFIX =
            "(?:[/\\\\][^\\r\\n\"'`<>|]*+(?:(?<=[\\p{L}\\p{N}])[\"'`](?=[\\p{L}\\p{N}])[^\\r\\n\"'`<>|]*+)*+)?";
    private static final Pattern PATH_ASSIGNMENT = Pattern.compile(
            "(?i)(\\b(?:path|file|directory|dir|workspace|config|state|home)=)(?![\"'`]?<path:[0-9a-f]{12}>[\"'`]?(?=$|\\s+(?=[\\p{L}_][\\p{L}\\p{N}_]*=)))([^\\r\\n]+)");
    private static final Pattern QUOTED_ABSOLUTE_PATH =
            Pattern.compile(quotedAbsolutePath('"') + "|" + quotedAbsolutePath('\'') + "|" + quotedAbsolutePath('`'));
    /// Without a matching opening quote, a quote character does not show where a path ends.
    private static final Pattern WINDOWS_PATH = Pattern.compile("(?i)\\b[A-Z]:\\\\[^\\r\\n:<>|]+");
    private static final Pattern UNC_PATH = Pattern.compile("(?<![A-Za-z0-9_.:/\\\\-])\\\\\\\\[^\\r\\n<>|]+");
    private static final Pattern FILE_URL_PATH = Pattern.compile("(?i)(?<![A-Za-z0-9_.:/\\\\-])file://[^\\r\\n<>|]+");
    private static final Pattern PRIVATE_CONTEXT_LOOKUP_TOKEN = Pattern.compile("(?:[0-9a-f]{12}|<path:[0-9a-f]{12}>)");
    private static final Pattern TRELLO_OBJECT_ID = Pattern.compile("\\b[0-9a-f]{24}\\b", Pattern.CASE_INSENSITIVE);
    private static final Splitter LINE_BREAK_SPLITTER = Splitter.onPattern("\\R");
    private static final CharMatcher POSIX_PATH_START = SLASHES;
    private static final CharMatcher URL_AUTHORITY_TERMINATOR =
            CharMatcher.whitespace().or(CharMatcher.anyOf("/?#")).precomputed();
    private static final Pattern LOG_FIELD_BOUNDARY = Pattern.compile("\\s+(?=[\\p{L}_][\\p{L}\\p{N}_]*=)");
    private static final Pattern PODMAN_NOTICE = Pattern.compile(
            "(Emulate Docker CLI using podman\\. Create )((?:/|[A-Za-z]:\\\\)[^\\r\\n]+)( to quiet msg\\.)(?=\\s|$)");
    /// A quote character between two word characters continues the name, so `/srv/Client's` is not the
    /// known root `/srv/Client`.
    private static final String PATH_ROOT_BOUNDARY =
            "(?=$|[/\\\\\\r\\n<>|]|(?<![\\p{L}\\p{N}])[\"'`]|[\"'`](?![\\p{L}\\p{N}])|" + LOG_FIELD_BOUNDARY.pattern()
                    + ")";
    private static final BiConsumer<String, String> IGNORE_PATH_TOKENS = (token, path) -> {};
    private static final CharMatcher TOKEN_TERMINATOR =
            CharMatcher.whitespace().or(CharMatcher.anyOf(")>'\"`")).precomputed();
    private static final CharMatcher ASCII_WORD_CHARACTER = CharMatcher.inRange('a', 'z')
            .or(CharMatcher.inRange('A', 'Z'))
            .or(CharMatcher.inRange('0', '9'))
            .or(CharMatcher.is('_'))
            .precomputed();
    private static final CharMatcher PATH_LIKE_TOKEN_BOUNDARY_BLOCKER =
            ASCII_WORD_CHARACTER.or(CharMatcher.anyOf(".:/-")).precomputed();
    private static final CharMatcher POSIX_PATH_TERMINATOR =
            CharMatcher.anyOf("\r\n:<>|").precomputed();
    private static final Set<String> EXPECTED_SETUP_FAILURE_CODES = Set.of(
            "invalid_card_text",
            "invalid_comment_text",
            "setup_active_state_required",
            "setup_allow_all_paths_without_root",
            "setup_board_not_found",
            "setup_board_selection_required",
            "setup_broad_path_requires_confirmation",
            "setup_card_archive_title_mismatch",
            "setup_card_archived",
            "setup_card_helper_unavailable",
            "setup_card_invalid_reference",
            "setup_card_list_ambiguous",
            "setup_card_list_not_found",
            "setup_card_list_role_ambiguous",
            "setup_card_list_role_unset",
            "setup_card_not_found",
            "setup_card_not_on_board",
            "setup_card_workflow_board_mismatch",
            "setup_card_workflow_not_connected",
            "setup_codex_auth_required",
            "setup_codex_login_failed",
            "setup_connection_conflict",
            "setup_credentials_endpoint_mismatch",
            "setup_credentials_environment_reference",
            "setup_env_path_not_ignored",
            "setup_env_write_failed",
            "setup_env_value_multiline",
            "setup_github_auth_required",
            "setup_github_cli_declined",
            "setup_github_cli_install_failed",
            "setup_github_cli_required",
            "setup_github_import_list_declined",
            "setup_github_upgrade_board_required",
            "setup_github_upgrade_list_declined",
            "setup_github_upgrade_not_found",
            "setup_invalid_arguments",
            "setup_invalid_repository_url",
            "setup_invalid_choice",
            "setup_invalid_http_port_override",
            "setup_invalid_max_agents",
            "setup_invalid_path",
            "setup_invalid_port",
            "setup_invalid_server_port",
            "setup_invalid_workspace_id",
            "setup_logs_missing",
            "setup_managed_port_required",
            "setup_manifest_unavailable",
            "setup_manifest_write_failed",
            "setup_missing_api_key",
            "setup_missing_api_token",
            "setup_missing_board_id",
            "setup_missing_board_name",
            "setup_missing_trello_credentials",
            "setup_mixed_codex_access_update",
            "setup_overlapping_list_roles",
            "setup_prerequisite_missing",
            "setup_repair_board_not_found",
            "setup_repair_board_required",
            "setup_repair_port_http_override",
            "setup_server_port_conflict",
            "setup_server_port_unavailable",
            "setup_trello_board_limit",
            "setup_tutorial_card_missing",
            "setup_workflow_invalid",
            "setup_workflow_not_applied",
            "setup_workflow_board_mismatch",
            "setup_worker_board_already_managed",
            "setup_worker_board_ambiguous",
            "setup_worker_board_not_found",
            "setup_worker_board_required",
            "setup_worker_identity_unavailable",
            "setup_worker_missing_api_key",
            "setup_worker_missing_api_token",
            "setup_worker_missing_trello_credentials",
            "setup_worker_port_in_use",
            "setup_worker_selection_conflict",
            "setup_worker_untracked",
            "setup_worker_workflow_ambiguous",
            "setup_workspace_id_required",
            "setup_workspace_required",
            "setup_workflow_codex_missing",
            "setup_workflow_exists",
            "setup_workflow_frontmatter_missing",
            "setup_workflow_read_failed",
            "setup_workflow_unresolved_environment",
            "setup_workflow_yaml_invalid",
            "trello_auth_failed",
            "trello_api_request",
            "trello_board_closed",
            "trello_comments_disabled",
            "trello_create_list_not_allowed",
            "trello_invalid_request",
            "trello_move_allowlist_required",
            "trello_move_not_allowed",
            "trello_permission_denied",
            "trello_resource_not_found",
            "trello_tools_disabled",
            "trello_write_outcome_unknown",
            "trello_writes_disabled");
    private static final Set<String> REDACTED_COMMAND_VALUE_OPTIONS = Set.of(
            "--key",
            "--token",
            "--name",
            "--board-name",
            "--board",
            "--workspace-id",
            "--repository-url",
            "--active",
            "--terminal",
            "--in-progress",
            "--blocked",
            "--workflow",
            "--workspace-root",
            APP_HOME,
            "--config-dir",
            STATE_HOME,
            "--manifest",
            "--env",
            "--output",
            "--add-path",
            "--agent-workspace",
            "--endpoint",
            "--title",
            "--description",
            "--text",
            "--list",
            "--to",
            "--confirm-title");
    /// The other options of all commands. Their names stay as they are, even when a private value is
    /// part of one, such as a list named `progress` and `--no-in-progress`.
    private static final Set<String> SHOWN_COMMAND_OPTIONS = Set.of(
            "--all",
            "--allow-all-paths",
            "--codex-model",
            "--codex-reasoning-effort",
            CodexReviewerOverrides.MODEL_OPTION,
            CodexReviewerOverrides.REASONING_EFFORT_OPTION,
            "--danger-full-access",
            "--deep",
            "--dry-run",
            "--follow",
            "--force",
            "--from-version",
            "--github",
            "--json",
            "--lookup",
            "--mark-migrated",
            "--max-agents",
            "--no-cleanup",
            "--no-github",
            "--no-in-progress",
            "--no-start",
            "--non-interactive",
            "--offer",
            "--server-port",
            "--show-private-context",
            "--yes");

    private enum WorkflowPathResolution {
        CONFIG_DIR,
        CALLER_DIRECTORY
    }

    private enum DiagnosticsSelectorKind {
        NONE,
        BOARD,
        WORKFLOW
    }

    private enum ManifestStatus {
        INVALID,
        LOADED,
        MISSING,
        NOT_A_FILE,
        UNREADABLE
    }

    private final Map<String, String> environment;
    private final CommandRunner commandRunner;
    private final HttpClient httpClient;
    private final ObjectMapper json;
    private final RecentLogLister recentLogLister;
    private final Clock clock;
    private final ExecutableResolver executables;
    private final SetupFailureFollowUp followUp;
    private List<String> sensitiveValues = List.of();
    private boolean deepDiagnostics;
    private DiagnosticsTokenHasher tokenHasher = DiagnosticsTokenHasher.ephemeral();

    SetupDiagnosticReporter(Map<String, String> environment, CommandRunner commandRunner) {
        this(environment, commandRunner, Files::list);
    }

    SetupDiagnosticReporter(
            Map<String, String> environment, CommandRunner commandRunner, RecentLogLister recentLogLister) {
        this(environment, commandRunner, recentLogLister, ApplicationClock.systemUtc());
    }

    SetupDiagnosticReporter(
            Map<String, String> environment,
            CommandRunner commandRunner,
            RecentLogLister recentLogLister,
            Clock clock) {
        this(environment, commandRunner, recentLogLister, clock, System.getProperty("os.name"));
    }

    SetupDiagnosticReporter(
            Map<String, String> environment,
            CommandRunner commandRunner,
            RecentLogLister recentLogLister,
            Clock clock,
            String osName) {
        this(
                environment,
                commandRunner,
                recentLogLister,
                clock,
                osName,
                SetupFailureFollowUp.forConsole(commandRunner, environment));
    }

    SetupDiagnosticReporter(
            Map<String, String> environment,
            CommandRunner commandRunner,
            RecentLogLister recentLogLister,
            Clock clock,
            String osName,
            SetupFailureFollowUp followUp) {
        this.environment = Map.copyOf(environment);
        this.commandRunner = commandRunner;
        this.httpClient = HttpClient.newBuilder().connectTimeout(PROBE_TIMEOUT).build();
        this.json = ConnectedBoardRepository.jsonMapper();
        this.recentLogLister = recentLogLister;
        this.clock = clock;
        this.executables = new ExecutableResolver(PlatformEnvironment.of(environment, osName));
        this.followUp = followUp;
    }

    @FunctionalInterface
    interface RecentLogLister {
        @MustBeClosed
        Stream<Path> list(Path stateHome) throws IOException;
    }

    static Optional<Path> reportFailure(
            Exception exception,
            String[] args,
            Map<String, String> environment,
            BufferedReader input,
            PrintStream out,
            PrintStream err) {
        return reportFailure(exception, args, environment, input, out, err, workflowPathResolution(List.of(args)));
    }

    static Optional<Path> reportSetupLocalFailure(
            Exception exception, String[] args, BufferedReader input, PrintStream out, PrintStream err) {
        return reportFailure(exception, args, System.getenv(), input, out, err, WorkflowPathResolution.CONFIG_DIR);
    }

    private static Optional<Path> reportFailure(
            Exception exception,
            String[] args,
            Map<String, String> environment,
            BufferedReader input,
            PrintStream out,
            PrintStream err,
            WorkflowPathResolution workflowPathResolution) {
        if (!shouldReport(exception)) {
            return Optional.empty();
        }
        var reporter = new SetupDiagnosticReporter(environment, new ProcessCommandRunner());
        List<String> arguments = List.of(args);
        if (arguments.contains("--dry-run")) {
            return Optional.empty();
        }
        return reporter.reportFailure(
                exception,
                arguments,
                new StreamTerminal(input, out, err),
                !isNonInteractive(arguments),
                workflowPathResolution);
    }

    static boolean shouldReport(Exception exception) {
        if (!(exception instanceof TrelloBoardSetupException setupException)) {
            return true;
        }
        return !setupException.code().startsWith("setup_ambiguous_")
                && !setupException.code().startsWith("setup_unknown_")
                && !EXPECTED_SETUP_FAILURE_CODES.contains(setupException.code());
    }

    static Optional<String> userActionHint(Exception exception) {
        return userActionHint(exception, Optional.empty());
    }

    static Optional<String> userActionHint(Exception exception, Optional<Path> dotenvPath) {
        if (!(exception instanceof TrelloBoardSetupException setupException)) {
            return Optional.empty();
        }
        return switch (setupException.code()) {
            case "setup_missing_api_key", "setup_missing_api_token", "setup_missing_trello_credentials" ->
                Optional.of(trelloCredentialHint(
                        setupException.dotenvPath().or(() -> dotenvPath).orElseGet(LocalEnvironment::defaultDotenv)));
            case "setup_worker_missing_api_key",
                    "setup_worker_missing_api_token",
                    "setup_worker_missing_trello_credentials" ->
                Optional.of(workerCredentialHint(
                        setupException,
                        setupException.dotenvPath().or(() -> dotenvPath).orElseGet(LocalEnvironment::defaultDotenv)));
            case "setup_env_write_failed" -> Optional.of("Choose a writable .env or .env.NAME file, then rerun setup.");
            case "setup_manifest_unavailable", "setup_manifest_write_failed" ->
                Optional.of("Check that the workflow directory is writable and "
                        + ConnectedBoardManifest.FILE_NAME
                        + " is valid JSON.");
            case "setup_prerequisite_missing" ->
                Optional.of("Install the missing prerequisites shown above, then rerun setup.");
            case "setup_github_cli_required", "setup_github_cli_install_failed" ->
                Optional.of("Install the GitHub CLI `gh`, then rerun setup or disable GitHub integration.");
            case "setup_github_auth_required" ->
                Optional.of("Run `gh auth login`, then rerun setup or disable GitHub integration.");
            case "trello_auth_failed" ->
                Optional.of(trelloAuthFailureHint(
                        setupException,
                        setupException.dotenvPath().or(() -> dotenvPath).orElseGet(LocalEnvironment::defaultDotenv)));
            case "trello_api_request" ->
                Optional.of(
                        "Check the Trello API endpoint URL and network connection, or remove the custom --endpoint value, then rerun the command.");
            case "trello_write_outcome_unknown" ->
                Optional.of(
                        "Check Trello for any board or list that may already have been created before rerunning setup.");
            case CardHelperProtocol.START_FAILED_CODE ->
                Optional.of(
                        "Fix the problem above, then run symphony-trello card-helper start from a trusted terminal, with the same --config-dir and --state-home options if you passed any. The workers need no restart.");
            case "setup_trello_board_limit" ->
                Optional.of(
                        "Archive or delete unused Trello boards, choose a different Trello Workspace with --workspace-id, or connect an existing board with import-board.");
            case "setup_workspace_id_required" ->
                Optional.of(
                        "Re-run with --workspace-id, or use setup-local to choose a Trello Workspace interactively.");
            case "setup_worker_workflow_ambiguous" ->
                Optional.of("Remove duplicate rows for the same workflow from "
                        + ConnectedBoardManifest.FILE_NAME
                        + " in the active Symphony config directory, then rerun the command.");
            default -> Optional.empty();
        };
    }

    private static String trelloCredentialHint(Path dotenvPath) {
        return "Provide Trello credentials with --key and --token, set " + TrelloEnvironment.API_KEY + " and "
                + TrelloEnvironment.API_TOKEN + ", or add them to this .env credential file:\n  "
                + displayPath(dotenvPath);
    }

    private static String workerCredentialHint(TrelloBoardSetupException exception, Path dotenvPath) {
        List<String> assignments = workerCredentialAssignments(exception);
        String intro = assignments.size() == 1
                ? "Set this Trello credential variable in your shell or in this .env credential file:"
                : "Set these Trello credential variables in your shell or in this .env credential file:";
        return intro + "\n" + String.join("\n", assignments) + "\nFile:\n  " + displayPath(dotenvPath);
    }

    private static List<String> workerCredentialAssignments(TrelloBoardSetupException exception) {
        String apiKeyName = exception.trelloApiKeyEnvironmentName().orElse(TrelloEnvironment.API_KEY);
        String apiTokenName = exception.trelloApiTokenEnvironmentName().orElse(TrelloEnvironment.API_TOKEN);
        return switch (exception.code()) {
            case "setup_worker_missing_api_key" -> List.of(credentialAssignment(apiKeyName, "your Trello API key"));
            case "setup_worker_missing_api_token" -> List.of(credentialAssignment(apiTokenName, "your Trello token"));
            default ->
                List.of(
                        credentialAssignment(apiKeyName, "your Trello API key"),
                        credentialAssignment(apiTokenName, "your Trello token"));
        };
    }

    private static String credentialAssignment(String name, String placeholder) {
        return "  " + name + "=<" + placeholder + ">";
    }

    private static String trelloAuthFailureHint(TrelloBoardSetupException exception, Path dotenvPath) {
        String apiKeyName = exception.trelloApiKeyEnvironmentName().orElse(TrelloEnvironment.API_KEY);
        String apiTokenName = exception.trelloApiTokenEnvironmentName().orElse(TrelloEnvironment.API_TOKEN);
        return exception
                .trelloApiKeyCredentialSource()
                .flatMap(apiKeySource -> exception
                        .trelloApiTokenCredentialSource()
                        .map(apiTokenSource -> trelloAuthFailureHint(
                                apiKeyName, apiKeySource, apiTokenName, apiTokenSource, dotenvPath)))
                .orElse("Check the Trello API key and token, then rerun the command.");
    }

    private static String trelloAuthFailureHint(
            String apiKeyName,
            TrelloCredentialSource apiKeySource,
            String apiTokenName,
            TrelloCredentialSource apiTokenSource,
            Path dotenvPath) {
        return switch (TrelloCredentialSource.Pair.of(apiKeySource, apiTokenSource)) {
            case SHELL_ENVIRONMENT ->
                "Check " + apiKeyName + " and " + apiTokenName
                        + " from the shell environment. Shell variables take precedence over the .env file passed with --env.";
            case DOTENV_FILE ->
                "Check " + apiKeyName + " and " + apiTokenName + " in this .env credential file:\n  "
                        + displayPath(dotenvPath);
            case MIXED ->
                mixedTrelloAuthFailureHint(apiKeyName, apiKeySource, apiTokenName, apiTokenSource, dotenvPath);
        };
    }

    private static String mixedTrelloAuthFailureHint(
            String apiKeyName,
            TrelloCredentialSource apiKeySource,
            String apiTokenName,
            TrelloCredentialSource apiTokenSource,
            Path dotenvPath) {
        String hint = "Check these Trello credential sources:\n"
                + credentialSourceLine(apiKeyName, "tracker.api_key", apiKeySource, dotenvPath) + "\n"
                + credentialSourceLine(apiTokenName, "tracker.api_token", apiTokenSource, dotenvPath);
        if (apiKeySource == TrelloCredentialSource.SHELL_ENVIRONMENT
                || apiTokenSource == TrelloCredentialSource.SHELL_ENVIRONMENT) {
            hint += " Shell variables take precedence over the .env file passed with --env.";
        }
        return hint;
    }

    private static String credentialSourceLine(
            String name, String workflowField, TrelloCredentialSource source, Path dotenvPath) {
        return switch (source) {
            case DIRECT_INPUT -> "  " + name + ": entered directly with --key, --token, or the setup prompt";
            case SHELL_ENVIRONMENT -> "  " + name + ": shell environment";
            case DOTENV_FILE -> "  " + name + ": .env credential file\n    " + displayPath(dotenvPath);
            case WORKFLOW_CONFIG -> "  " + workflowField + ": workflow configuration";
            case MISSING -> "  " + name + ": missing";
        };
    }

    static String displayPath(Path path) {
        // Hints are local CLI guidance, so show the concrete resolved path instead of a $HOME
        // shorthand the user would have to expand. Diagnostics reports sanitize paths separately.
        return path.toAbsolutePath().normalize().toString();
    }

    Optional<Path> reportFailure(Exception exception, LocalSetupRequest request, Terminal terminal) {
        if (!shouldReport(exception)) {
            return Optional.empty();
        }
        if (request.dryRun()) {
            return Optional.empty();
        }
        Optional<WrittenReport> report = write(exception, request);
        report.ifPresent(written -> {
            announce(written, terminal);
            if (!request.nonInteractive()) {
                followUp.offer(failedSetup(exception, requestArguments(request), written), terminal);
            }
        });
        return report.map(WrittenReport::path);
    }

    private Optional<Path> reportFailure(
            Exception exception,
            List<String> args,
            Terminal terminal,
            boolean offerIssuePrompt,
            WorkflowPathResolution workflowPathResolution) {
        Optional<WrittenReport> report = write(exception, args, workflowPathResolution);
        report.ifPresent(written -> {
            announce(written, terminal);
            if (offerIssuePrompt) {
                followUp.offer(failedSetup(exception, args, written), terminal);
            }
        });
        return report.map(WrittenReport::path);
    }

    private static void announce(WrittenReport report, Terminal terminal) {
        terminal.err().println("Troubleshooting report written: " + report.path());
        terminal.err().println("Review it before sharing. It is intended to omit secrets and private context.");
    }

    private SetupFailureFollowUp.FailedSetup failedSetup(Exception exception, List<String> args, WrittenReport report) {
        SetupFailureFollowUp.CodexCli codexCli = executables
                .find("codex")
                .<SetupFailureFollowUp.CodexCli>map(executable ->
                        new SetupFailureFollowUp.CodexCli.OnPath(arguments -> codexCommand(executable, arguments)))
                .orElseGet(SetupFailureFollowUp.CodexCli.NotOnPath::new);
        return new SetupFailureFollowUp.FailedSetup(
                report.path(), errorCode(exception), commandName(args), report.paths(), codexCli, this::sanitize);
    }

    private static String[] codexCommand(Path executable, String... arguments) {
        List<String> command = new ArrayList<>();
        command.add(executable.toString());
        command.addAll(List.of(arguments));
        return command.toArray(String[]::new);
    }

    /// The root command takes no options with values, so its first non-option argument is the subcommand.
    private static String commandName(List<String> args) {
        return args.stream().filter(arg -> !arg.startsWith("-")).findFirst().orElse("unknown");
    }

    Optional<Path> write(Exception exception, List<String> args) {
        return write(exception, args, workflowPathResolution(args)).map(WrittenReport::path);
    }

    String renderReport(DiagnosticsRequest request, boolean privateContext) throws IOException {
        if (privateContext) {
            DiagnosticsTokenHasher sharedTokenHasher = diagnosticsTokenHasher(request);
            return renderPrivateContext(request, Optional.of(sharedTokenHasher));
        }
        return renderDiagnostics(request);
    }

    String renderDiagnostics(DiagnosticsRequest request) throws IOException {
        return renderDiagnostics(request, Optional.empty());
    }

    private String renderDiagnostics(DiagnosticsRequest request, Optional<DiagnosticsTokenHasher> sharedTokenHasher)
            throws IOException {
        DiagnosticsContext context = diagnosticsContext(request, sharedTokenHasher);
        List<String> args = diagnosticsArguments(request, false);
        sensitiveValues = sensitiveValues(context.manifest(), context.paths(), args);
        deepDiagnostics = request.deep();

        var body = new StringBuilder();
        body.append("# Symphony for Trello Diagnostics\n\n");
        body.append("Review this output before sharing it. It is intended to omit secrets and private context.\n");

        section(body, "Command");
        line(body, "time_utc", now().toString());
        line(body, "command", sanitizeCommand(args));
        line(body, "command_context", commandContext());
        appendSelectionMetadata(body, context);
        line(body, "deep", deepDiagnostics ? "enabled" : "disabled");
        appendDiagnosticsTokenKeyStatus(body);

        section(body, "System");
        appendSystemInfo(body, true);

        section(body, "Installer Context");
        appendInstallerContext(body, context.paths(), context.manifestPath());

        section(body, "Tool Availability");
        appendToolStatus(body, DIAGNOSTIC_TOOL_COMMANDS);

        section(body, "Connected Board Manifest");
        appendManifest(
                body,
                context.selectedManifest(),
                context.manifestSnapshot().status(),
                context.paths().defaultEnvPath());

        section(body, "Workflow Summary");
        appendWorkflows(
                body,
                context.selectedManifest(),
                context.selectedWorkflowPaths(),
                context.paths().defaultEnvPath());
        appendInvalidConnectedBoardWorkflows(
                body, context.selectedManifest(), context.paths().defaultEnvPath());
        SequencedSet<Path> allWorkflowPaths = new LinkedHashSet<>(context.selectedWorkflowPaths());
        allWorkflowPaths.addAll(context.unconnectedWorkflowPaths());
        appendInvalidWorkflowFiles(
                body,
                context.selectedManifest(),
                allWorkflowPaths,
                context.paths().defaultEnvPath());

        if (!context.unconnectedWorkflowPaths().isEmpty()) {
            section(body, "Unconnected Workflow Files");
            line(
                    body,
                    "unconnected_workflow_file_count",
                    context.unconnectedWorkflowPaths().size());
            body.append("These workflow files are not in the connected-board manifest. Their ports are not\n");
            body.append("probed and they are not current local context for connected Trello boards.\n\n");
            appendWorkflows(
                    body,
                    context.selectedManifest(),
                    context.unconnectedWorkflowPaths(),
                    context.paths().defaultEnvPath());
        }

        section(body, "Local Health Probes");
        appendHealthProbes(
                body,
                context.selectedManifest(),
                context.selectedWorkflowPaths(),
                context.paths().defaultEnvPath());

        section(body, "Recent Logs");
        appendRecentLogs(
                body,
                context.paths().stateHome(),
                context.selected() ? Optional.of(context.selectedWorkflowPaths()) : Optional.empty());

        return body.toString();
    }

    String renderPrivateContext(DiagnosticsRequest request) throws IOException {
        return renderPrivateContext(request, Optional.empty());
    }

    private String renderPrivateContext(DiagnosticsRequest request, Optional<DiagnosticsTokenHasher> sharedTokenHasher)
            throws IOException {
        DiagnosticsContext context = diagnosticsContext(request, sharedTokenHasher);
        // Tool path mappings sanitize the version lines the way the public report does, but private
        // context never runs auth probes.
        sensitiveValues = sensitiveValues(context.manifest(), context.paths(), diagnosticsArguments(request, false));
        deepDiagnostics = false;

        var body = new StringBuilder();
        body.append("# Symphony for Trello Private Context\n\n");
        body.append("Private diagnostics context. Do not paste this output into public issues.\n");
        body.append("It may include Trello board names, board ids, board URLs, and local paths.\n");
        body.append("It does not include credential values or worker log contents.\n");

        section(body, "Command");
        line(body, "time_utc", now().toString());
        line(body, "command", privateCommand(diagnosticsArguments(request, true)));
        line(body, "command_context", commandContext());
        appendSelectionMetadata(body, context);
        appendDiagnosticsTokenKeyStatus(body);
        request.lookup()
                .ifPresentOrElse(
                        lookup -> {
                            section(body, "Lookup");
                            appendPrivateContextLookup(body, context, lookup);
                        },
                        () -> {
                            section(body, "Local Paths");
                            appendLocalPathIdentifiers(body, context.paths(), context.manifestPath());

                            section(body, "Connected Board Identifiers");
                            appendLocalManifestIdentifiers(
                                    body,
                                    context.selectedManifest(),
                                    context.manifestSnapshot().status(),
                                    context.paths().defaultEnvPath());

                            section(body, "Workflow Identifiers");
                            appendLocalWorkflowIdentifiers(body, context.privateContextWorkflowPaths());
                            appendLocalSecretFileIdentifiers(body, context);

                            section(body, "Log Identifiers");
                            appendLocalLogIdentifiers(
                                    body,
                                    context.paths().stateHome(),
                                    context.selectedWorkflowPaths(),
                                    context.selected());

                            section(body, "Process State Identifiers");
                            appendLocalProcessStateIdentifiers(
                                    body,
                                    context.paths().stateHome(),
                                    context.selectedWorkflowPaths(),
                                    context.selected());

                            section(body, "Tool Path Identifiers");
                            List<PrivateContextMapping> toolMappings = new ArrayList<>();
                            addToolMappings(toolMappings);
                            appendPrivateContextMappings(body, toolMappings);
                        });

        return body.toString();
    }

    private void appendPrivateContextLookup(StringBuilder body, DiagnosticsContext context, String rawLookup) {
        String lookup = withoutMarkdownEscape(rawLookup.strip());
        line(body, "lookup_token", lookup);
        if (!PRIVATE_CONTEXT_LOOKUP_TOKEN.matcher(lookup).matches()) {
            line(body, "lookup_status", "invalid_token");
            body.append("Lookup accepts public diagnostics tokens such as `<path:abc123def456>` or `abc123def456`.\n");
            return;
        }

        List<PrivateContextMapping> matches = privateContextMappings(context).stream()
                .filter(mapping -> mapping.token().equals(lookup))
                .toList();
        if (matches.isEmpty()) {
            line(body, "lookup_status", "not_found");
            body.append("No private-context mapping matched this token in the current diagnostics context.\n");
            body.append("The path may have been moved or deleted since the report, or the token came from a different"
                    + " selector. Run full `diagnostics --show-private-context` to see the current mappings.\n");
            return;
        }

        long distinctValues =
                matches.stream().map(PrivateContextMapping::value).distinct().count();
        line(body, "lookup_status", distinctValues == 1 ? "found" : "ambiguous");
        line(body, "lookup_match_count", matches.size());
        if (distinctValues > 1) {
            body.append(
                    "Multiple private-context values matched this token. Review the rows below instead of choosing silently.\n");
        }
        appendPrivateContextMappings(body, matches);
    }

    /// The Markdown report writes a path token as `\<path:...>`, so a token copied from the raw report
    /// text carries the escape that the rendered report hides.
    private static String withoutMarkdownEscape(String lookup) {
        return lookup.startsWith("\\<") ? lookup.substring(1) : lookup;
    }

    private static void appendPrivateContextMappings(StringBuilder body, List<PrivateContextMapping> mappings) {
        MarkdownTable table = MarkdownTable.leftAligned(List.of("category", "name", "token", "value"));
        mappings.forEach(mapping -> table.row(mapping.category(), mapping.name(), mapping.token(), mapping.value()));
        table.appendTo(body);
    }

    private List<PrivateContextMapping> privateContextMappings(DiagnosticsContext context) {
        List<PrivateContextMapping> mappings = new ArrayList<>();
        addSystemMappings(mappings);
        addLocalPathMappings(mappings, context.paths(), context.manifestPath());
        addInstallerContextMappings(mappings, context.paths());
        addManifestMappings(
                mappings,
                context.selectedManifest(),
                context.manifestSnapshot().status(),
                context.paths().defaultEnvPath());
        addWorkflowMappings(mappings, context.privateContextWorkflowPaths());
        addSecretFileMappings(mappings, context);
        addLogMappings(mappings, context.paths().stateHome(), context.selectedWorkflowPaths(), context.selected());
        addProcessStateMappings(
                mappings, context.paths().stateHome(), context.selectedWorkflowPaths(), context.selected());
        addToolMappings(mappings);
        return mappings;
    }

    private void addSystemMappings(List<PrivateContextMapping> mappings) {
        Optional.ofNullable(environment.getOrDefault("SHELL", environment.get("ComSpec")))
                .filter(value -> !value.isBlank())
                .filter(SetupDiagnosticReporter::looksLikeAbsolutePath)
                .ifPresent(value -> addMapping(mappings, "system", "shell", pathToken(value), value));
    }

    private void addLocalPathMappings(List<PrivateContextMapping> mappings, LocalWorkerPaths paths, Path manifestPath) {
        addMapping(mappings, "local_path", "app_home", pathToken(paths.appHome().toString()), paths.appHome());
        addMapping(
                mappings,
                "local_path",
                "config_dir",
                pathToken(paths.configDir().toString()),
                paths.configDir());
        addMapping(
                mappings,
                "local_path",
                "workspace_root",
                pathToken(paths.workspaceRoot().toString()),
                paths.workspaceRoot());
        addMapping(
                mappings,
                "local_path",
                "state_home",
                pathToken(paths.stateHome().toString()),
                paths.stateHome());
        addMapping(mappings, "local_path", "manifest", pathToken(manifestPath.toString()), manifestPath);
        Path dotenv = Path.of(environment.getOrDefault(
                "SYMPHONY_TRELLO_DOTENV", paths.defaultEnvPath().toString()));
        addMapping(mappings, "local_path", "dotenv", pathToken(dotenv.toString()), dotenv);
        Optional.ofNullable(environment.get("SYMPHONY_TRELLO_CALLER_DIR"))
                .filter(value -> !value.isBlank())
                .ifPresent(value -> addMapping(mappings, "local_path", "caller_dir", pathToken(value), value));
        Optional.ofNullable(environment.get(LocalSetup.COMMAND_ENV))
                .filter(value -> !value.isBlank())
                .ifPresent(value -> addMapping(mappings, "local_path", "command", pathToken(value), value));
    }

    private void addInstallerContextMappings(List<PrivateContextMapping> mappings, LocalWorkerPaths paths) {
        Optional.ofNullable(environment.get("SYMPHONY_TRELLO_WRAPPER_SHELL"))
                .filter(value -> !value.isBlank())
                .filter(SetupDiagnosticReporter::looksLikeAbsolutePath)
                .ifPresent(
                        value -> addMapping(mappings, "installer_context", "wrapper_shell", pathToken(value), value));

        readInstallContextContent(paths.stateHome().resolve("install-context.properties"))
                .ifPresent(content -> addInstallerContextMappings(mappings, content));
    }

    private void addInstallerContextMappings(List<PrivateContextMapping> mappings, String content) {
        for (String line : LINE_BREAK_SPLITTER.split(content)) {
            installerContextEntry(line)
                    .filter(entry -> looksLikeAbsolutePath(entry.value()))
                    .ifPresent(entry -> addMapping(
                            mappings, "installer_context", entry.key(), pathToken(entry.value()), entry.value()));
        }
    }

    private static Optional<InstallerContextEntry> installerContextEntry(String line) {
        int separator = line.indexOf('=');
        if (separator < 0) {
            return Optional.empty();
        }
        String key = line.substring(0, separator).strip();
        String value = line.substring(separator + 1).strip();
        return key.isBlank() || value.isBlank() ? Optional.empty() : Optional.of(new InstallerContextEntry(key, value));
    }

    private void addManifestMappings(
            List<PrivateContextMapping> mappings,
            ConnectedBoardManifest manifest,
            ManifestStatus status,
            Path defaultEnvPath) {
        if (status != ManifestStatus.LOADED) {
            return;
        }
        for (ConnectedBoard board : manifest.boards()) {
            addMapping(mappings, "connected_board", "board_id", hash(board.boardId()), board.boardId());
            addMapping(mappings, "connected_board", "board_key", hash(board.boardKey()), board.boardKey());
            addMapping(
                    mappings,
                    "connected_board",
                    "workflow_path",
                    pathToken(safePathText(board.workflowPath())),
                    safePathText(board.workflowPath()));
            addMapping(
                    mappings,
                    "connected_board",
                    "env_path",
                    pathToken(safePathText(effectiveEnvPath(board, defaultEnvPath))),
                    safePathText(effectiveEnvPath(board, defaultEnvPath)));
            addMapping(
                    mappings,
                    "connected_board",
                    "workspace_root",
                    pathToken(safePathText(board.workspaceRoot())),
                    safePathText(board.workspaceRoot()));
        }
    }

    private void addWorkflowMappings(List<PrivateContextMapping> mappings, SequencedSet<Path> workflowPaths) {
        var editor = new WorkflowConfigEditor();
        for (Path workflow : workflowPaths) {
            String boardId = editor.boardId(workflow).orElse("");
            addMapping(mappings, "workflow", "workflow_path", pathToken(workflow.toString()), workflow);
            addMapping(mappings, "workflow", "board_id", hash(boardId), boardId);
        }
    }

    private void addSecretFileMappings(List<PrivateContextMapping> mappings, DiagnosticsContext context) {
        for (SecretFileMapping secretFile : secretFileMappings(context)) {
            addMapping(
                    mappings,
                    "secret_file",
                    secretFile.credential(),
                    pathToken(secretFile.path().toString()),
                    secretFile.path());
            addMapping(
                    mappings,
                    "secret_file",
                    "workflow_path",
                    pathToken(secretFile.workflow().toString()),
                    secretFile.workflow());
        }
    }

    private void addLogMappings(
            List<PrivateContextMapping> mappings, Path stateHome, SequencedSet<Path> workflowPaths, boolean selected) {
        Set<Path> rows = new LinkedHashSet<>();
        rows.addAll(expectedLogFiles(stateHome, workflowPaths));
        if (!selected) {
            rows.addAll(existingLogFiles(stateHome));
        }
        for (Path log : rows) {
            addMapping(mappings, "log", "log_path", pathToken(log.toString()), log);
            workflowLogMapping(stateHome, workflowPaths, log)
                    .ifPresent(mapping -> addMapping(
                            mappings,
                            "log",
                            "workflow_path",
                            pathToken(mapping.workflow().toString()),
                            mapping.workflow()));
        }
    }

    private void addProcessStateMappings(
            List<PrivateContextMapping> mappings, Path stateHome, SequencedSet<Path> workflowPaths, boolean selected) {
        Set<Path> rows = new LinkedHashSet<>();
        rows.addAll(expectedPidFiles(stateHome, workflowPaths));
        if (!selected) {
            rows.addAll(existingPidFiles(stateHome));
        }
        for (Path pidFile : rows) {
            addMapping(mappings, "process_state", "pid_file", pathToken(pidFile.toString()), pidFile);
            workflowProcessStateMapping(stateHome, workflowPaths, pidFile)
                    .ifPresent(mapping -> addMapping(
                            mappings,
                            "process_state",
                            "workflow_path",
                            pathToken(mapping.workflow().toString()),
                            mapping.workflow()));
        }
    }

    /// Maps the path tokens in the tool table. Tool output such as a Podman `docker` shim notice can
    /// name any path, so the mapping reruns the version probes and records what sanitizing them
    /// tokenizes instead of listing known paths.
    private void addToolMappings(List<PrivateContextMapping> mappings) {
        for (String tool : DIAGNOSTIC_TOOL_COMMANDS) {
            emittedPathTokens(toolProbe(tool).detail())
                    .forEach(token -> addMapping(mappings, "tool", tool, token.getKey(), token.getValue()));
        }
    }

    private List<Map.Entry<String, String>> emittedPathTokens(String text) {
        List<Map.Entry<String, String>> emitted = new ArrayList<>();
        String sanitized = sanitize(text, (token, path) -> emitted.add(Map.entry(token, redactCredentials(path))));
        return emitted.stream()
                .filter(entry -> sanitized.contains(entry.getKey()))
                .distinct()
                .toList();
    }

    private static void addMapping(
            List<PrivateContextMapping> mappings, String category, String name, String token, Object value) {
        if (token == null
                || token.isBlank()
                || value == null
                || value.toString().isBlank()) {
            return;
        }
        mappings.add(new PrivateContextMapping(category, name, token, value.toString()));
    }

    private DiagnosticsContext diagnosticsContext(
            DiagnosticsRequest request, Optional<DiagnosticsTokenHasher> sharedTokenHasher) throws IOException {
        LocalWorkerPaths paths = LocalWorkerPaths.from(
                request.appHome(), request.configDir(), request.workspaceRoot(), request.stateHome(), environment);
        Path manifestPath = request.manifestPath()
                .map(path -> resolveUserDataPath(path, paths.configDir()))
                .orElseGet(paths::manifestPath);
        ManifestSnapshot manifestSnapshot = manifest(manifestPath);
        ConnectedBoardManifest manifest = manifestSnapshot.manifest();
        DiagnosticsSelection selection = selectDiagnostics(manifest, request.board(), request.workflow());
        tokenHasher = sharedTokenHasher.orElseGet(() -> diagnosticsTokenHasher(request, paths));
        var selectedManifest = new ConnectedBoardManifest(selection.boards());
        boolean selected = selection.kind() != DiagnosticsSelectorKind.NONE;
        // A request without a --board/--workflow selector is a "broad" run: it reports every
        // connected board and also workflow files that are merely present in the config directory.
        // With at least one connected board, those unconnected files render in their own
        // Unconnected Workflow Files section and skip port probes, so stale or disconnected files
        // do not look like current local context. With no connected boards at all, the discovered
        // files stay the primary context because they are everything this setup has.
        boolean separateUnconnectedWorkflows =
                !selected && !selectedManifest.boards().isEmpty();
        boolean unconnectedFilesArePrimaryContext = !selected && !separateUnconnectedWorkflows;
        SequencedSet<Path> selectedWorkflowPaths = reportWorkflowPaths(
                selectedManifest, selection.workflow(), paths.configDir(), unconnectedFilesArePrimaryContext);
        SequencedSet<Path> unconnectedWorkflowPaths = separateUnconnectedWorkflows
                ? workflowsNotIn(
                        reportWorkflowPaths(selectedManifest, selection.workflow(), paths.configDir(), true).stream(),
                        selectedWorkflowPaths)
                : new LinkedHashSet<>();
        return new DiagnosticsContext(
                paths,
                manifestPath,
                manifestSnapshot,
                manifest,
                selection,
                selectedManifest,
                selectedWorkflowPaths,
                unconnectedWorkflowPaths,
                selected
                        ? new LinkedHashSet<>()
                        : recordedWorkflowsOutsideReport(paths.stateHome(), selectedWorkflowPaths));
    }

    /// The workflow files that start attempts recorded in the state home and that still exist,
    /// without those the report already covers. A broad run maps them in its private context, so
    /// the lookup hint printed by a failed start of an unconnected workflow resolves as printed.
    /// A state home that cannot be listed contributes nothing, like the pid files it holds.
    private static SequencedSet<Path> recordedWorkflowsOutsideReport(
            Path stateHome, SequencedSet<Path> reportedWorkflowPaths) {
        List<Path> recorded;
        try {
            recorded = new ManagedProcessStore(stateHome).recordedWorkflowPaths();
        } catch (IOException | UncheckedIOException unreadableStateHome) {
            return new LinkedHashSet<>();
        }
        // Private tokens depend on lexical spelling, including symlinks, rather than file identity.
        return recorded.stream()
                .filter(Files::isRegularFile)
                .filter(workflow -> !reportedWorkflowPaths.contains(workflow))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /// Diagnostics de-duplicates paths while preserving encounter order.
    private static SequencedSet<Path> workflowsNotIn(Stream<Path> workflows, SequencedSet<Path> excluded) {
        return workflows
                .filter(workflow -> excluded.stream().noneMatch(other -> PathsEqual.samePath(other, workflow)))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private void appendSelectionMetadata(StringBuilder body, DiagnosticsContext context) {
        line(body, "selector", context.selection().kind().name().toLowerCase(Locale.ROOT));
        line(
                body,
                "selected_manifest_board_count",
                context.selectedManifest().boards().size());
        long readableSelectedWorkflows = context.selectedWorkflowPaths().stream()
                .filter(Files::isRegularFile)
                .count();
        line(body, "selected_workflow_file_count", readableSelectedWorkflows);
        long missingSelectedWorkflows = context.selectedWorkflowPaths().size() - readableSelectedWorkflows;
        if (missingSelectedWorkflows > 0) {
            // A requested workflow selector that is missing or not a regular file must not look
            // like an included workflow file.
            line(body, "selected_workflow_missing_count", missingSelectedWorkflows);
        }
        appendSelectionMatch(body, context.selection());
    }

    private DiagnosticsTokenHasher diagnosticsTokenHasher(DiagnosticsRequest request) {
        LocalWorkerPaths paths = LocalWorkerPaths.from(
                request.appHome(), request.configDir(), request.workspaceRoot(), request.stateHome(), environment);
        return diagnosticsTokenHasher(request, paths);
    }

    private DiagnosticsTokenHasher diagnosticsTokenHasher(DiagnosticsRequest request, LocalWorkerPaths paths) {
        if (shouldPersistDiagnosticsTokenKey(request, paths)) {
            return DiagnosticsTokenHasher.load(paths.configDir());
        }
        return DiagnosticsTokenHasher.loadExisting(paths.configDir());
    }

    private boolean shouldPersistDiagnosticsTokenKey(DiagnosticsRequest request, LocalWorkerPaths paths) {
        if (!Files.isDirectory(paths.configDir())) {
            return false;
        }
        return request.configDir().map(path -> !path.toString().isBlank()).orElse(true);
    }

    private Optional<WrittenReport> write(
            Exception exception, List<String> args, WorkflowPathResolution workflowPathResolution) {
        try {
            LocalWorkerPaths paths = LocalWorkerPaths.from(
                    pathOption(args, APP_HOME),
                    pathOption(args, "--config-dir"),
                    pathOption(args, "--workspace-root"),
                    pathOption(args, STATE_HOME),
                    environment);
            Path manifestPath = pathOption(args, "--manifest")
                    .map(path -> resolveUserDataPath(path, paths.configDir()))
                    .orElseGet(paths::manifestPath);
            return write(exception, args, paths, manifestPath, workflowPathResolution)
                    .map(path -> new WrittenReport(path, paths));
        } catch (RuntimeException | IOException ignored) {
            return Optional.empty();
        }
    }

    private Optional<WrittenReport> write(Exception exception, LocalSetupRequest request) {
        try {
            LocalWorkerPaths paths = LocalWorkerPaths.from(
                    Optional.empty(), request.configDir(), request.workspaceRoot(), request.stateHome(), environment);
            Path manifestPath = request.manifestPath()
                    .map(path -> resolveUserDataPath(path, paths.configDir()))
                    .orElseGet(paths::manifestPath);
            return write(exception, requestArguments(request), paths, manifestPath, WorkflowPathResolution.CONFIG_DIR)
                    .map(path -> new WrittenReport(path, paths));
        } catch (RuntimeException | IOException ignored) {
            return Optional.empty();
        }
    }

    private Optional<Path> write(
            Exception exception,
            List<String> args,
            LocalWorkerPaths paths,
            Path manifestPath,
            WorkflowPathResolution workflowPathResolution)
            throws IOException {
        try {
            Path reportDir = paths.stateHome().resolve("troubleshooting");
            Files.createDirectories(reportDir);
            String content = render(exception, args, paths, manifestPath, workflowPathResolution);
            return Optional.of(writeUniqueReport(reportDir, FILE_TIMESTAMP.format(now()), content));
        } catch (RuntimeException | IOException ignored) {
            return Optional.empty();
        }
    }

    /// Creates the report with CREATE_NEW and a numeric suffix so two failures in the same second
    /// cannot overwrite each other's report.
    private static Path writeUniqueReport(Path reportDir, String timestamp, String content) throws IOException {
        for (int attempt = 1; attempt <= MAX_REPORT_NAME_ATTEMPTS; attempt++) {
            String suffix = attempt == 1 ? "" : "-" + attempt;
            Path report = reportDir.resolve("setup-failure-" + timestamp + suffix + ".md");
            try {
                Files.writeString(report, content, StandardOpenOption.CREATE_NEW);
                return report;
            } catch (FileAlreadyExistsException ignored) {
                // Another report from the same second owns this name; loop to the next suffix.
            }
        }
        throw new IOException("Could not choose a unique troubleshooting report name after " + MAX_REPORT_NAME_ATTEMPTS
                + " attempts in " + reportDir);
    }

    private String render(
            Exception exception,
            List<String> args,
            LocalWorkerPaths paths,
            Path manifestPath,
            WorkflowPathResolution workflowPathResolution)
            throws IOException {
        ManifestSnapshot manifestSnapshot = manifest(manifestPath);
        ConnectedBoardManifest manifest = manifestSnapshot.manifest();
        tokenHasher = DiagnosticsTokenHasher.load(paths.configDir());
        sensitiveValues = sensitiveValues(manifest, paths, args);

        var body = new StringBuilder();
        body.append("# Symphony for Trello Setup Failure\n\n");
        section(body, "Failure");
        line(body, "time_utc", now().toString());
        line(body, "command", sanitizeCommand(args));
        line(body, "command_context", commandContext());
        line(body, "error_code", errorCode(exception));
        line(body, "message", sanitizeExceptionMessage(exception));
        appendDiagnosticsTokenKeyStatus(body);

        section(body, "System");
        appendSystemInfo(body, false);

        section(body, "Installer Context");
        appendInstallerContext(body, paths, manifestPath);

        section(body, "Tool Availability");
        deepDiagnostics = true;
        appendToolStatus(body, SETUP_FAILURE_TOOL_COMMANDS);

        section(body, "Connected Board Manifest");
        appendManifest(body, manifest, manifestSnapshot.status(), paths.defaultEnvPath());

        section(body, "Workflow Summary");
        appendWorkflows(body, manifest, paths, args, workflowPathResolution);
        appendInvalidConnectedBoardWorkflows(body, manifest, paths.defaultEnvPath());
        appendInvalidWorkflowFiles(
                body,
                manifest,
                reportWorkflowPaths(manifest, paths, args, workflowPathResolution, true),
                paths.defaultEnvPath());

        section(body, "Local Health Probes");
        appendHealthProbes(body, manifest, paths, args, workflowPathResolution);

        section(body, "Recent Logs");
        appendRecentLogs(body, paths.stateHome());

        return body.toString();
    }

    private void appendSystemInfo(StringBuilder body, boolean includeProjectVersion) {
        if (includeProjectVersion) {
            line(body, "version", new TrelloBoardSetupMain.ProjectVersion().getVersion()[0]);
        }
        line(body, "os_name", System.getProperty("os.name"));
        line(body, "os_version", System.getProperty("os.version"));
        line(body, "os_distribution", sanitize(osDistribution()));
        line(body, "os_arch", System.getProperty("os.arch"));
        line(body, "java_version", System.getProperty("java.version"));
        line(body, "java_vendor", System.getProperty("java.vendor"));
        line(body, "container", Files.exists(Path.of("/.dockerenv")) || Files.exists(Path.of("/run/.containerenv")));
        line(body, "shell", sanitize(environment.getOrDefault("SHELL", environment.getOrDefault("ComSpec", ""))));
    }

    private String commandContext() {
        return environment.containsKey(LocalSetup.COMMAND_ENV)
                ? "effective command after installer wrapper defaults"
                : "direct command";
    }

    private static String osDistribution() {
        return Stream.of(Path.of("/etc/os-release"), Path.of("/usr/lib/os-release"))
                .map(SetupDiagnosticReporter::readOsRelease)
                .flatMap(Optional::stream)
                .findFirst()
                .orElse("");
    }

    private static Optional<String> readOsRelease(Path path) {
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        try {
            List<String> lines = Files.readAllLines(path);
            return osReleaseValue(lines, "PRETTY_NAME").or(() -> osReleaseNameAndVersion(lines));
        } catch (IOException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<String> osReleaseNameAndVersion(List<String> lines) {
        return osReleaseValue(lines, "NAME")
                .map(name -> osReleaseValue(lines, "VERSION")
                        .map(version -> name + " " + version)
                        .orElse(name));
    }

    private static Optional<String> osReleaseValue(List<String> lines, String key) {
        String prefix = key + "=";
        return lines.stream()
                .filter(line -> line.startsWith(prefix))
                .map(line -> unquoteOsReleaseValue(line.substring(prefix.length())))
                .filter(value -> !value.isBlank())
                .findAny();
    }

    private static String unquoteOsReleaseValue(String value) {
        String stripped = value.strip();
        if (stripped.length() < 2) {
            return stripped;
        }
        char first = stripped.charAt(0);
        char last = stripped.charAt(stripped.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return stripped.substring(1, stripped.length() - 1);
        }
        return stripped;
    }

    private void appendInstallerContext(StringBuilder body, LocalWorkerPaths paths, Path manifestPath) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("app_home", paths.appHome().toString());
        values.put("config_dir", paths.configDir().toString());
        values.put("workspace_root", paths.workspaceRoot().toString());
        values.put("state_home", paths.stateHome().toString());
        values.put("manifest", manifestPath.toString());
        values.put(
                "dotenv",
                environment.getOrDefault(
                        "SYMPHONY_TRELLO_DOTENV", paths.defaultEnvPath().toString()));
        values.put("caller_dir", environment.getOrDefault("SYMPHONY_TRELLO_CALLER_DIR", ""));
        values.put("repo_url", environment.getOrDefault("SYMPHONY_TRELLO_REPO_URL", ""));
        values.put("ref", environment.getOrDefault("SYMPHONY_TRELLO_REF", ""));
        values.put("command", environment.getOrDefault(LocalSetup.COMMAND_ENV, ""));
        values.put("wrapper_shell", environment.getOrDefault("SYMPHONY_TRELLO_WRAPPER_SHELL", ""));
        values.forEach((key, value) -> line(body, key, sanitizeInstallerContextValue(key, value)));
        Path context = paths.stateHome().resolve("install-context.properties");
        readInstallContextContent(context).ifPresent(content -> {
            body.append("\n```text\n");
            body.append(sanitizeInstallerContextBlock(truncate(content, BODY_LIMIT)));
            body.append("\n```\n");
        });
    }

    private void appendLocalPathIdentifiers(StringBuilder body, LocalWorkerPaths paths, Path manifestPath) {
        MarkdownTable table = MarkdownTable.leftAligned(List.of("name", "token", "value"));
        table.row("app_home", pathToken(paths.appHome().toString()), paths.appHome());
        table.row("config_dir", pathToken(paths.configDir().toString()), paths.configDir());
        table.row("workspace_root", pathToken(paths.workspaceRoot().toString()), paths.workspaceRoot());
        table.row("state_home", pathToken(paths.stateHome().toString()), paths.stateHome());
        table.row("manifest", pathToken(manifestPath.toString()), manifestPath);
        Path dotenv = Path.of(environment.getOrDefault(
                "SYMPHONY_TRELLO_DOTENV", paths.defaultEnvPath().toString()));
        table.row("dotenv", pathToken(dotenv.toString()), dotenv);
        Optional.ofNullable(environment.get("SYMPHONY_TRELLO_CALLER_DIR"))
                .filter(value -> !value.isBlank())
                .ifPresent(value -> table.row("caller_dir", pathToken(value), value));
        Optional.ofNullable(environment.get(LocalSetup.COMMAND_ENV))
                .filter(value -> !value.isBlank())
                .ifPresent(value -> table.row("command", pathToken(value), value));
        table.appendTo(body);
    }

    private void appendToolStatus(StringBuilder body, List<String> tools) {
        MarkdownTable table = MarkdownTable.leftAligned(List.of("tool", "status", "detail"));
        for (String tool : tools) {
            ToolProbe probe = toolProbe(tool);
            table.row(tool, probe.status(), sanitize(probe.detail()) + probe.authStatus());
        }
        table.appendTo(body);
    }

    private ToolProbe toolProbe(String tool) {
        return executables
                .find(tool)
                .map(executable -> toolProbe(tool, executable.toString()))
                .orElseGet(() -> new ToolProbe("missing", ""));
    }

    private ToolProbe toolProbe(String tool, String executable) {
        CommandResult version = commandRunner.run(executable, toolVersionArgument(tool));
        if (version.launchFailed()) {
            return new ToolProbe("unlaunchable", "could not launch");
        }
        if (!version.success()) {
            return new ToolProbe("available", "version unavailable");
        }
        // The auth status stays out of the sanitized version line so a path token in that line is the
        // same with and without --deep, and the private-context lookup can resolve it.
        String authStatus = switch (tool) {
            case "codex" -> authStatus(executable, "login");
            case "gh" -> authStatus(executable, "auth");
            default -> "";
        };
        return new ToolProbe("available", firstLine(version.output()), authStatus);
    }

    private static String toolVersionArgument(String tool) {
        return switch (tool) {
            case "java", "javac" -> "-version";
            default -> "--version";
        };
    }

    /// Renders `; <subcommand>=...` from `<tool> <subcommand> status`, such as `codex login status`.
    private String authStatus(String executable, String subcommand) {
        if (!deepDiagnostics) {
            return "; " + subcommand + "=not-probed";
        }
        CommandResult auth = commandRunner.run(executable, subcommand, "status");
        return "; " + subcommand + "=" + (auth.success() ? "ok" : "not-ok");
    }

    private ManifestSnapshot manifest(Path manifestPath) {
        if (Files.exists(manifestPath) && !Files.isRegularFile(manifestPath)) {
            return new ManifestSnapshot(new ConnectedBoardManifest(List.of()), ManifestStatus.NOT_A_FILE);
        }
        if (!Files.isRegularFile(manifestPath)) {
            return new ManifestSnapshot(new ConnectedBoardManifest(List.of()), ManifestStatus.MISSING);
        }
        try {
            // loadForCheck instead of load(): a literal null document or a non-array boards field
            // must report as invalid manifest data instead of becoming a null manifest or a clean
            // empty one. Rows that are objects still render as safe partial rows.
            ConnectedBoardRepository.ManifestLoadResult result =
                    new ConnectedBoardRepository(manifestPath, json).loadForCheck();
            if (!result.usableRows()) {
                return new ManifestSnapshot(new ConnectedBoardManifest(List.of()), ManifestStatus.INVALID);
            }
            return new ManifestSnapshot(result.manifest(), ManifestStatus.LOADED);
        } catch (IOException | RuntimeException ignored) {
            return new ManifestSnapshot(new ConnectedBoardManifest(List.of()), ManifestStatus.UNREADABLE);
        }
    }

    private void appendManifest(
            StringBuilder body, ConnectedBoardManifest manifest, ManifestStatus status, Path defaultEnvPath) {
        line(body, "manifest_status", status.name().toLowerCase(Locale.ROOT));
        line(body, "board_count", manifest.boards().size());
        appendManifestStatusNote(body, status);
        body.append('\n');
        MarkdownTable table = MarkdownTable.of(
                List.of(
                        "board_hash",
                        "key_hash",
                        "github",
                        "port",
                        "roots",
                        "danger_full_access",
                        "workspace",
                        "workflow",
                        "env"),
                List.of(
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.RIGHT,
                        MarkdownTable.Alignment.RIGHT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT));
        for (ConnectedBoard board : manifest.boards()) {
            table.row(
                    hash(board.boardId()),
                    hash(board.boardKey()),
                    board.githubEnabled(),
                    board.serverPort(),
                    writableRootsCount(board),
                    board.dangerFullAccess(),
                    sanitize(safePathText(board.workspaceRoot())),
                    sanitize(safePathText(board.workflowPath())),
                    sanitize(safePathText(effectiveEnvPath(board, defaultEnvPath))));
        }
        table.appendTo(body);
    }

    private void appendLocalManifestIdentifiers(
            StringBuilder body, ConnectedBoardManifest manifest, ManifestStatus status, Path defaultEnvPath) {
        line(body, "manifest_status", status.name().toLowerCase(Locale.ROOT));
        line(body, "board_count", manifest.boards().size());
        appendManifestStatusNote(body, status);
        body.append('\n');
        MarkdownTable table = MarkdownTable.of(
                List.of(
                        "board_hash",
                        "key_hash",
                        "board_name",
                        "board_id",
                        "board_key",
                        "trello_url",
                        "port",
                        "workflow_token",
                        "workflow_path",
                        "env_token",
                        "env_path",
                        "workspace_token",
                        "workspace_root",
                        "github",
                        "danger_full_access",
                        "writable_roots"),
                List.of(
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.RIGHT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.RIGHT));
        for (ConnectedBoard board : manifest.boards()) {
            table.row(
                    hash(board.boardId()),
                    hash(board.boardKey()),
                    board.boardName(),
                    board.boardId(),
                    board.boardKey(),
                    board.boardUrl(),
                    board.serverPort(),
                    pathToken(safePathText(board.workflowPath())),
                    safePathText(board.workflowPath()),
                    pathToken(safePathText(effectiveEnvPath(board, defaultEnvPath))),
                    safePathText(effectiveEnvPath(board, defaultEnvPath)),
                    pathToken(safePathText(board.workspaceRoot())),
                    safePathText(board.workspaceRoot()),
                    board.githubEnabled(),
                    board.dangerFullAccess(),
                    writableRootsCount(board));
        }
        table.appendTo(body);
    }

    private static Path effectiveEnvPath(ConnectedBoard board, Path defaultEnvPath) {
        return board.envPath() == null ? defaultEnvPath : board.envPath();
    }

    private static void appendManifestStatusNote(StringBuilder body, ManifestStatus status) {
        switch (status) {
            case LOADED -> {}
            case MISSING ->
                body.append(
                        "No connected-board manifest was found. Local workflow files may still be summarized below.\n");
            case NOT_A_FILE ->
                body.append(
                        "The connected-board manifest path exists but is not a regular file. Local workflow files may still be summarized below.\n");
            case UNREADABLE ->
                body.append(
                        "The connected-board manifest could not be read. Local workflow files may still be summarized below.\n");
            case INVALID ->
                body.append(
                        "The connected-board manifest is not valid connected-board JSON. Local workflow files may still be summarized below.\n");
        }
    }

    private static DiagnosticsSelection selectDiagnostics(
            ConnectedBoardManifest manifest, Optional<String> selectedBoard, Optional<Path> selectedWorkflow) {
        CliInputValidation.rejectBlankBoardSelector(selectedBoard);
        CliInputValidation.rejectBlankWorkflowSelector(selectedWorkflow);
        ConnectedWorkflowResolver.requireSingleSelector(selectedBoard, selectedWorkflow);
        if (selectedBoard.isEmpty() && selectedWorkflow.isEmpty()) {
            return new DiagnosticsSelection(DiagnosticsSelectorKind.NONE, manifest.boards(), Optional.empty());
        }
        ConnectedBoard board =
                ConnectedWorkflowResolver.select(manifest, selectedBoard, selectedWorkflow, "diagnostics");
        return new DiagnosticsSelection(
                selectedWorkflow.isPresent() ? DiagnosticsSelectorKind.WORKFLOW : DiagnosticsSelectorKind.BOARD,
                List.of(board),
                selectedWorkflow.map(ignored -> board.workflowPath()));
    }

    private static void appendSelectionMatch(StringBuilder body, DiagnosticsSelection selection) {
        switch (selection.kind()) {
            case BOARD ->
                line(body, "selected_board_matched", selection.boards().size() == 1);
            case WORKFLOW ->
                line(body, "selected_workflow_in_manifest", selection.boards().size() == 1);
            case NONE -> {}
        }
    }

    private void appendDiagnosticsTokenKeyStatus(StringBuilder body) {
        line(body, "diagnostics_token_key", tokenHasher.persisted() ? "local" : "temporary");
        if (!tokenHasher.persisted()) {
            body.append(
                    "Diagnostics tokens are stable only for this run because the local diagnostics key could not be read or written.\n");
        }
    }

    private void appendWorkflows(
            StringBuilder body,
            ConnectedBoardManifest manifest,
            LocalWorkerPaths paths,
            List<String> args,
            WorkflowPathResolution workflowPathResolution) {
        var editor = new WorkflowConfigEditor();
        SequencedSet<Path> workflowPaths =
                reportWorkflowPaths(manifest, paths, args, workflowPathResolution, !hasBoardOption(args));
        MarkdownTable table = workflowTable();
        for (Path workflow : workflowPaths) {
            appendWorkflowRow(
                    table, editor, workflow, workflowEnvironmentResolver(manifest, workflow, paths.defaultEnvPath()));
        }
        table.appendTo(body);
    }

    private void appendWorkflows(
            StringBuilder body,
            ConnectedBoardManifest manifest,
            SequencedSet<Path> workflowPaths,
            Path defaultEnvPath) {
        var editor = new WorkflowConfigEditor();
        MarkdownTable table = workflowTable();
        for (Path workflow : workflowPaths) {
            appendWorkflowRow(table, editor, workflow, workflowEnvironmentResolver(manifest, workflow, defaultEnvPath));
        }
        table.appendTo(body);
    }

    private static MarkdownTable workflowTable() {
        return MarkdownTable.of(
                List.of("workflow", "board_hash", "port", "max_agents", "active", "terminal", "in_progress", "blocked"),
                List.of(
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.RIGHT,
                        MarkdownTable.Alignment.RIGHT,
                        MarkdownTable.Alignment.RIGHT,
                        MarkdownTable.Alignment.RIGHT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT));
    }

    private void appendWorkflowRow(
            MarkdownTable table,
            WorkflowConfigEditor editor,
            Path workflow,
            Function<String, Optional<String>> environmentResolver) {
        WorkflowListConfiguration lists = editor.listConfiguration(workflow);
        table.row(
                sanitize(workflow.toString()),
                editor.boardId(workflow, environmentResolver).map(this::hash).orElse(""),
                editor.serverPortSetting(workflow, environmentResolver).diagnosticsCell(),
                editor.maxAgentsSetting(workflow).diagnosticsCell(),
                lists.activeStatesDiagnosticsCell(),
                lists.terminalStatesDiagnosticsCell(),
                lists.inProgressState().isPresent(),
                lists.blockedState().isPresent());
    }

    private void appendInvalidWorkflowFiles(
            StringBuilder body,
            ConnectedBoardManifest manifest,
            SequencedSet<Path> workflowPaths,
            Path defaultEnvPath) {
        var editor = new WorkflowConfigEditor();
        List<InvalidWorkflowFile> invalidWorkflows = workflowPaths.stream()
                .map(workflow -> editor.diagnosticsWarning(
                                workflow, workflowEnvironmentResolver(manifest, workflow, defaultEnvPath))
                        .map(warning -> new InvalidWorkflowFile(workflow, warning)))
                .flatMap(Optional::stream)
                .toList();
        if (invalidWorkflows.isEmpty()) {
            return;
        }

        section(body, "Invalid Workflow Files");
        line(body, "invalid_workflow_count", invalidWorkflows.size());
        MarkdownTable table = MarkdownTable.leftAligned(List.of("workflow", "problem"));
        invalidWorkflows.forEach(workflow -> table.row(sanitize(workflow.path().toString()), workflow.warning()));
        table.appendTo(body);
    }

    private void appendInvalidConnectedBoardWorkflows(
            StringBuilder body, ConnectedBoardManifest manifest, Path defaultEnvPath) {
        var editor = new WorkflowConfigEditor();
        List<InvalidConnectedBoardWorkflow> invalidWorkflows = manifest.boards().stream()
                .map(board -> invalidConnectedBoardWorkflow(editor, board, defaultEnvPath))
                .flatMap(Optional::stream)
                .toList();
        if (invalidWorkflows.isEmpty()) {
            return;
        }

        section(body, "Invalid Connected Board Workflows");
        line(body, "invalid_connected_board_workflow_count", invalidWorkflows.size());
        MarkdownTable table = MarkdownTable.leftAligned(List.of("board_hash", "workflow", "problem"));
        invalidWorkflows.forEach(workflow -> table.row(
                hash(workflow.board().boardId()),
                sanitize(safePathText(workflow.board().workflowPath())),
                workflow.problem()));
        table.appendTo(body);
    }

    private Optional<InvalidConnectedBoardWorkflow> invalidConnectedBoardWorkflow(
            WorkflowConfigEditor editor, ConnectedBoard board, Path defaultEnvPath) {
        WorkflowValidation validation = editor.diagnosticsConnectedBoardValidation(
                board, workflowEnvironmentResolver(board.envPath(), defaultEnvPath));
        if (validation.ok()) {
            return Optional.empty();
        }
        String problem = board.workflowPath() != null && Files.isRegularFile(board.workflowPath())
                ? "unusable workflow configuration"
                : "missing workflow file";
        return Optional.of(new InvalidConnectedBoardWorkflow(board, problem));
    }

    private void appendLocalWorkflowIdentifiers(StringBuilder body, SequencedSet<Path> workflowPaths) {
        var editor = new WorkflowConfigEditor();
        MarkdownTable table = MarkdownTable.of(
                List.of(
                        "workflow_token",
                        "workflow_path",
                        "board_hash",
                        "board_id",
                        "port",
                        "max_agents",
                        "active",
                        "terminal",
                        "in_progress",
                        "blocked"),
                List.of(
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.RIGHT,
                        MarkdownTable.Alignment.RIGHT,
                        MarkdownTable.Alignment.RIGHT,
                        MarkdownTable.Alignment.RIGHT,
                        MarkdownTable.Alignment.LEFT,
                        MarkdownTable.Alignment.LEFT));
        for (Path workflow : workflowPaths) {
            WorkflowListConfiguration lists = editor.listConfiguration(workflow);
            String boardId = editor.boardId(workflow).orElse("");
            table.row(
                    pathToken(workflow.toString()),
                    workflow,
                    hash(boardId),
                    boardId,
                    editor.serverPortSetting(workflow).diagnosticsCell(),
                    editor.maxAgentsSetting(workflow).diagnosticsCell(),
                    lists.activeStatesDiagnosticsCell(),
                    lists.terminalStatesDiagnosticsCell(),
                    lists.inProgressState().isPresent(),
                    lists.blockedState().isPresent());
        }
        table.appendTo(body);
    }

    private void appendLocalSecretFileIdentifiers(StringBuilder body, DiagnosticsContext context) {
        SequencedSet<SecretFileMapping> secretFiles = secretFileMappings(context);
        if (secretFiles.isEmpty()) {
            return;
        }
        section(body, "Secret File Identifiers");
        MarkdownTable table = MarkdownTable.leftAligned(
                List.of("workflow_token", "workflow_path", "credential", "secret_file_token", "secret_file"));
        for (SecretFileMapping secretFile : secretFiles) {
            table.row(
                    pathToken(secretFile.workflow().toString()),
                    secretFile.workflow(),
                    secretFile.credential(),
                    pathToken(secretFile.path().toString()),
                    secretFile.path());
        }
        table.appendTo(body);
    }

    private SequencedSet<SecretFileMapping> secretFileMappings(DiagnosticsContext context) {
        ConnectedBoardManifest manifest = context.selectedManifest();
        var editor = new WorkflowConfigEditor();
        SequencedSet<SecretFileMapping> secretFiles = new LinkedHashSet<>();
        Set<String> credentialValues = new HashSet<>();
        // Startup resolves one snapshot of its sources. Reading an env file again for each variable
        // could miss a credential that changed after the values to hide were collected.
        Map<Path, EnvironmentSources> snapshots = new HashMap<>();
        for (Path workflow : context.privateContextWorkflowPaths()) {
            Optional<ConnectedBoard> connected = manifest.selectWorkflow(workflow);
            Path referenceDirectory = secretFileBase(workflow, connected);
            editor.trackerCredentialReferencesOfAnyKind(workflow).ifPresent(credentials -> {
                for (Path envPath : startEnvPaths(workflow, connected, context.paths())) {
                    EnvironmentSources sources = snapshots.computeIfAbsent(
                            envPath,
                            path -> WorkflowEnvironmentResolver.resolver(environment, path)
                                    .snapshot());
                    credentialValues.addAll(credentialValues(credentials, sources));
                    secretFiles.addAll(secretFileMappings(workflow, referenceDirectory, credentials, sources));
                }
            });
        }
        // A path variable can name a credential by mistake; the private context must not print it.
        secretFiles.removeIf(secretFile ->
                credentialValues.stream().anyMatch(secretFile.path().toString()::contains));
        return secretFiles;
    }

    /// Only the managed snapshot of an imported workflow keeps the directory it was imported from. An
    /// import resolves secret files next to the path it was given, which can be a link to the source.
    private static Path secretFileBase(Path workflow, Optional<ConnectedBoard> connected) {
        return connected
                .filter(board -> board.sourceWorkflowPath() != null
                        && board.workflowPath() != null
                        && PathsEqual.samePath(board.workflowPath(), workflow))
                .map(ConnectedBoard::referenceDirectory)
                .orElseGet(() -> workflowDirectory(workflow));
    }

    /// The env files that `start` reads for this workflow: the connected board's one and the one the
    /// last start attempt read, which differs after `start --env`. A token printed by either start
    /// must resolve. A workflow with neither starts with the default env file.
    private static SequencedSet<Path> startEnvPaths(
            Path workflow, Optional<ConnectedBoard> connected, LocalWorkerPaths paths) {
        SequencedSet<Path> envPaths = new LinkedHashSet<>();
        connected.map(board -> effectiveEnvPath(board, paths.defaultEnvPath())).ifPresent(envPaths::add);
        new ManagedProcessStore(paths.stateHome()).recordedEnvPath(workflow).ifPresent(envPaths::add);
        if (envPaths.isEmpty()) {
            envPaths.add(paths.defaultEnvPath());
        }
        return envPaths;
    }

    private static List<SecretFileMapping> secretFileMappings(
            Path workflow,
            Path referenceDirectory,
            WorkflowConfigEditor.TrackerCredentialReferences credentials,
            EnvironmentSources sources) {
        List<SecretFileMapping> secretFiles = new ArrayList<>();
        secretFilePath(referenceDirectory, "tracker.api_key", credentials.apiKey(), sources)
                .map(path -> new SecretFileMapping(workflow, "tracker.api_key", path))
                .ifPresent(secretFiles::add);
        secretFilePath(referenceDirectory, "tracker.api_token", credentials.apiToken(), sources)
                .map(path -> new SecretFileMapping(workflow, "tracker.api_token", path))
                .ifPresent(secretFiles::add);
        return secretFiles;
    }

    /// Every credential the sources hold, also one that a source with higher priority overrides: a
    /// path variable can still hold the overridden value.
    private static List<String> credentialValues(
            WorkflowConfigEditor.TrackerCredentialReferences credentials, EnvironmentSources sources) {
        return Stream.of(
                        sources.everyValue(TrelloEnvironment.API_KEY),
                        sources.everyValue(TrelloEnvironment.API_TOKEN),
                        configuredCredentials(credentials.apiKey(), sources),
                        configuredCredentials(credentials.apiToken(), sources))
                .flatMap(List::stream)
                .toList();
    }

    /// The credential that the workflow holds itself or takes from a variable. A `file:` value only
    /// names a file, which diagnostics never reads.
    private static List<String> configuredCredentials(Optional<String> configured, EnvironmentSources sources) {
        return configured
                .filter(Predicate.not(ConfigResolver::namesSecretFile))
                .map(value -> EnvironmentReferences.referenceName(value)
                        .map(sources::everyValue)
                        .orElseGet(() -> List.of(value.strip())))
                .orElseGet(List::of);
    }

    private static Optional<Path> secretFilePath(
            Path referenceDirectory, String credential, Optional<String> configuredValue, EnvironmentSources sources) {
        try {
            return new ConfigResolver(sources).secretFile(referenceDirectory, credential, configuredValue.orElse(null));
        } catch (ConfigException unresolvable) {
            // Startup rejects the same value, so no file stands behind it.
            return Optional.empty();
        }
    }

    private static Path workflowDirectory(Path workflow) {
        Path absoluteWorkflow = workflow.toAbsolutePath().normalize();
        Path parent = absoluteWorkflow.getParent();
        return parent == null ? absoluteWorkflow : parent;
    }

    private Function<String, Optional<String>> workflowEnvironmentResolver(
            ConnectedBoardManifest manifest, Path workflowPath, Path defaultEnvPath) {
        return manifest.boards().stream()
                .filter(board ->
                        board.workflowPath() != null && PathsEqual.samePath(board.workflowPath(), workflowPath))
                .findAny()
                .map(board -> workflowEnvironmentResolver(board.envPath(), defaultEnvPath))
                .orElseGet(() -> WorkflowEnvironmentResolver.resolver(environment, defaultEnvPath));
    }

    private Function<String, Optional<String>> workflowEnvironmentResolver(Path envPath, Path defaultEnvPath) {
        Path resolvedEnvPath = envPath == null ? defaultEnvPath : envPath;
        return WorkflowEnvironmentResolver.resolver(environment, resolvedEnvPath);
    }

    private void appendHealthProbes(
            StringBuilder body,
            ConnectedBoardManifest manifest,
            LocalWorkerPaths paths,
            List<String> args,
            WorkflowPathResolution workflowPathResolution) {
        var editor = new WorkflowConfigEditor();
        SequencedSet<Integer> ports = probePorts(
                editor,
                manifest,
                reportWorkflowPaths(manifest, paths, args, workflowPathResolution, !hasBoardOption(args)),
                paths.defaultEnvPath());
        if (ports.isEmpty()) {
            body.append("No configured local ports found.\n");
            return;
        }
        for (int port : ports) {
            if (!LocalPort.isValid(port)) {
                body.append("Configured port ")
                        .append(port)
                        .append(" is outside the valid TCP port range; health probes skipped.\n");
                continue;
            }
            appendProbe(body, port, "/api/v1/local-status");
            appendProbe(body, port, "/api/v1/state");
        }
    }

    private void appendHealthProbes(
            StringBuilder body,
            ConnectedBoardManifest manifest,
            SequencedSet<Path> workflowPaths,
            Path defaultEnvPath) {
        var editor = new WorkflowConfigEditor();
        SequencedSet<Integer> ports = probePorts(editor, manifest, workflowPaths, defaultEnvPath);
        if (ports.isEmpty()) {
            body.append("No configured local ports found.\n");
            return;
        }
        for (int port : ports) {
            if (!LocalPort.isValid(port)) {
                body.append("Configured port ")
                        .append(port)
                        .append(" is outside the valid TCP port range; health probes skipped.\n");
                continue;
            }
            appendProbe(body, port, "/api/v1/local-status");
            appendProbe(body, port, "/api/v1/state");
        }
    }

    private static SequencedSet<Path> reportWorkflowPaths(
            ConnectedBoardManifest manifest,
            LocalWorkerPaths paths,
            List<String> args,
            WorkflowPathResolution workflowPathResolution,
            boolean scanConfigDir) {
        return reportWorkflowPaths(
                manifest,
                workflowPathOption(args, paths.configDir(), workflowPathResolution),
                paths.configDir(),
                scanConfigDir);
    }

    private static SequencedSet<Path> reportWorkflowPaths(
            ConnectedBoardManifest manifest, Optional<Path> selectedWorkflow, Path configDir, boolean scanConfigDir) {
        SequencedSet<Path> workflowPaths = new LinkedHashSet<>();
        Set<Path> canonicalIdentities = new HashSet<>();
        addManifestWorkflowPaths(workflowPaths, canonicalIdentities, manifest);
        selectedWorkflow.ifPresent(workflow -> addUniqueWorkflow(workflowPaths, canonicalIdentities, workflow));
        if (scanConfigDir) {
            addUniqueWorkflows(workflowPaths, canonicalIdentities, workflowFilesIfReadable(configDir));
        }
        return workflowPaths;
    }

    private static void addManifestWorkflowPaths(
            SequencedSet<Path> workflowPaths, Set<Path> canonicalIdentities, ConnectedBoardManifest manifest) {
        for (ConnectedBoard board : manifest.boards()) {
            if (board.workflowPath() != null) {
                addUniqueWorkflow(workflowPaths, canonicalIdentities, board.workflowPath());
            }
        }
    }

    private static void addUniqueWorkflows(
            SequencedSet<Path> workflowPaths, Set<Path> canonicalIdentities, List<Path> workflows) {
        for (Path workflow : workflows) {
            addUniqueWorkflow(workflowPaths, canonicalIdentities, workflow);
        }
    }

    /// A symlinked selector and its manifest target are the same workflow, so uniqueness is keyed
    /// on the canonical path: one symlinked workflow must not appear as two selected rows.
    private static void addUniqueWorkflow(
            SequencedSet<Path> workflowPaths, Set<Path> canonicalIdentities, Path workflow) {
        if (canonicalIdentities.add(PathsEqual.canonical(workflow))) {
            workflowPaths.add(workflow);
        }
    }

    private static boolean hasBoardOption(List<String> args) {
        return args.stream().anyMatch(arg -> arg.equals("--board") || arg.startsWith("--board="));
    }

    private static List<Path> workflowFilesIfReadable(Path configDir) {
        try (Stream<Path> files = Files.list(configDir)) {
            return files.filter(path -> PathNames.fileName(path).endsWith(".md"))
                    .filter(SetupDiagnosticReporter::hasWorkflowFileName)
                    .filter(Files::isRegularFile)
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static boolean hasWorkflowFileName(Path path) {
        return PathNames.fileName(path).contains("WORKFLOW");
    }

    private static Optional<Path> workflowPathOption(
            List<String> args, Path configDir, WorkflowPathResolution workflowPathResolution) {
        return pathOption(args, "--workflow")
                .map(path -> resolveWorkflowPathOption(path, configDir, workflowPathResolution));
    }

    private static Optional<Path> pathOption(List<String> args, String option) {
        for (int index = 0; index < args.size(); index++) {
            String arg = args.get(index);
            if (option.equals(arg) && index + 1 < args.size()) {
                return Optional.of(Path.of(args.get(index + 1)));
            }
            if (arg.startsWith(option + "=")) {
                return Optional.of(Path.of(arg.substring(option.length() + 1)));
            }
        }
        return Optional.empty();
    }

    private static Path resolveWorkflowPathOption(
            Path path, Path configDir, WorkflowPathResolution workflowPathResolution) {
        return switch (workflowPathResolution) {
            case CONFIG_DIR -> resolveUserDataPath(path, configDir);
            case CALLER_DIRECTORY -> path.toAbsolutePath().normalize();
        };
    }

    /// One effective port per board: the workflow file's server.port is current, and the manifest
    /// port is only the fallback when the workflow does not declare a readable port. Unioning both
    /// would probe stale historical ports after a workflow path was reused or repaired.
    private SequencedSet<Integer> probePorts(
            WorkflowConfigEditor editor,
            ConnectedBoardManifest manifest,
            SequencedSet<Path> workflowPaths,
            Path defaultEnvPath) {
        SequencedSet<Integer> ports = new LinkedHashSet<>();
        for (ConnectedBoard board : manifest.boards()) {
            boardProbePort(editor, board, defaultEnvPath).ifPresent(ports::add);
        }
        for (Path workflow : workflowPaths) {
            boolean connected = manifest.boards().stream()
                    .anyMatch(board ->
                            board.workflowPath() != null && PathsEqual.samePath(board.workflowPath(), workflow));
            if (connected) {
                continue;
            }
            editor.classifyServerPortForDiagnostics(
                            workflow, workflowEnvironmentResolver(manifest, workflow, defaultEnvPath))
                    .probeOrSkipPort()
                    .ifPresent(ports::add);
        }
        return ports;
    }

    /// The effective workflow declaration wins over the manifest: a declared or env-resolved
    /// out-of-range port renders the safe skip line and a non-numeric port is reported by the
    /// workflow summary, in both cases without probing the stale manifest port. The manifest port
    /// only covers workflows that omit server.port, cannot be read, or reference an environment
    /// value the board environment does not define.
    private Optional<Integer> boardProbePort(WorkflowConfigEditor editor, ConnectedBoard board, Path defaultEnvPath) {
        if (board.workflowPath() == null) {
            return Optional.of(board.serverPort());
        }
        WorkflowServerPortClassification classification = editor.classifyServerPortForDiagnostics(
                board.workflowPath(), workflowEnvironmentResolver(board.envPath(), defaultEnvPath));
        return switch (classification.kind()) {
            case VALID, OUT_OF_RANGE -> classification.port();
            case OMITTED, UNREADABLE -> Optional.of(board.serverPort());
            case INVALID_VALUE -> Optional.empty();
        };
    }

    private void appendProbe(StringBuilder body, int port, String path) {
        body.append("\n### `")
                .append(LocalHealthChecker.localServerUrl(port))
                .append(path)
                .append("`\n\n");
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(LocalHealthChecker.localServerUrl(port) + path))
                    .timeout(PROBE_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            line(body, "status", response.statusCode());
            body.append("\n```json\n");
            body.append(probeBody(path, response.body()));
            body.append("\n```\n");
        } catch (IOException | InterruptedException | IllegalArgumentException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            line(body, "status", "unavailable");
            line(body, "error", sanitize(SetupFailureCauses.summary(e)));
        }
    }

    private void appendRecentLogs(StringBuilder body, Path stateHome) {
        appendRecentLogs(body, stateHome, Optional.empty());
    }

    private void appendRecentLogs(StringBuilder body, Path stateHome, Optional<SequencedSet<Path>> selectedWorkflows) {
        if (!Files.isDirectory(stateHome)) {
            body.append(Files.exists(stateHome) ? "State home is not a directory.\n" : "State directory is missing.\n");
            return;
        }
        Set<Path> selectedLogs = selectedWorkflows
                .map(workflows -> expectedLogFiles(stateHome, workflows))
                .orElseGet(Set::of);
        List<Path> logs;
        try (Stream<Path> files = recentLogLister.list(stateHome)) {
            logs = files.filter(SetupDiagnosticReporter::isRegularLogFile)
                    .filter(path -> {
                        String name = PathNames.fileName(path);
                        return name.endsWith(".log") || name.endsWith(".err");
                    })
                    .filter(SetupDiagnosticReporter::nonEmptyOrUnreadable)
                    .filter(path -> selectedWorkflows.isEmpty()
                            || selectedLogs.contains(path.toAbsolutePath().normalize()))
                    .sorted(Comparator.comparing(this::lastModified).reversed())
                    .limit(6)
                    .toList();
        } catch (IOException e) {
            body.append("Could not list recent worker logs.\n");
            return;
        }
        if (logs.isEmpty()) {
            body.append("No worker logs found.\n");
            return;
        }
        for (Path log : logs) {
            body.append("\n### `")
                    .append(escapeBackticks(sanitize(log.toString())))
                    .append("`\n\n");
            appendFencedCodeBlock(body, "text", sanitize(logTail(log, LOG_LINE_LIMIT)));
        }
    }

    private void appendLocalLogIdentifiers(
            StringBuilder body, Path stateHome, SequencedSet<Path> workflowPaths, boolean selected) {
        if (!Files.isDirectory(stateHome)) {
            body.append(Files.exists(stateHome) ? "State home is not a directory.\n" : "State directory is missing.\n");
            return;
        }
        MarkdownTable table = MarkdownTable.leftAligned(List.of(
                "path_token", "log_path", "workflow_token", "workflow_path", "stream", "exists", "has_content"));
        Set<Path> rows = new LinkedHashSet<>();
        rows.addAll(expectedLogFiles(stateHome, workflowPaths));
        if (!selected) {
            rows.addAll(existingLogFiles(stateHome));
        }
        for (Path log : rows) {
            Optional<WorkflowLogMapping> mapping = workflowLogMapping(stateHome, workflowPaths, log);
            table.row(
                    pathToken(log.toString()),
                    log,
                    mapping.map(value -> pathToken(value.workflow().toString())).orElse(""),
                    mapping.map(WorkflowLogMapping::workflow)
                            .map(Path::toString)
                            .orElse(""),
                    logStream(log),
                    isRegularLogFile(log),
                    logHasContent(log));
        }
        table.appendTo(body);
    }

    private void appendLocalProcessStateIdentifiers(
            StringBuilder body, Path stateHome, SequencedSet<Path> workflowPaths, boolean selected) {
        if (!Files.isDirectory(stateHome)) {
            body.append(Files.exists(stateHome) ? "State home is not a directory.\n" : "State directory is missing.\n");
            return;
        }
        MarkdownTable table = MarkdownTable.leftAligned(
                List.of("path_token", "pid_file", "workflow_token", "workflow_path", "exists"));
        Set<Path> rows = new LinkedHashSet<>();
        rows.addAll(expectedPidFiles(stateHome, workflowPaths));
        if (!selected) {
            rows.addAll(existingPidFiles(stateHome));
        }
        for (Path pidFile : rows) {
            Optional<WorkflowProcessStateMapping> mapping =
                    workflowProcessStateMapping(stateHome, workflowPaths, pidFile);
            table.row(
                    pathToken(pidFile.toString()),
                    pidFile,
                    mapping.map(value -> pathToken(value.workflow().toString())).orElse(""),
                    mapping.map(WorkflowProcessStateMapping::workflow)
                            .map(Path::toString)
                            .orElse(""),
                    Files.isRegularFile(pidFile, LinkOption.NOFOLLOW_LINKS));
        }
        table.appendTo(body);
    }

    private List<Path> existingLogFiles(Path stateHome) {
        try (Stream<Path> files = recentLogLister.list(stateHome)) {
            return files.filter(SetupDiagnosticReporter::isRegularLogFile)
                    .filter(path -> {
                        String name = PathNames.fileName(path);
                        return name.endsWith(".log") || name.endsWith(".err");
                    })
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static List<Path> existingPidFiles(Path stateHome) {
        try {
            return new ManagedProcessStore(stateHome).pidFiles();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static Optional<WorkflowLogMapping> workflowLogMapping(
            Path stateHome, SequencedSet<Path> workflowPaths, Path log) {
        return workflowPaths.stream()
                .map(workflow -> new WorkflowLogMapping(workflow, new ManagedProcessStore(stateHome).files(workflow)))
                .filter(mapping -> sameNormalizedPath(log, mapping.files().stdoutLog())
                        || sameNormalizedPath(log, mapping.files().stderrLog()))
                .findAny();
    }

    private static Optional<WorkflowProcessStateMapping> workflowProcessStateMapping(
            Path stateHome, SequencedSet<Path> workflowPaths, Path pidFile) {
        return workflowPaths.stream()
                .map(workflow ->
                        new WorkflowProcessStateMapping(workflow, new ManagedProcessStore(stateHome).files(workflow)))
                .filter(mapping -> sameNormalizedPath(pidFile, mapping.files().pidFile()))
                .findAny();
    }

    private static boolean sameNormalizedPath(Path first, Path second) {
        return first.toAbsolutePath().normalize().equals(second.toAbsolutePath().normalize());
    }

    private static String logStream(Path log) {
        String name = PathNames.fileName(log);
        if (name.endsWith(".log")) {
            return "stdout";
        }
        if (name.endsWith(".err")) {
            return "stderr";
        }
        return "";
    }

    private static boolean logHasContent(Path log) {
        return isRegularLogFile(log) && nonEmptyOrUnreadable(log);
    }

    private static boolean nonEmptyOrUnreadable(Path path) {
        try (FileChannel channel = openLogFile(path)) {
            return channel.size() > 0;
        } catch (IOException ignored) {
            // Keep unreadable logs visible so logTail can report a sanitized read failure.
            return isRegularLogFile(path);
        }
    }

    private static boolean isRegularLogFile(Path path) {
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static Set<Path> expectedLogFiles(Path stateHome, SequencedSet<Path> workflowPaths) {
        var store = new ManagedProcessStore(stateHome);
        return workflowPaths.stream()
                .flatMap(workflow -> {
                    ManagedProcessStore.ManagedProcessFiles files = store.files(workflow);
                    return Stream.of(files.stdoutLog(), files.stderrLog());
                })
                .map(path -> path.toAbsolutePath().normalize())
                .collect(Collectors.toUnmodifiableSet());
    }

    private static Set<Path> expectedPidFiles(Path stateHome, SequencedSet<Path> workflowPaths) {
        var store = new ManagedProcessStore(stateHome);
        return workflowPaths.stream()
                .map(workflow -> store.files(workflow).pidFile())
                .map(path -> path.toAbsolutePath().normalize())
                .collect(Collectors.toUnmodifiableSet());
    }

    private Instant lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toInstant();
        } catch (IOException ignored) {
            return Instant.EPOCH;
        }
    }

    /// Lists every setup-local option the parsed request carries, under the names the parser accepts,
    /// so the arguments parse back to the same request. The report redacts private values afterwards.
    /// `--endpoint` is left out when it is the default, and derived request state, such as
    /// `forceNewSetup`, has no option. `SetupDiagnosticReporterTest` takes the options from the
    /// parser and fails when one is missing here; see
    /// docs/adr/0174-check-reported-setup-options-against-the-parser.md.
    static List<String> requestArguments(LocalSetupRequest request) {
        List<String> args = new ArrayList<>();
        args.add("setup-local");
        switch (request.action()) {
            case CHECK -> args.add("check");
            case REPAIR_PORT -> args.add("repair-port");
            case CONFIGURE_GITHUB -> args.add("configure-github");
            case SETUP -> {}
        }
        addFlag(args, request.dryRun(), "--dry-run");
        addFlag(args, request.nonInteractive(), "--non-interactive");
        addFlag(args, request.force(), "--force");
        request.githubMode().ifPresent(enabled -> args.add(enabled ? "--github" : "--no-github"));
        addOption(args, "--key", request.apiKey());
        addOption(args, "--token", request.apiToken());
        addOption(args, "--board-name", request.boardName());
        addOption(args, "--board", request.existingBoardId());
        addOption(args, "--workspace-id", request.workspaceId());
        addOption(args, "--repository-url", request.repositoryUrl());
        addOptions(args, "--active", request.activeStates());
        addOptions(args, "--terminal", request.terminalStates());
        addOption(args, "--in-progress", request.inProgressState());
        addFlag(args, request.inProgressState() == null && !request.detectInProgressState(), "--no-in-progress");
        addOption(args, "--blocked", request.blockedState());
        request.workflowPath().ifPresent(path -> addOption(args, "--workflow", path.toString()));
        request.workspaceRoot().ifPresent(path -> addOption(args, "--workspace-root", path.toString()));
        request.configDir().ifPresent(path -> addOption(args, "--config-dir", path.toString()));
        request.stateHome().ifPresent(path -> addOption(args, STATE_HOME, path.toString()));
        request.manifestPath().ifPresent(path -> addOption(args, "--manifest", path.toString()));
        request.serverPort().ifPresent(port -> addOption(args, "--server-port", String.valueOf(port)));
        if (request.maxAgentsExplicit()) {
            addOption(args, "--max-agents", String.valueOf(request.maxAgents()));
        }
        addOption(args, "--codex-model", request.codexModel());
        addOption(args, "--codex-reasoning-effort", request.codexReasoningEffort());
        addOption(
                args,
                CodexReviewerOverrides.MODEL_OPTION,
                request.codexReviewer().model());
        addOption(
                args,
                CodexReviewerOverrides.REASONING_EFFORT_OPTION,
                request.codexReviewer().reasoningEffort());
        request.envPath().ifPresent(path -> addOption(args, "--env", path.toString()));
        request.additionalWritableRoots().forEach(path -> addOption(args, "--add-path", path.toString()));
        addFlag(args, request.allowAllPaths(), "--allow-all-paths");
        addFlag(args, request.dangerFullAccess(), "--danger-full-access");
        addFlag(args, request.noStart(), "--no-start");
        if (!TrelloBoardSetup.DEFAULT_ENDPOINT.equals(request.endpoint())) {
            addOption(args, "--endpoint", request.endpoint().toString());
        }
        return args;
    }

    private static List<String> diagnosticsArguments(DiagnosticsRequest request, boolean privateContext) {
        List<String> args = new ArrayList<>();
        args.add("diagnostics");
        addFlag(args, privateContext, "--show-private-context");
        addOption(args, "--board", request.board());
        request.output().ifPresent(path -> addOption(args, "--output", path.toString()));
        addOption(args, "--lookup", request.lookup());
        request.appHome().ifPresent(path -> addOption(args, APP_HOME, path.toString()));
        request.configDir().ifPresent(path -> addOption(args, "--config-dir", path.toString()));
        request.manifestPath().ifPresent(path -> addOption(args, "--manifest", path.toString()));
        request.workspaceRoot().ifPresent(path -> addOption(args, "--workspace-root", path.toString()));
        request.stateHome().ifPresent(path -> addOption(args, STATE_HOME, path.toString()));
        request.workflow().ifPresent(path -> addOption(args, "--workflow", path.toString()));
        addFlag(args, request.json(), "--json");
        addFlag(args, request.deep(), "--deep");
        return args;
    }

    private static void addFlag(List<String> args, boolean enabled, String flag) {
        if (enabled) {
            args.add(flag);
        }
    }

    private static void addOption(List<String> args, String option, Optional<String> value) {
        value.ifPresent(actual -> addOption(args, option, actual));
    }

    /// A value that starts with a dash is attached, because the parser rejects a separate value that
    /// is also the name of an option.
    private static void addOption(List<String> args, String option, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (value.startsWith("-")) {
            args.add(option + "=" + value);
        } else {
            args.add(option);
            args.add(value);
        }
    }

    private static void addOptions(List<String> args, String option, List<String> values) {
        values.forEach(value -> addOption(args, option, value));
    }

    private String sanitize(String value) {
        return sanitize(value, IGNORE_PATH_TOKENS);
    }

    /// Sanitizes like [#sanitize(String)] and passes each emitted path token with its path to
    /// `pathTokens`, so the private-context lookup can map tokens from free-form text.
    private String sanitize(String value, BiConsumer<String, String> pathTokens) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String sanitized = LIST_OR_LABEL_NAME_IN_MESSAGE.matcher(value).replaceAll("<redacted>");
        sanitized = redactQuotedCredentials(sanitized);
        // Backslashes and quotes in a name look like the start or end of a path to the rules below.
        sanitized = redactNames(sanitized, pathTokens);
        sanitized = PODMAN_NOTICE
                .matcher(sanitized)
                .replaceAll(match -> match.group(1) + pathToken(match.group(2), pathTokens) + match.group(3));
        // Capture the whole path before known-root matching can replace only a part of it.
        sanitized = QUOTED_ABSOLUTE_PATH.matcher(sanitized).replaceAll(match -> quotedPathToken(match, pathTokens));
        sanitized = UNC_PATH.matcher(sanitized).replaceAll(match -> pathToken(match.group(), pathTokens));
        sanitized = FILE_URL_PATH.matcher(sanitized).replaceAll(match -> pathToken(match.group(), pathTokens));
        sanitized = redactSensitivePaths(sanitized, pathTokens);
        for (String sensitivePath : sensitiveValues) {
            if (looksLikeAbsolutePath(sensitivePath)) {
                sanitized = redactPathMatches(sanitized, pathWithChildren(sensitivePath), pathTokens);
            }
        }
        // Credential values can contain paths; their tokens are removed before mappings are retained.
        sanitized = redactCredentials(sanitized);
        sanitized = YAML_PARSER_CONTINUATION_LINE.matcher(sanitized).replaceAll("$1<redacted>");
        sanitized = redactGithubSshRemotes(sanitized);
        sanitized = GITHUB_HTTPS_URL.matcher(sanitized).replaceAll(match -> "<github-url:" + hash(match.group()) + ">");
        sanitized = TRELLO_URL.matcher(sanitized).replaceAll(match -> "<trello-url:" + hash(match.group()) + ">");
        sanitized = TRELLO_CARD_FIELD.matcher(sanitized).replaceAll(match -> match.group(1) + "<redacted>");
        sanitized = TRELLO_OBJECT_ID.matcher(sanitized).replaceAll(match -> "<id:" + hash(match.group()) + ">");
        sanitized = PATH_ASSIGNMENT
                .matcher(sanitized)
                .replaceAll(match -> match.group(1) + pathToken(match.group(2), pathTokens));
        sanitized = redactWindowsPaths(sanitized, pathTokens);
        return CliInputValidation.safeDiagnosticsText(redactAbsolutePosixPaths(sanitized, pathTokens));
    }

    /// Matches a POSIX, drive-letter, UNC, or file-URL path between two `quote` characters. Other
    /// quote characters are part of the path.
    private static String quotedAbsolutePath(char quote) {
        return "%1$s(?:/|[A-Za-z]:\\\\|\\\\\\\\|(?i:file://))[^%1$s\\r\\n]+%1$s".formatted(quote);
    }

    private String quotedPathToken(MatchResult quotedPath, BiConsumer<String, String> pathTokens) {
        String quoted = quotedPath.group();
        String quote = quoted.substring(0, 1);
        return quote + pathToken(quoted.substring(1, quoted.length() - 1), pathTokens) + quote;
    }

    private String redactCredentials(String value) {
        String sanitized = redactQuotedCredentials(value);
        sanitized = AUTHORIZATION_HEADER.matcher(sanitized).replaceAll("$1<redacted>");
        sanitized = BEARER_TOKEN.matcher(sanitized).replaceAll("$1<redacted>");
        sanitized = SECRET_ASSIGNMENT.matcher(sanitized).replaceAll("$1<redacted>");
        sanitized = GITHUB_TOKEN.matcher(sanitized).replaceAll("<redacted>");
        sanitized = OPENAI_TOKEN.matcher(sanitized).replaceAll("<redacted>");
        sanitized = TRELLO_TOKEN.matcher(sanitized).replaceAll("<redacted>");
        sanitized = TRELLO_API_KEY_CONTEXT.matcher(sanitized).replaceAll("$1<redacted>");
        return redactUrlUserInfo(sanitized);
    }

    /// Scans quoted credentials without a recursive regex, including truncated log lines.
    private static String redactQuotedCredentials(String value) {
        Matcher matcher = QUOTED_SECRET_ASSIGNMENT.matcher(value);
        var redacted = new StringBuilder(value.length());
        int cursor = 0;
        while (matcher.find(cursor)) {
            char quote = matcher.group(2).charAt(0);
            int end = quotedCredentialEnd(value, matcher.end(), quote);
            redacted.append(value, cursor, matcher.end()).append("<redacted>");
            if (end < value.length() && value.charAt(end) == quote) {
                redacted.append(quote);
                end++;
            }
            cursor = end;
        }
        return redacted.append(value, cursor, value.length()).toString();
    }

    private static int quotedCredentialEnd(String value, int start, char quote) {
        boolean escaped = false;
        for (int index = start; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == '\r' || character == '\n' || (!escaped && character == quote)) {
                return index;
            }
            if (escaped) {
                escaped = false;
            } else if (character == '\\') {
                escaped = true;
            }
        }
        return value.length();
    }

    /// Maps each form in which messages can show a sensitive value to that value. The raw form of a
    /// path is left out, because the path rules must see the whole path.
    private Map<String, String> nameForms() {
        Map<String, String> valuesByForm = new LinkedHashMap<>();
        for (String value : sensitiveValues) {
            Stream.of(value, SingleLineText.escaped(value))
                    .flatMap(form -> Stream.of(form, SingleLineText.withoutControlCharacters(form)))
                    .filter(form -> !form.equals(value) || !looksLikeAbsolutePath(value))
                    .forEach(form -> valuesByForm.putIfAbsent(form, value));
        }
        return valuesByForm;
    }

    /// Replaces each name with the token of its value. All names are found before the first one is
    /// replaced, because names can overlap. A name can also be part of a path, and a path rule can
    /// start inside a name. A token between them would leave the rest of either one readable, so a
    /// path that a name touches is replaced together with the name.
    private String redactNames(String text, BiConsumer<String, String> pathTokens) {
        Map<String, String> valuesByForm = nameForms();
        RangeSet<Integer> names = TreeRangeSet.create();
        for (String form : valuesByForm.keySet()) {
            for (int start = text.indexOf(form); start >= 0; start = text.indexOf(form, start + 1)) {
                names.add(Range.closedOpen(start, start + form.length()));
            }
        }
        if (names.isEmpty()) {
            return text;
        }
        RangeSet<Integer> touchedPaths = TreeRangeSet.create();
        for (Range<Integer> path : pathRanges(text).asRanges()) {
            if (names.intersects(path)) {
                touchedPaths.add(path);
            }
        }
        names.addAll(touchedPaths);
        var redacted = new StringBuilder(text.length());
        int cursor = 0;
        for (Range<Integer> range : names.asRanges()) {
            String shown = text.substring(range.lowerEndpoint(), range.upperEndpoint());
            redacted.append(text, cursor, range.lowerEndpoint())
                    .append(
                            touchedPaths.intersects(range)
                                    ? pathToken(shown, pathTokens)
                                    : "<value:" + hash(valuesByForm.getOrDefault(shown, shown)) + ">");
            cursor = range.upperEndpoint();
        }
        return redacted.append(text, cursor, text.length()).toString();
    }

    /// Finds the paths that the path rules in [#sanitize] replace, in the order of those rules. A
    /// path that starts inside an earlier one is not a path of its own.
    private RangeSet<Integer> pathRanges(String text) {
        RangeSet<Integer> paths = TreeRangeSet.create();
        PODMAN_NOTICE.matcher(text).results().forEach(match -> addPathRange(paths, match.start(2), match.end(2)));
        QUOTED_ABSOLUTE_PATH
                .matcher(text)
                .results()
                .forEach(match -> paths.add(Range.closedOpen(match.start() + 1, match.end() - 1)));
        addPathRanges(paths, UNC_PATH, text, UnaryOperator.identity());
        addPathRanges(paths, FILE_URL_PATH, text, UnaryOperator.identity());
        Stream.concat(
                        sensitivePaths().stream(),
                        sensitiveValues.stream().filter(SetupDiagnosticReporter::looksLikeAbsolutePath))
                .map(SetupDiagnosticReporter::pathWithChildren)
                .forEach(path -> addPathRanges(paths, path, text, SetupDiagnosticReporter::pathBeforeLogFields));
        addPathRanges(paths, WINDOWS_PATH, text, UnaryOperator.identity());
        int start = nextAbsolutePosixPathStart(text, 0);
        while (start >= 0) {
            int end = addPathRange(paths, start, absolutePosixPathEnd(text, start));
            start = nextAbsolutePosixPathStart(text, end);
        }
        return paths;
    }

    private static void addPathRanges(
            RangeSet<Integer> paths, Pattern pattern, String text, UnaryOperator<String> pathInMatch) {
        Matcher matcher = pattern.matcher(text);
        int cursor = 0;
        while (matcher.find(cursor)) {
            int end = matcher.start() + pathInMatch.apply(matcher.group()).length();
            cursor = addPathRange(paths, matcher.start(), end);
        }
    }

    /// Returns where to look for the next path. After a start inside a known path that is the end of
    /// the known one, because the rest of the text can hold another path.
    private static int addPathRange(RangeSet<Integer> paths, int start, int end) {
        Range<Integer> known = paths.rangeContaining(start);
        if (known != null) {
            return known.upperEndpoint();
        }
        paths.add(Range.closedOpen(start, end));
        return end;
    }

    /// Matches a private path together with a following path remainder, so one private path renders
    /// as one stable token that matches the path tokens elsewhere in the report. A child path uses
    /// the same end rule for a known root and for a sensitive value, so spaces and brackets do not
    /// expose its remainder.
    private static Pattern pathWithChildren(String path) {
        return Pattern.compile(Pattern.quote(path) + PATH_ROOT_BOUNDARY + CHILD_PATH_SUFFIX);
    }

    private static boolean looksLikeAbsolutePath(String value) {
        return value.startsWith("/") || value.matches("[A-Za-z]:\\\\.*");
    }

    private String redactUrlUserInfo(String value) {
        var redacted = new StringBuilder(value.length());
        int cursor = 0;
        while (cursor < value.length()) {
            int schemeStart = nextRedactedUrlScheme(value, cursor);
            if (schemeStart < 0) {
                redacted.append(value, cursor, value.length());
                break;
            }
            int authorityStart = schemeStart + redactedUrlSchemeLength(value, schemeStart);
            int authorityEnd = urlAuthorityEnd(value, authorityStart);
            int at = value.indexOf('@', authorityStart, authorityEnd);
            if (at < 0) {
                redacted.append(value, cursor, authorityEnd);
            } else {
                redacted.append(value, cursor, authorityStart)
                        .append("<redacted>@")
                        .append(value, at + 1, authorityEnd);
            }
            cursor = authorityEnd;
        }
        return redacted.toString();
    }

    private int nextRedactedUrlScheme(String value, int start) {
        int maxStart = value.length() - HTTP_SCHEME.length();
        for (int index = Math.max(0, start); index <= maxStart; index++) {
            if (startsWithAsciiIgnoreCase(value, index, HTTP_SCHEME)
                    || startsWithAsciiIgnoreCase(value, index, HTTPS_SCHEME)
                    || startsWithAsciiIgnoreCase(value, index, FILE_SCHEME)) {
                return index;
            }
        }
        return -1;
    }

    private static int redactedUrlSchemeLength(String value, int schemeStart) {
        if (startsWithAsciiIgnoreCase(value, schemeStart, FILE_SCHEME)) {
            return FILE_SCHEME.length();
        }
        return startsWithAsciiIgnoreCase(value, schemeStart, HTTPS_SCHEME)
                ? HTTPS_SCHEME.length()
                : HTTP_SCHEME.length();
    }

    private static int urlAuthorityEnd(String value, int start) {
        int terminator = URL_AUTHORITY_TERMINATOR.indexIn(value, start);
        return terminator < 0 ? value.length() : terminator;
    }

    private String redactGithubSshRemotes(String value) {
        var redacted = new StringBuilder(value.length());
        int cursor = 0;
        while (cursor < value.length()) {
            int git = indexOfIgnoreCase(value, GITHUB_SSH_HOST, cursor);
            if (git < 0) {
                redacted.append(value, cursor, value.length());
                break;
            }
            int remoteStart = githubSshRemoteStart(value, git);
            int separator = git + GITHUB_SSH_HOST.length();
            int remoteEnd = tokenEnd(value, separator + 1);
            if (!isGithubSshRemote(value, remoteStart, separator, remoteEnd)) {
                redacted.append(value, cursor, git + 1);
                cursor = git + 1;
                continue;
            }
            redacted.append(value, cursor, remoteStart)
                    .append("<github-remote:")
                    .append(hash(value.substring(remoteStart, remoteEnd)))
                    .append('>');
            cursor = remoteEnd;
        }
        return redacted.toString();
    }

    private static int githubSshRemoteStart(String value, int git) {
        int sshStart = git - SSH_SCHEME.length();
        return startsWithAsciiIgnoreCase(value, sshStart, SSH_SCHEME) && hasRegexWordBoundaryBefore(value, sshStart)
                ? sshStart
                : git;
    }

    private static boolean isGithubSshRemote(String value, int remoteStart, int separator, int remoteEnd) {
        return hasRegexWordBoundaryBefore(value, remoteStart)
                && separator < value.length()
                && (value.charAt(separator) == ':' || value.charAt(separator) == '/')
                && remoteEnd > separator + 1;
    }

    private static boolean hasRegexWordBoundaryBefore(String value, int index) {
        return index == 0 || !ASCII_WORD_CHARACTER.matches(value.charAt(index - 1));
    }

    private static int tokenEnd(String value, int start) {
        if (start >= value.length()) {
            return value.length();
        }
        int terminator = TOKEN_TERMINATOR.indexIn(value, start);
        return terminator < 0 ? value.length() : terminator;
    }

    private String redactAbsolutePosixPaths(String value, BiConsumer<String, String> pathTokens) {
        var redacted = new StringBuilder(value.length());
        int cursor = 0;
        while (cursor < value.length()) {
            int start = nextAbsolutePosixPathStart(value, cursor);
            if (start < 0) {
                redacted.append(value, cursor, value.length());
                break;
            }
            int end = absolutePosixPathEnd(value, start);
            redacted.append(value, cursor, start).append(pathToken(value.substring(start, end), pathTokens));
            cursor = end;
        }
        return redacted.toString();
    }

    private String redactWindowsPaths(String value, BiConsumer<String, String> pathTokens) {
        Matcher matcher = WINDOWS_PATH.matcher(value);
        var redacted = new StringBuilder(value.length());
        int cursor = 0;
        while (matcher.find(cursor)) {
            int end = matcher.end();
            redacted.append(value, cursor, matcher.start())
                    .append(pathToken(value.substring(matcher.start(), end), pathTokens));
            cursor = end;
        }
        return redacted.append(value, cursor, value.length()).toString();
    }

    private static int nextAbsolutePosixPathStart(String value, int cursor) {
        int index = POSIX_PATH_START.indexIn(value, cursor);
        while (index >= 0) {
            if (isPosixPathStartBoundary(value, index)) {
                return index;
            }
            index = POSIX_PATH_START.indexIn(value, index + 1);
        }
        return -1;
    }

    private static boolean isPosixPathStartBoundary(String value, int index) {
        return index == 0 || !isPosixPathBoundaryBlocker(value.charAt(index - 1));
    }

    private static boolean isPosixPathBoundaryBlocker(char ch) {
        return PATH_LIKE_TOKEN_BOUNDARY_BLOCKER.matches(ch);
    }

    private static int absolutePosixPathEnd(String value, int start) {
        int terminator = POSIX_PATH_TERMINATOR.indexIn(value, start + 1);
        return terminator < 0 ? value.length() : terminator;
    }

    private static int indexOfIgnoreCase(String value, String needle, int start) {
        int maxStart = value.length() - needle.length();
        for (int index = Math.max(0, start); index <= maxStart; index++) {
            if (startsWithAsciiIgnoreCase(value, index, needle)) {
                return index;
            }
        }
        return -1;
    }

    private static boolean startsWithAsciiIgnoreCase(String value, int start, String prefix) {
        if (start < 0 || start + prefix.length() > value.length()) {
            return false;
        }
        for (int index = 0; index < prefix.length(); index++) {
            if (Ascii.toLowerCase(value.charAt(start + index)) != Ascii.toLowerCase(prefix.charAt(index))) {
                return false;
            }
        }
        return true;
    }

    private String sanitizeInstallerContextValue(String key, String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String normalizedKey = key.toLowerCase(Locale.ROOT);
        return switch (normalizedKey) {
            case "repo_url", "ref", "source_commit" -> "<value:" + hash(value) + ">";
            default ->
                normalizedKey.contains("token")
                                || normalizedKey.contains("secret")
                                || normalizedKey.contains("password")
                                || normalizedKey.contains("key")
                                || normalizedKey.contains("authorization")
                                || normalizedKey.contains("bearer")
                        ? "<redacted>"
                        : sanitize(value);
        };
    }

    private String sanitizeInstallerContextBlock(String context) {
        List<String> lines = context.lines()
                .map(line -> {
                    int separator = line.indexOf('=');
                    if (separator < 0) {
                        return sanitize(line);
                    }
                    String key = line.substring(0, separator);
                    String value = line.substring(separator + 1);
                    return key + "=" + sanitizeInstallerContextValue(key, value);
                })
                .toList();
        return String.join("\n", lines);
    }

    private List<String> sensitiveValues(ConnectedBoardManifest manifest, LocalWorkerPaths paths, List<String> args) {
        List<String> values = new ArrayList<>(manifest.boards().stream()
                .flatMap(board -> Stream.of(board.boardId(), board.boardKey(), board.boardName(), board.boardUrl()))
                .filter(value -> value != null && !value.isBlank())
                .toList());
        values.addAll(commandOptionValues(args));
        addDistinctiveInstallerContextValue(values, "repo_url", environment.get("SYMPHONY_TRELLO_REPO_URL"));
        addDistinctiveInstallerContextValue(values, "ref", environment.get("SYMPHONY_TRELLO_REF"));
        Path context = paths.stateHome().resolve("install-context.properties");
        readInstallContextContent(context)
                .ifPresent(content -> content.lines().forEach(line -> {
                    int separator = line.indexOf('=');
                    if (separator < 0) {
                        return;
                    }
                    String key = line.substring(0, separator).toLowerCase(Locale.ROOT);
                    if (HASHED_INSTALLER_CONTEXT_KEYS.contains(key)) {
                        addDistinctiveInstallerContextValue(values, key, line.substring(separator + 1));
                    }
                }));
        // One private path can be the start of another one.
        return values.stream()
                .distinct()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
    }

    private static void addDistinctiveInstallerContextValue(List<String> values, String key, String value) {
        if (isDistinctiveInstallerContextValue(key, value)) {
            values.add(value);
        }
    }

    private static boolean isDistinctiveInstallerContextValue(String key, String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        return switch (key) {
            case "repo_url" -> true;
            case "ref" -> isDistinctiveInstallerRef(value);
            case "source_commit" -> GIT_COMMIT_ID.matcher(value).matches();
            default -> false;
        };
    }

    private static boolean isDistinctiveInstallerRef(String value) {
        return !NON_DISTINCTIVE_INSTALLER_REFS.contains(value.toLowerCase(Locale.ROOT));
    }

    private static Optional<String> readInstallContextContent(Path context) {
        if (!Files.isRegularFile(context, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try (FileChannel channel = FileChannel.open(context, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.allocate(Math.toIntExact(channel.size()));
            while (buffer.hasRemaining() && channel.read(buffer) != -1) {
                // Read until the no-follow file handle is fully buffered.
            }
            buffer.flip();
            return Optional.of(StandardCharsets.UTF_8.decode(buffer).toString());
        } catch (IOException | ArithmeticException e) {
            return Optional.of("Could not read installer context file.");
        }
    }

    private static List<String> commandOptionValues(List<String> args) {
        List<String> values = new ArrayList<>();
        boolean captureNext = false;
        for (String arg : args) {
            if (captureNext) {
                addValue(values, arg);
                captureNext = false;
            } else {
                Optional<String> redactedOption = redactedCommandValueOption(arg);
                captureNext = redactedOption.map(arg::equals).orElse(false);
                redactedOption
                        .filter(option -> !arg.equals(option))
                        .map(option -> arg.substring(option.length() + 1))
                        .ifPresent(value -> addValue(values, value));
            }
        }
        return values;
    }

    private static void addValue(List<String> values, String value) {
        if (value != null && !value.isBlank()) {
            values.add(value);
        }
    }

    private String sanitizeCommand(List<String> args) {
        List<String> words = new ArrayList<>();
        boolean redactNext = false;
        boolean cardCommand = !args.isEmpty() && CardCommandRequest.COMMAND.equals(args.getFirst());
        for (int index = 0; index < args.size(); index++) {
            String arg = args.get(index);
            if (redactNext) {
                words.add("<redacted>");
                redactNext = false;
            } else if (cardCommand && index >= CARD_COMMAND_FIRST_ARGUMENT && !arg.startsWith("-")) {
                // Every bare word after `card SUBCOMMAND` is redacted: the CARD selector and the values
                // of options such as --board and --list. Card URLs and ids are hashed below, but a bare
                // short link has no shape to recognize.
                words.add("<redacted>");
            } else if (index < CARD_COMMAND_FIRST_ARGUMENT
                    && COMMAND_NAME.matcher(arg).matches()) {
                words.add(arg);
            } else {
                words.add(sanitizeOptionOrValue(arg));
                redactNext = REDACTED_COMMAND_VALUE_OPTIONS.contains(arg);
            }
        }
        return String.join(" ", words);
    }

    /// Redaction looks only at the value, because a private value can also be part of an option name.
    /// It runs before quoting, because quotes would change an apostrophe in a private value.
    private String sanitizeOptionOrValue(String arg) {
        int separator = arg.indexOf('=');
        String option = separator < 0 ? arg : arg.substring(0, separator);
        boolean redactedOption = REDACTED_COMMAND_VALUE_OPTIONS.contains(option);
        if (!redactedOption && !SHOWN_COMMAND_OPTIONS.contains(option)) {
            return sanitizedShellArgument(arg);
        }
        if (separator < 0) {
            return option;
        }
        return option + "=" + (redactedOption ? "<redacted>" : sanitizedShellArgument(arg.substring(separator + 1)));
    }

    private String sanitizedShellArgument(String value) {
        String sanitized = sanitize(value);
        String withoutMarkers = REDACTION_MARKER.matcher(sanitized).replaceAll("_");
        return ShellCommandRenderer.isPlainArgument(withoutMarkers)
                ? sanitized
                : ShellCommandRenderer.argument(
                        sanitized, SetupSystemProperties.get(ShellCommandRenderer.SHELL_PROPERTY));
    }

    /// The private context shows the command with its real values, ready to be run again.
    private static String privateCommand(List<String> args) {
        String shell = SetupSystemProperties.get(ShellCommandRenderer.SHELL_PROPERTY);
        return args.stream()
                .map(arg -> ShellCommandRenderer.argumentWhereNeeded(arg, shell))
                .collect(Collectors.joining(" "));
    }

    private static Optional<String> redactedCommandValueOption(String arg) {
        return REDACTED_COMMAND_VALUE_OPTIONS.stream()
                .filter(option -> arg.equals(option) || arg.startsWith(option + "="))
                .findAny();
    }

    private String sanitizeExceptionMessage(Exception exception) {
        // Preserve the previous diagnostics text for null exception messages.
        @SuppressWarnings("IdentityConversion")
        String message = sanitize(String.valueOf(exception.getMessage()));
        message = message.replaceAll(
                "(?i)(Unknown [a-z-]+ list\\(s\\): ).*(\\. Open lists: ).*", "$1<redacted>$2<redacted>");
        message = message.replaceAll("(?i)(Available Workspaces: ).*", "$1<redacted>");
        return message.replaceAll("(?i)(Open lists: ).*", "$1<redacted>");
    }

    private static boolean isNonInteractive(List<String> args) {
        return args.contains("--non-interactive");
    }

    private static WorkflowPathResolution workflowPathResolution(List<String> args) {
        return args.stream().findFirst().filter("setup-local"::equals).isPresent()
                ? WorkflowPathResolution.CONFIG_DIR
                : WorkflowPathResolution.CALLER_DIRECTORY;
    }

    private String probeBody(String path, String body) {
        if ("/api/v1/local-status".equals(path)) {
            return localStatusBody(body);
        }
        if (!"/api/v1/state".equals(path)) {
            return sanitize(truncate(body, BODY_LIMIT));
        }
        try {
            Map<?, ?> state = json.readValue(body, Map.class);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("generatedAt", state.get("generated_at"));
            if (state.get("counts") instanceof Map<?, ?> counts) {
                summary.put("counts", counts);
            }
            summary.put("running_count", listSize(state.get("running")));
            summary.put("retrying_count", listSize(state.get("retrying")));
            if (state.get("routing") instanceof Map<?, ?> routing) {
                summary.put(
                        "routing",
                        Map.of(
                                "activeLists", listSize(routing.get("active_lists")),
                                "terminalLists", listSize(routing.get("terminal_lists")),
                                "handoffLists", listSize(routing.get("handoff_lists"))));
            }
            return sanitize(truncate(json.writeValueAsString(summary), BODY_LIMIT));
        } catch (RuntimeException ignored) {
            return sanitize("{\"summary\":\"state response omitted because it was not parseable\"}");
        }
    }

    private String localStatusBody(String body) {
        try {
            Map<?, ?> status = json.readValue(body, Map.class);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("resolved_board_hash", hash(String.valueOf(status.get("boardId"))));
            summary.put("configured_board_input_hash", hash(String.valueOf(status.get("configuredBoardId"))));
            summary.put("workflow_path", sanitize(String.valueOf(status.get("workflowPath"))));
            return sanitize(truncate(json.writeValueAsString(summary), BODY_LIMIT));
        } catch (RuntimeException ignored) {
            return sanitize("{\"summary\":\"local-status response omitted because it was not parseable\"}");
        }
    }

    private static int listSize(Object value) {
        return value instanceof List<?> list ? list.size() : 0;
    }

    private List<String> sensitivePaths() {
        List<String> paths = new ArrayList<>();
        addPath(paths, System.getProperty("user.home"));
        addPath(paths, environment.get(SYMPHONY_HOME_ENV));
        addPath(paths, environment.get(APP_HOME_ENV));
        addPath(paths, environment.get(CONFIG_DIR_ENV));
        addPath(paths, environment.get(WORKSPACE_ROOT_ENV));
        addPath(paths, environment.get(STATE_HOME_ENV));
        addPath(paths, environment.get("SYMPHONY_TRELLO_DOTENV"));
        return paths.stream()
                .distinct()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
    }

    private String redactSensitivePaths(String value, BiConsumer<String, String> pathTokens) {
        String redacted = value;
        for (String path : sensitivePaths()) {
            if (!path.isBlank()) {
                redacted = redactPathMatches(redacted, pathWithChildren(path), pathTokens);
            }
        }
        return redacted;
    }

    /// Keeps paths with spaces in one token. Only a following key=value log field marks a
    /// boundary; an existing shorter directory must not expose the rest of a missing child path.
    private String redactPathMatches(String value, Pattern pathPattern, BiConsumer<String, String> pathTokens) {
        Matcher matcher = pathPattern.matcher(value);
        var redacted = new StringBuilder(value.length());
        int cursor = 0;
        while (matcher.find(cursor)) {
            String path = pathBeforeLogFields(matcher.group());
            redacted.append(value, cursor, matcher.start()).append(pathToken(path, pathTokens));
            cursor = matcher.start() + path.length();
        }
        return redacted.append(value, cursor, value.length()).toString();
    }

    private static String pathBeforeLogFields(String candidate) {
        Matcher boundary = LOG_FIELD_BOUNDARY.matcher(candidate);
        return boundary.find() ? candidate.substring(0, boundary.start()) : candidate;
    }

    private static void addPath(List<String> paths, String value) {
        if (value != null && !value.isBlank()) {
            paths.add(Path.of(value).toAbsolutePath().normalize().toString());
        }
    }

    private String pathToken(String path) {
        return "<path:" + hash(path) + ">";
    }

    private String pathToken(String path, BiConsumer<String, String> pathTokens) {
        String token = pathToken(path);
        pathTokens.accept(token, path);
        return token;
    }

    private static String safePathText(Path path) {
        return path == null ? "unavailable" : path.toString();
    }

    private static int writableRootsCount(ConnectedBoard board) {
        return board.additionalWritableRoots() == null
                ? 0
                : board.additionalWritableRoots().size();
    }

    private String hash(String value) {
        return tokenHasher.token(value);
    }

    private static String logTail(Path path, int maxLines) {
        return removeQuarkusBannerLines(tail(path, maxLines));
    }

    private static String removeQuarkusBannerLines(String text) {
        List<String> lines = text.lines().toList();
        List<String> kept = new ArrayList<>();
        int index = 0;
        while (index < lines.size()) {
            if (isQuarkusBannerBlock(lines, index)) {
                index += 4;
            } else if (kept.isEmpty() && lines.get(index).isBlank()) {
                // Ignore leading blanks so they do not prevent startup banner stripping.
                index++;
            } else if (kept.isEmpty() && isQuarkusBannerLine(lines.get(index))) {
                // The bounded tail can start halfway through the Quarkus startup banner.
                index++;
            } else {
                kept.add(lines.get(index));
                index++;
            }
        }
        return String.join("\n", kept);
    }

    private static boolean isQuarkusBannerBlock(List<String> lines, int index) {
        return index + 3 < lines.size()
                && isQuarkusBannerLine1(lines.get(index))
                && isQuarkusBannerLine2(lines.get(index + 1))
                && isQuarkusBannerLine3(lines.get(index + 2))
                && isQuarkusBannerLine4(lines.get(index + 3));
    }

    private static boolean isQuarkusBannerLine(String line) {
        return isQuarkusBannerLine1(line)
                || isQuarkusBannerLine2(line)
                || isQuarkusBannerLine3(line)
                || isQuarkusBannerLine4(line);
    }

    private static boolean isQuarkusBannerLine1(String line) {
        return line.startsWith("__  ____");
    }

    private static boolean isQuarkusBannerLine2(String line) {
        return line.startsWith(" --/ __ \\");
    }

    private static boolean isQuarkusBannerLine3(String line) {
        return line.startsWith(" -/ /_/");
    }

    private static boolean isQuarkusBannerLine4(String line) {
        return line.startsWith("--\\___");
    }

    private static String tail(Path path, int maxLines) {
        try (FileChannel channel = openLogFile(path)) {
            long size = channel.size();
            var bytesToRead = (int) Math.min(LOG_BYTE_LIMIT, size);
            ByteBuffer buffer = ByteBuffer.allocate(bytesToRead);
            channel.position(Math.max(0, size - bytesToRead));
            while (buffer.hasRemaining() && channel.read(buffer) != -1) {
                // Continue until the bounded tail buffer is filled or EOF is reached.
            }
            buffer.flip();
            String text = StandardCharsets.UTF_8.decode(buffer).toString();
            if (size > bytesToRead) {
                int firstLineBreak = text.indexOf('\n');
                if (firstLineBreak >= 0 && firstLineBreak + 1 < text.length()) {
                    text = text.substring(firstLineBreak + 1);
                }
            }
            List<String> lines = text.lines().toList();
            int from = Math.max(0, lines.size() - maxLines);
            return String.join("\n", lines.subList(from, lines.size()));
        } catch (IOException e) {
            return "Could not read log: " + e.getMessage();
        }
    }

    private static FileChannel openLogFile(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value == null ? "" : value;
        }
        return value.substring(0, maxLength) + "\n... truncated ...";
    }

    private static String escapeBackticks(String value) {
        return value.replace("`", "'");
    }

    private static void appendFencedCodeBlock(StringBuilder body, String language, String content) {
        String fence = markdownFence(content);
        body.append(fence).append(language).append('\n');
        body.append(content);
        if (!content.endsWith("\n")) {
            body.append('\n');
        }
        body.append(fence).append('\n');
    }

    private static Path resolveUserDataPath(Path path, Path configDir) {
        return path.isAbsolute() ? path.normalize() : configDir.resolve(path).normalize();
    }

    private static void section(StringBuilder body, String title) {
        body.append("\n## ").append(title).append("\n\n");
    }

    private Instant now() {
        return clock.instant();
    }

    private static String errorCode(Exception exception) {
        return exception instanceof TrelloBoardSetupException setupException
                ? setupException.code()
                : "setup_local_failed";
    }

    private record ToolProbe(String status, String detail, String authStatus) {
        private ToolProbe(String status, String detail) {
            this(status, detail, "");
        }
    }

    private record WrittenReport(Path path, LocalWorkerPaths paths) {}

    private record ManifestSnapshot(ConnectedBoardManifest manifest, ManifestStatus status) {}

    private record DiagnosticsSelection(
            DiagnosticsSelectorKind kind, List<ConnectedBoard> boards, Optional<Path> workflow) {}

    private record InvalidWorkflowFile(Path path, String warning) {}

    private record InvalidConnectedBoardWorkflow(ConnectedBoard board, String problem) {}

    private record DiagnosticsContext(
            LocalWorkerPaths paths,
            Path manifestPath,
            ManifestSnapshot manifestSnapshot,
            ConnectedBoardManifest manifest,
            DiagnosticsSelection selection,
            ConnectedBoardManifest selectedManifest,
            SequencedSet<Path> selectedWorkflowPaths,
            SequencedSet<Path> unconnectedWorkflowPaths,
            SequencedSet<Path> extraPrivateContextWorkflows) {
        private boolean selected() {
            return selection.kind() != DiagnosticsSelectorKind.NONE;
        }

        /// The workflows whose identifiers the private context maps: the reported ones, plus the
        /// recorded start attempts of a broad run. Encounter order keeps the report's order first.
        private SequencedSet<Path> privateContextWorkflowPaths() {
            SequencedSet<Path> workflows = new LinkedHashSet<>(selectedWorkflowPaths);
            workflows.addAll(extraPrivateContextWorkflows);
            return workflows;
        }
    }

    private record WorkflowLogMapping(Path workflow, ManagedProcessStore.ManagedProcessFiles files) {}

    private record WorkflowProcessStateMapping(Path workflow, ManagedProcessStore.ManagedProcessFiles files) {}

    private record SecretFileMapping(Path workflow, String credential, Path path) {}

    private record PrivateContextMapping(String category, String name, String token, String value) {}

    private record InstallerContextEntry(String key, String value) {}

    record DiagnosticsRequest(
            Optional<String> board,
            Optional<Path> output,
            boolean json,
            boolean deep,
            Optional<Path> appHome,
            Optional<Path> configDir,
            Optional<Path> workspaceRoot,
            Optional<Path> stateHome,
            Optional<Path> manifestPath,
            Optional<Path> workflow,
            Optional<String> lookup) {
        DiagnosticsRequest(
                Optional<String> board,
                Optional<Path> output,
                boolean json,
                boolean deep,
                Optional<Path> appHome,
                Optional<Path> configDir,
                Optional<Path> workspaceRoot,
                Optional<Path> stateHome,
                Optional<Path> manifestPath,
                Optional<Path> workflow) {
            this(
                    board,
                    output,
                    json,
                    deep,
                    appHome,
                    configDir,
                    workspaceRoot,
                    stateHome,
                    manifestPath,
                    workflow,
                    Optional.empty());
        }
    }
}
