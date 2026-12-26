package ch.fmartin.symphony.trello.config;

import static java.nio.charset.StandardCharsets.UTF_8;

import ch.fmartin.symphony.trello.TrelloEnvironment;
import ch.fmartin.symphony.trello.workflow.CodexSandboxPolicy;
import ch.fmartin.symphony.trello.workflow.WorkflowDefinition;
import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

@ApplicationScoped
public class ConfigResolver {
    private static final CharMatcher LINE_BREAK = CharMatcher.anyOf("\r\n");
    private static final Splitter PATH_SEPARATOR = Splitter.on(File.pathSeparator);
    private static final String FILE_SECRET_PREFIX = "file:";
    private static final int MAX_SECRET_BYTES = 64 * 1024;
    public static final String ADDITIONAL_WRITABLE_ROOTS_ENVIRONMENT = "SYMPHONY_CODEX_ADDITIONAL_WRITABLE_ROOTS";

    public static final String DANGER_FULL_ACCESS_ENVIRONMENT = "SYMPHONY_CODEX_DANGER_FULL_ACCESS";

    /// Separates the setting name from the variable name in a `missing_path_environment_variable`
    /// message, so setup can show the setting without the variable.
    public static final String MISSING_PATH_ENVIRONMENT_MARKER = " references missing environment variable ";
    static final String NO_PR_LABEL_TYPE_MESSAGE =
            EffectiveConfig.GitHubConfig.qualifiedKey(EffectiveConfig.GitHubConfig.NO_PR_LABEL_KEY)
                    + " must be a Trello label name, or \"\" to disable the label";

    private final EnvironmentSources environment;
    private final Function<String, Optional<String>> environmentResolver;
    private final SecretFiles secretFiles;

    /// Resolves environment references from this process: the real environment, then the default
    /// dotenv file, which is read once for each resolution.
    public ConfigResolver() {
        this(LocalEnvironment.sources(System.getenv(), LocalEnvironment.defaultDotenv()));
    }

    /// Treats `environmentResolver` as the shell environment, so a Trello key or token it supplies
    /// belongs to the endpoint it names in `TRELLO_API_ENDPOINT`: the binding check runs the same
    /// way as for [#ConfigResolver(EnvironmentSources)]. Tests use this form; production code
    /// passes its real sources.
    public ConfigResolver(Function<String, Optional<String>> environmentResolver) {
        this(environmentResolver, SecretFiles.HOST);
    }

    /// Callers that resolve untrusted front matter pass in-memory [SecretFiles] so resolution never
    /// reads host files.
    public ConfigResolver(Function<String, Optional<String>> environmentResolver, SecretFiles secretFiles) {
        this(EnvironmentSources.of(new EnvironmentSource.ShellEnvironment(environmentResolver)), secretFiles);
    }

    public ConfigResolver(EnvironmentSources environment) {
        this(environment, SecretFiles.HOST);
    }

    private ConfigResolver(EnvironmentSources environment, SecretFiles secretFiles) {
        this.environment = environment;
        this.environmentResolver = environment;
        this.secretFiles = secretFiles;
    }

    public EffectiveConfig resolve(WorkflowDefinition workflow) {
        return resolve(workflow, workflow.path().getParent());
    }

    /// Managed snapshots keep relative paths anchored to the source workflow's directory.
    public EffectiveConfig resolve(WorkflowDefinition workflow, Path referenceDirectory) {
        return new ConfigResolver(environment.snapshot(), secretFiles).resolveSnapshot(workflow, referenceDirectory);
    }

    private EffectiveConfig resolveSnapshot(WorkflowDefinition workflow, Path referenceDirectory) {
        Map<String, Object> root = workflow.config();
        Map<String, Object> tracker = object(root, "tracker");
        Map<String, Object> workspace = object(root, "workspace");
        Map<String, Object> repository = object(root, "repository");
        Map<String, Object> hooks = object(root, "hooks");
        Map<String, Object> agent = object(root, "agent");
        Map<String, Object> codex = object(root, "codex");
        boolean codexDangerFullAccess = environmentValue(DANGER_FULL_ACCESS_ENVIRONMENT)
                .map(Boolean::parseBoolean)
                .orElse(false);
        try {
            CodexSandboxPolicy.validateCodexSection(codex, codexDangerFullAccess);
        } catch (CodexSandboxPolicy.InvalidPolicyException e) {
            throw new ConfigException("codex_sandbox_policy_invalid", e.getMessage(), e);
        }
        object(root, "polling");
        object(root, "server");
        Map<String, Object> trelloTools = object(root, "trello_tools");
        EffectiveConfig.GitHubConfig github = gitHubConfig(object(root, EffectiveConfig.GitHubConfig.SECTION_KEY));
        object(tracker, "priority_labels");
        object(agent, "max_concurrent_agents_by_state");
        TypedWorkflowConfig typedWorkflow = WorkflowConfigIngestion.collect(workflow, environmentResolver);

        String trackerKind = string(tracker, "kind", null);
        String endpoint = string(tracker, "endpoint", TrelloCredentialEndpoint.TRELLO_API);
        validateEndpoint(endpoint);
        endpoint = TrelloCredentialEndpoint.canonical(endpoint).orElseThrow().toString();
        Secret apiKey = secret(referenceDirectory, tracker, "api_key", "tracker.api_key", TrelloEnvironment.API_KEY);
        Secret apiToken =
                secret(referenceDirectory, tracker, "api_token", "tracker.api_token", TrelloEnvironment.API_TOKEN);
        TrelloCredentialEndpoint.requireBoundTo(
                environmentCredentials(apiKey, apiToken), endpoint, "the workflow's tracker.endpoint");
        String boardId = environmentString(tracker, "board_id", null);
        String resolvedBoardId = environmentString(tracker, "resolved_board_id", boardId);
        List<Path> codexAdditionalWritableRoots =
                codexDangerFullAccess ? List.of() : additionalWritableRoots(referenceDirectory, codex);
        try {
            CodexSandboxPolicy.validateResolvedPolicy(
                    codex.get("turn_sandbox_policy"), codexAdditionalWritableRoots, codexDangerFullAccess);
        } catch (CodexSandboxPolicy.InvalidPolicyException e) {
            throw new ConfigException("codex_sandbox_policy_invalid", e.getMessage(), e);
        }

        boolean writes = bool(trelloTools, "allow_writes", false);
        return new EffectiveConfig(
                workflow.path(),
                new EffectiveConfig.TrackerConfig(
                        trackerKind,
                        endpoint,
                        apiKey.value(),
                        apiToken.value(),
                        boardId,
                        resolvedBoardId,
                        list(tracker, "active_states", List.of("Todo", "In Progress")),
                        list(tracker, "active_list_ids", List.of()),
                        normalizedList(tracker, "required_labels", List.of()),
                        string(tracker, "in_progress_state", null),
                        string(tracker, "blocked_state", null),
                        normalizedList(tracker, "blocker_enforced_states", List.of("Todo", "Ready for Codex")),
                        normalizedList(
                                tracker,
                                "terminal_states",
                                List.of("Done", "Archived", "ArchivedList", "ArchivedBoard", "Deleted")),
                        list(tracker, "terminal_list_ids", List.of()),
                        typedWorkflow.priorityLabels(),
                        string(tracker, "card_identifier_prefix", ConfigDefaults.DEFAULT_CARD_IDENTIFIER_PREFIX),
                        millis(
                                typedWorkflow.trackerRequestTimeoutMs(),
                                "request_timeout_ms",
                                ConfigDefaults.DEFAULT_TRACKER_REQUEST_TIMEOUT_MS),
                        integer(typedWorkflow.trackerMaxApiRetries(), ConfigDefaults.DEFAULT_TRACKER_MAX_API_RETRIES),
                        millis(
                                typedWorkflow.trackerApiRetryBaseDelayMs(),
                                "api_retry_base_delay_ms",
                                ConfigDefaults.DEFAULT_TRACKER_API_RETRY_BASE_DELAY_MS)),
                new EffectiveConfig.PollingConfig(positiveMillis(
                        typedWorkflow.pollingIntervalMs(), "interval_ms", ConfigDefaults.DEFAULT_POLLING_INTERVAL_MS)),
                new EffectiveConfig.WorkspaceConfig(pathFailingOnMissingVariable(
                        referenceDirectory, "workspace.root", string(workspace, "root", systemTempRoot()))),
                repositoryConfig(referenceDirectory, repository, typedWorkflow),
                new EffectiveConfig.HooksConfig(
                        string(hooks, "after_create", null),
                        string(hooks, "before_run", null),
                        string(hooks, "after_run", null),
                        string(hooks, "before_remove", null),
                        millis(typedWorkflow.hooksTimeoutMs(), "timeout_ms", 60_000)),
                new EffectiveConfig.AgentConfig(
                        integer(
                                typedWorkflow.agentMaxConcurrentAgents(),
                                ConfigDefaults.DEFAULT_RUNTIME_MAX_CONCURRENT_AGENTS),
                        integer(typedWorkflow.agentMaxTurns(), 20),
                        millis(
                                typedWorkflow.agentMaxRetryBackoffMs(),
                                "max_retry_backoff_ms",
                                ConfigDefaults.DEFAULT_AGENT_MAX_RETRY_BACKOFF_MS),
                        typedWorkflow.maxConcurrentAgentsByState()),
                new EffectiveConfig.CodexConfig(
                        string(codex, "command", ConfigDefaults.DEFAULT_CODEX_COMMAND),
                        optionalString(codex, "model"),
                        optionalString(codex, "reasoning_effort"),
                        codex.get("approval_policy"),
                        codex.get("thread_sandbox"),
                        codex.get("turn_sandbox_policy"),
                        codexAdditionalWritableRoots,
                        codexDangerFullAccess,
                        millis(
                                typedWorkflow.codexTurnTimeoutMs(),
                                "turn_timeout_ms",
                                ConfigDefaults.DEFAULT_CODEX_TURN_TIMEOUT_MS),
                        millis(
                                typedWorkflow.codexReadTimeoutMs(),
                                "read_timeout_ms",
                                ConfigDefaults.DEFAULT_CODEX_READ_TIMEOUT_MS),
                        millis(
                                typedWorkflow.codexStallTimeoutMs(),
                                "stall_timeout_ms",
                                ConfigDefaults.DEFAULT_CODEX_STALL_TIMEOUT_MS)),
                new EffectiveConfig.TrelloToolsConfig(
                        bool(trelloTools, "enabled", false),
                        writes,
                        list(trelloTools, "allowed_move_list_ids", List.of()),
                        normalizedList(trelloTools, "allowed_move_list_names", List.of()),
                        bool(trelloTools, "allow_comments", writes),
                        bool(trelloTools, "allow_checklists", writes),
                        bool(trelloTools, "allow_url_attachments", writes),
                        bool(trelloTools, "allow_destructive_operations", false),
                        bool(trelloTools, "assume_write_scope", false),
                        followUpCards(object(trelloTools, "follow_up_cards"))),
                new EffectiveConfig.ServerConfig(optionalInt(typedWorkflow.serverPort())),
                github,
                credentialSources(workflow.path(), apiKey, apiToken),
                Set.of());
    }

    public void validateForDispatch(EffectiveConfig config) {
        if (!"trello".equals(config.tracker().kind())) {
            throw new ConfigException("unsupported_tracker_kind", "tracker.kind must be trello");
        }
        validateEndpoint(config.tracker().endpoint());
        if (blank(config.tracker().apiKey())) {
            throw new ConfigException("missing_tracker_api_key", "tracker.api_key is required");
        }
        if (blank(config.tracker().apiToken())) {
            throw new ConfigException("missing_tracker_api_token", "tracker.api_token is required");
        }
        if (blank(config.tracker().boardId())) {
            throw new ConfigException("missing_tracker_board_id", "tracker.board_id is required");
        }
        if (blank(config.codex().command())) {
            throw new ConfigException("missing_codex_command", "codex.command is required");
        }
        firstAuthoritativeListRoleOverlap(config.tracker()).ifPresent(overlap -> {
            throw new ConfigException(
                    "overlapping_tracker_list_roles",
                    "tracker list roles must use distinct Trello lists: " + overlap.description());
        });
        if (!blank(config.tracker().inProgressState())
                && config.tracker().activeListIds().isEmpty()
                && config.tracker().activeStates().stream()
                        .map(StateNames::normalize)
                        .noneMatch(StateNames.normalize(config.tracker().inProgressState())::equals)) {
            throw new ConfigException(
                    "invalid_in_progress_state",
                    "tracker.in_progress_state must also be listed in tracker.active_states");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Map<String, Object> root, String key) {
        Object value = root.get(key);
        if (value == null) {
            return Map.of();
        }
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw new ConfigException("config_type_error", key + " must be an object");
    }

    private static EffectiveConfig.FollowUpCardsConfig followUpCards(Map<String, Object> followUpCards) {
        String path = "trello_tools.follow_up_cards.";
        String listName = string(followUpCards, "list_name", ConfigDefaults.DEFAULT_FOLLOW_UP_LIST_NAME);
        if (blank(listName)) {
            throw new ConfigException("config_value_error", path + "list_name must not be blank");
        }
        Map<FollowUpRelationship, String> relationshipLabels = new EnumMap<>(FollowUpRelationship.class);
        object(followUpCards, "relationship_labels").forEach((key, value) -> {
            FollowUpRelationship relationship = FollowUpRelationship.fromValue(key)
                    .orElseThrow(() -> new ConfigException(
                            "config_value_error",
                            path + "relationship_labels keys must be one of "
                                    + String.join(", ", FollowUpRelationship.toolValues())));
            if (value != null && !value.toString().isBlank()) {
                relationshipLabels.put(relationship, value.toString().strip());
            }
        });
        return new EffectiveConfig.FollowUpCardsConfig(
                bool(followUpCards, "enabled", false),
                listName.strip(),
                optionalString(followUpCards, "list_id"),
                string(followUpCards, "label", ConfigDefaults.DEFAULT_FOLLOW_UP_LABEL)
                        .strip(),
                relationshipLabels,
                bool(followUpCards, "move_current_card_to_blocked", false),
                positiveWholeNumber(
                        followUpCards,
                        "max_cards_per_source_card",
                        path,
                        ConfigDefaults.DEFAULT_FOLLOW_UP_MAX_CARDS_PER_SOURCE_CARD),
                positiveWholeNumber(
                        followUpCards,
                        "max_cards_per_hour",
                        path,
                        ConfigDefaults.DEFAULT_FOLLOW_UP_MAX_CARDS_PER_HOUR));
    }

    private static int positiveWholeNumber(Map<String, Object> root, String key, String path, int defaultValue) {
        Object value = root.get(key);
        if (value == null) {
            return defaultValue;
        }
        WholeNumbers.Classified classified = WholeNumbers.classify(value.toString());
        if (classified.kind() != WholeNumbers.Kind.WHOLE || classified.value() < 1) {
            throw new ConfigException("config_value_error", path + key + " must be a positive whole number");
        }
        return classified.value();
    }

    private static EffectiveConfig.GitHubConfig gitHubConfig(Map<String, Object> github) {
        Object configuredMode = github.get(EffectiveConfig.GitHubConfig.PULL_REQUEST_MODE_KEY);
        PullRequestMode mode = !github.containsKey(EffectiveConfig.GitHubConfig.PULL_REQUEST_MODE_KEY)
                ? EffectiveConfig.GitHubConfig.DEFAULTS.pullRequestMode()
                : PullRequestMode.fromWorkflowValue(String.valueOf(configuredMode))
                        .orElseThrow(() -> new ConfigException(
                                "config_value_error",
                                EffectiveConfig.GitHubConfig.qualifiedKey(
                                                EffectiveConfig.GitHubConfig.PULL_REQUEST_MODE_KEY)
                                        + " must be "
                                        + PullRequestMode.workflowValueChoices()));
        return new EffectiveConfig.GitHubConfig(mode, noPrLabel(github));
    }

    /// An omitted key keeps the default label; an explicit empty or null value disables the signal.
    private static @Nullable String noPrLabel(Map<String, Object> github) {
        if (!github.containsKey(EffectiveConfig.GitHubConfig.NO_PR_LABEL_KEY)) {
            return EffectiveConfig.GitHubConfig.DEFAULTS.noPrLabel();
        }
        Object configured = github.get(EffectiveConfig.GitHubConfig.NO_PR_LABEL_KEY);
        if (configured == null) {
            return null;
        }
        if (!(configured instanceof String label)) {
            throw new ConfigException("config_value_error", NO_PR_LABEL_TYPE_MESSAGE);
        }
        return label.isBlank() ? null : label.trim();
    }

    private static String string(Map<String, Object> root, String key, String defaultValue) {
        Object value = root.get(key);
        if (value == null) {
            return defaultValue;
        }
        return value.toString();
    }

    private static Optional<TrelloListRoleValidator.Overlap> firstAuthoritativeListRoleOverlap(
            EffectiveConfig.TrackerConfig tracker) {
        return TrelloListRoleValidator.firstOverlap(tracker.activeListIds(), tracker.terminalListIds(), null, null)
                .or(() -> TrelloListRoleValidator.firstOverlap(
                        tracker.activeListIds().isEmpty() ? tracker.activeStates() : List.of(),
                        tracker.terminalListIds().isEmpty() ? tracker.terminalStates() : List.of(),
                        tracker.inProgressState(),
                        tracker.blockedState()));
    }

    private static String optionalString(Map<String, Object> root, String key) {
        String value = string(root, key, null);
        return blank(value) ? null : value;
    }

    private String environmentString(Map<String, Object> root, String key, String defaultValue) {
        String configured = string(root, key, defaultValue);
        Optional<String> reference = EnvironmentReferences.referenceName(configured);
        // Plain branching because an unresolved reference must yield the nullable default, which
        // Optional.map would silently turn back into the raw reference text.
        if (reference.isPresent()) {
            return environmentValueOrDefault(reference.get(), defaultValue);
        }
        return configured;
    }

    private String optionalEnvironmentString(Map<String, Object> root, String key) {
        String configured = optionalString(root, key);
        Optional<String> reference = EnvironmentReferences.referenceName(configured);
        if (reference.isPresent()) {
            return nonBlankEnvironmentValue(reference.get()).orElse(null);
        }
        return configured;
    }

    private EffectiveConfig.RepositoryConfig repositoryConfig(
            Path workflowDirectory, Map<String, Object> repository, TypedWorkflowConfig typedWorkflow) {
        EffectiveConfig.CodexReviewConfig codexReview = codexReviewConfig(repository, typedWorkflow);
        String defaultUrl = optionalEnvironmentString(repository, "default_url");
        if (defaultUrl != null) {
            return new EffectiveConfig.RepositoryConfig(
                    defaultUrl, optionalLowerPriorityRepositoryPath(workflowDirectory, repository), codexReview);
        }
        return new EffectiveConfig.RepositoryConfig(
                null, optionalRepositoryPath(workflowDirectory, repository), codexReview);
    }

    private static EffectiveConfig.CodexReviewConfig codexReviewConfig(
            Map<String, Object> repository, TypedWorkflowConfig typedWorkflow) {
        int maxRounds =
                integer(typedWorkflow.repositoryCodexReviewMaxRounds(), ConfigDefaults.DEFAULT_CODEX_REVIEW_MAX_ROUNDS);
        // Without its own key the hard limit follows a round limit set above the default.
        int extendedMaxRounds = integer(
                typedWorkflow.repositoryCodexReviewExtendedMaxRounds(),
                Math.max(ConfigDefaults.DEFAULT_CODEX_REVIEW_EXTENDED_MAX_ROUNDS, maxRounds));
        if (extendedMaxRounds < maxRounds) {
            throw new ConfigException(
                    "config_value_error",
                    "%s (%d) must be at least %s (%d)"
                            .formatted(
                                    EffectiveConfig.CodexReviewConfig.EXTENDED_MAX_ROUNDS_PATH,
                                    extendedMaxRounds,
                                    EffectiveConfig.CodexReviewConfig.MAX_ROUNDS_PATH,
                                    maxRounds));
        }
        return new EffectiveConfig.CodexReviewConfig(
                maxRounds,
                extendedMaxRounds,
                millis(
                        typedWorkflow.repositoryCodexReviewTimeoutMs(),
                        EffectiveConfig.CodexReviewConfig.TIMEOUT_MS_PATH,
                        ConfigDefaults.DEFAULT_CODEX_REVIEW_TIMEOUT_MS),
                codexReviewToken(repository, EffectiveConfig.CodexReviewConfig.MODEL_KEY),
                codexReviewToken(repository, EffectiveConfig.CodexReviewConfig.REASONING_EFFORT_KEY));
    }

    /// Reads an optional reviewer model or reasoning effort; blank means "use the workflow's own".
    private static @Nullable String codexReviewToken(Map<String, Object> repository, String key) {
        String value = optionalString(repository, key);
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        if (!EffectiveConfig.CodexReviewConfig.commandToken(stripped)) {
            throw new ConfigException(
                    "config_value_error",
                    "repository." + key + " must be " + EffectiveConfig.CodexReviewConfig.COMMAND_TOKEN_DESCRIPTION
                            + ", or blank to use the workflow's codex setting");
        }
        return stripped;
    }

    private Path optionalLowerPriorityRepositoryPath(Path workflowDirectory, Map<String, Object> repository) {
        try {
            return optionalRepositoryPath(workflowDirectory, repository);
        } catch (ConfigException ignored) {
            // The URL remains the selected source. An unusable lower-priority path cannot be a
            // checkout candidate and retains the existing URL-over-path compatibility behavior.
            return null;
        }
    }

    private Secret secret(
            Path workflowDirectory, Map<String, Object> root, String key, String displayName, String defaultEnv) {
        String configured = string(root, key, "$" + defaultEnv);
        return EnvironmentReferences.referenceName(configured)
                .map(this::environmentSecret)
                .orElseGet(() -> configuredSecret(workflowDirectory, displayName, configured));
    }

    private Secret environmentSecret(String name) {
        return environment
                .lookup(name)
                .map(Secret::fromEnvironment)
                .orElseGet(() -> new Secret(null, null, null, name));
    }

    private Secret configuredSecret(Path workflowDirectory, String displayName, @Nullable String configured) {
        return secretFile(workflowDirectory, displayName, configured)
                .map(path -> new Secret(fileSecret(displayName, path), null, path, null))
                .orElseGet(() -> new Secret(configured, null, null, null));
    }

    /// The file that a `file:` credential setting names, or empty for any other value. Fails like
    /// startup when its path variable is unset. Diagnostics calls this too, so the token that a
    /// failed start prints for the path maps back to the same path. Does not read the file.
    public Optional<Path> secretFile(Path workflowDirectory, String displayName, @Nullable String configured) {
        if (configured == null || !namesSecretFile(configured)) {
            return Optional.empty();
        }
        return Optional.of(pathFailingOnMissingVariable(
                workflowDirectory, displayName + " secret file", configured.substring(FILE_SECRET_PREFIX.length())));
    }

    /// Whether a credential setting names a file instead of holding the credential or a variable.
    public static boolean namesSecretFile(String configured) {
        return configured.startsWith(FILE_SECRET_PREFIX);
    }

    private CredentialSources credentialSources(Path workflow, Secret... secrets) {
        Set<Path> files = new HashSet<>(environment.files());
        files.add(workflow);
        Set<String> variables = new HashSet<>(Set.of(TrelloEnvironment.API_KEY, TrelloEnvironment.API_TOKEN));
        for (Secret secret : secrets) {
            if (secret.file() != null) {
                files.add(secret.file());
            }
            if (secret.environmentVariable() != null) {
                variables.add(secret.environmentVariable());
            }
        }
        return new CredentialSources(files, variables);
    }

    /// The credentials an environment source supplied, which the endpoint binding covers. A literal
    /// or `file:` value came from the workflow itself, so the workflow's endpoint is its endpoint.
    private static List<EnvironmentValue> environmentCredentials(Secret apiKey, Secret apiToken) {
        return Stream.of(apiKey.environmentValue(), apiToken.environmentValue())
                .flatMap(Optional::stream)
                .toList();
    }

    /// A resolved `tracker.api_key` or `tracker.api_token`, with the environment value behind it
    /// when the setting referenced one.
    private record Secret(
            @Nullable String value,
            @Nullable EnvironmentValue origin,
            @Nullable Path file,
            @Nullable String environmentVariable) {
        static Secret fromEnvironment(EnvironmentValue value) {
            return new Secret(value.value(), value, null, value.name());
        }

        Optional<EnvironmentValue> environmentValue() {
            return Optional.ofNullable(origin);
        }
    }

    private String environmentValueOrDefault(String environmentName, String defaultValue) {
        return environmentValue(environmentName).orElse(defaultValue);
    }

    private Optional<String> environmentValue(String environmentName) {
        return environmentResolver.apply(environmentName);
    }

    private String fileSecret(String displayName, Path secretPath) {
        try {
            long size = secretFiles.size(secretPath);
            if (size > MAX_SECRET_BYTES) {
                throw secretFileTooLarge(displayName, secretPath);
            }
            try (InputStream input = secretFiles.newInputStream(secretPath)) {
                // Metadata can understate content, including devices, pipes, and growing files.
                byte[] content = input.readNBytes(MAX_SECRET_BYTES + 1);
                if (content.length > MAX_SECRET_BYTES) {
                    throw secretFileTooLarge(displayName, secretPath);
                }
                String value =
                        UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
                return stripTrailingLineBreaks(value);
            }
        } catch (IOException e) {
            throw new ConfigException(
                    "secret_file_read_error", displayName + " secret file cannot be read: " + secretPath, e);
        }
    }

    private static ConfigException secretFileTooLarge(String displayName, Path secretPath) {
        return new ConfigException("secret_file_too_large", displayName + " secret file is too large: " + secretPath);
    }

    private static String stripTrailingLineBreaks(String value) {
        return LINE_BREAK.trimTrailingFrom(value);
    }

    private static void validateEndpoint(String endpoint) {
        if (blank(endpoint)) {
            throw new ConfigException("invalid_tracker_endpoint", "tracker.endpoint must not be blank");
        }
        URI uri;
        try {
            uri = new URI(endpoint);
        } catch (URISyntaxException e) {
            throw new ConfigException("invalid_tracker_endpoint", "tracker.endpoint must be a valid http(s) URL", e);
        }
        // Scheme comparison is case-insensitive like TrelloApiEndpoint.normalize on the setup
        // side, so a workflow endpoint accepted during setup cannot fail here over letter case.
        String scheme = uri.getScheme() == null ? null : uri.getScheme().toLowerCase(Locale.ROOT);
        boolean httpScheme = "http".equals(scheme) || "https".equals(scheme);
        boolean hasHost = uri.getHost() != null;
        if (!httpScheme || !hasHost) {
            throw new ConfigException(
                    "invalid_tracker_endpoint", "tracker.endpoint must be an absolute http(s) URL with a host");
        }
    }

    private static Duration positiveMillis(WorkflowIntegerSetting setting, String key, long defaultValue) {
        Duration value = millis(setting, key, defaultValue);
        if (value.isZero()) {
            throw new ConfigException("config_value_error", key + " must be positive");
        }
        return value;
    }

    private static Duration millis(WorkflowIntegerSetting setting, String key, long defaultValue) {
        int value = integer(setting, (int) defaultValue);
        if (value < 0) {
            throw new ConfigException("config_value_error", key + " must be non-negative");
        }
        return Duration.ofMillis(value);
    }

    private static int integer(WorkflowIntegerSetting setting, int defaultValue) {
        setting.finding().filter(WorkflowConfigFinding::strict).ifPresent(finding -> {
            throw new ConfigException("config_value_error", finding.message());
        });
        return setting.value().orElse(defaultValue);
    }

    private static OptionalInt optionalInt(WorkflowIntegerSetting setting) {
        setting.finding().filter(WorkflowConfigFinding::strict).ifPresent(finding -> {
            throw new ConfigException("config_value_error", finding.message());
        });
        return setting.value().map(OptionalInt::of).orElseGet(OptionalInt::empty);
    }

    private static boolean bool(Map<String, Object> root, String key, boolean defaultValue) {
        Object value = root.get(key);
        return value == null ? defaultValue : Boolean.parseBoolean(value.toString());
    }

    @SuppressWarnings("unchecked")
    private static List<String> list(Map<String, Object> root, String key, List<String> defaultValue) {
        Object value = root.get(key);
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof List<?> list) {
            // YAML turns an empty list item such as "- " into null. List.contains(null) throws for
            // immutable lists, so the check streams instead.
            if (list.stream().anyMatch(Objects::isNull)) {
                throw new ConfigException("config_type_error", key + " must not contain empty items");
            }
            return list.stream().map(Object::toString).toList();
        }
        return List.of(value.toString());
    }

    private static List<String> normalizedList(Map<String, Object> root, String key, List<String> defaultValue) {
        return list(root, key, defaultValue).stream().map(StateNames::normalize).toList();
    }

    private List<Path> additionalWritableRoots(Path workflowDirectory, Map<String, Object> codex) {
        Stream<Path> configuredRoots = list(codex, "additional_writable_roots", List.of()).stream()
                .map(value ->
                        pathFailingOnMissingVariable(workflowDirectory, "codex.additional_writable_roots", value));
        Stream<Path> environmentRoots = environmentValue(ADDITIONAL_WRITABLE_ROOTS_ENVIRONMENT).stream()
                .flatMap(PATH_SEPARATOR::splitToStream)
                .map(String::trim)
                .filter(value -> !value.isBlank())
                .map(value ->
                        pathFailingOnMissingVariable(workflowDirectory, ADDITIONAL_WRITABLE_ROOTS_ENVIRONMENT, value));
        return Stream.concat(configuredRoots, environmentRoots).distinct().toList();
    }

    /// Fails on an unset or blank leading variable instead of creating a literal `$NAME` directory;
    /// see docs/adr/0112-fail-path-settings-on-missing-environment-variables.md.
    private Path pathFailingOnMissingVariable(Path workflowDirectory, String setting, String value) {
        return absolutePath(
                workflowDirectory,
                setting,
                expandPath(value, environmentName -> Optional.of(requiredPathVariable(setting, environmentName))));
    }

    private String requiredPathVariable(String setting, String environmentName) {
        return nonBlankEnvironmentValue(environmentName)
                .orElseThrow(() -> new ConfigException(
                        "missing_path_environment_variable",
                        setting + MISSING_PATH_ENVIRONMENT_MARKER + environmentName));
    }

    private static Path absolutePath(Path workflowDirectory, String setting, String expanded) {
        Path path;
        try {
            path = Path.of(expanded);
        } catch (InvalidPathException e) {
            throw new ConfigException("config_value_error", setting + " must be a valid local path", e);
        }
        if (!path.isAbsolute()) {
            path = workflowDirectory.resolve(path);
        }
        return path.toAbsolutePath().normalize();
    }

    private Path optionalRepositoryPath(Path workflowDirectory, Map<String, Object> repository) {
        String resolved = optionalEnvironmentPathValue(optionalString(repository, "default_path"));
        Path path = resolved == null
                ? null
                : absolutePath(workflowDirectory, "repository.default_path", expandPath(resolved));
        if (path != null && !EffectiveConfig.RepositoryConfig.usableDefaultPath(path)) {
            throw new ConfigException(
                    "config_value_error",
                    "repository.default_path must not contain control characters or line separators");
        }
        return path;
    }

    private String optionalEnvironmentPathValue(String configured) {
        if (configured == null) {
            return null;
        }
        // ADR 0058 makes a missing or blank variable leave this optional path absent.
        return EnvironmentReferences.pathValue(configured)
                .resolve(this::nonBlankEnvironmentValue)
                .orElse(null);
    }

    private Optional<String> nonBlankEnvironmentValue(String environmentName) {
        return environmentValue(environmentName).filter(value -> !blank(value));
    }

    public static String expandPath(String value, Function<String, Optional<String>> environmentResolver) {
        String homeExpanded = value.startsWith("~/") ? System.getProperty("user.home") + value.substring(1) : value;
        return EnvironmentReferences.pathValue(homeExpanded)
                .resolve(environmentResolver)
                .orElse(homeExpanded);
    }

    private String expandPath(String value) {
        return expandPath(value, this::environmentValue);
    }

    private static String systemTempRoot() {
        return Path.of(System.getProperty("java.io.tmpdir"), "symphony_workspaces")
                .toString();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /// Reads the files behind `file:` secret references.
    public interface SecretFiles {
        SecretFiles HOST = new SecretFiles() {
            @Override
            public long size(Path path) throws IOException {
                return Files.size(path);
            }

            @Override
            public InputStream newInputStream(Path path) throws IOException {
                return Files.newInputStream(path);
            }
        };

        long size(Path path) throws IOException;

        /// Opens a secret stream that the resolver owns and closes after its bounded read.
        InputStream newInputStream(Path path) throws IOException;
    }
}
