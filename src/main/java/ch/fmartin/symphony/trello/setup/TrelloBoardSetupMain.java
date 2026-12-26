package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.SetupCliOptionNames.STATE_HOME;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.CONFIG_DIR_ENV;

import ch.fmartin.symphony.trello.CliExitCodes;
import ch.fmartin.symphony.trello.TrelloEnvironment;
import ch.fmartin.symphony.trello.config.LocalEnvironment;
import ch.fmartin.symphony.trello.setup.SetupDiagnosticReporter.DiagnosticsRequest;
import ch.fmartin.symphony.trello.setup.TrelloBoardSetup.GitHubIntegration;
import ch.fmartin.symphony.trello.setup.TrelloBoardSetup.ImportBoardRequest;
import ch.fmartin.symphony.trello.setup.TrelloBoardSetup.NewBoardRequest;
import ch.fmartin.symphony.trello.setup.TrelloBoardSetup.TrelloCredentials;
import ch.fmartin.symphony.trello.setup.TrelloBoardSetup.WorkspaceListRequest;
import ch.fmartin.symphony.trello.telemetry.TelemetryService;
import ch.fmartin.symphony.trello.time.ApplicationClock;
import ch.fmartin.symphony.trello.tracker.TrelloListRoles;
import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Stack;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import picocli.CommandLine;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.IParameterPreprocessor;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.ArgSpec;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.databind.json.JsonMapper;

@Command(
        name = "symphony-trello",
        description = "Set up and run Symphony for Trello.",
        mixinStandardHelpOptions = true,
        versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
        subcommands = {
            TrelloBoardSetupMain.NewBoardCommand.class,
            TrelloBoardSetupMain.ImportBoardCommand.class,
            TrelloBoardSetupMain.ListWorkspacesCommand.class,
            TrelloBoardSetupMain.StartCommand.class,
            TrelloBoardSetupMain.StopCommand.class,
            TrelloBoardSetupMain.DisconnectCommand.class,
            TrelloBoardSetupMain.StatusCommand.class,
            TrelloBoardSetupMain.LogsCommand.class,
            TrelloBoardSetupMain.DiagnosticsCommand.class,
            TrelloBoardSetupMain.MigrateWorkflowsCommand.class,
            TrelloBoardSetupMain.TutorialCommand.class,
            TrelloBoardSetupMain.CardCommand.class,
            TrelloBoardSetupMain.TelemetryCommand.class
        })
public final class TrelloBoardSetupMain implements Callable<Integer> {
    private static final String CONFIG_DIR_PROPERTY = "symphony.trello.config.dir";
    private static final String CLI_COMMAND_PROPERTY = "symphony.trello.command";

    private final TrelloBoardSetupService boardSetup;
    private final LocalWorkerManager workerManager;
    private final CardCommandRunner cardCommands;
    private final BufferedReader input;
    private final PrintStream out;
    private final PrintStream err;

    @Spec
    CommandSpec spec;

    TrelloBoardSetupMain(
            TrelloBoardSetupService boardSetup,
            LocalWorkerManager workerManager,
            CardCommandRunner cardCommands,
            BufferedReader input,
            PrintStream out,
            PrintStream err) {
        this.boardSetup = boardSetup;
        this.workerManager = workerManager;
        this.cardCommands = cardCommands;
        this.input = input;
        this.out = out;
        this.err = err;
    }

    public static void main(String... args) {
        SystemConsole.enableLineEditing();
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        var json = new JsonMapper();
        return runWithSelectionDefaults(
                args, out, err, () -> new CodexModelDefaultsResolver(json).resolveSelectionDefaults());
    }

    static int run(
            String[] args, PrintStream out, PrintStream err, TrelloBoardSetup.CodexModelDefaults codexModelDefaults) {
        return runWithSelectionDefaults(args, out, err, () -> codexModelSelectionDefaults(codexModelDefaults));
    }

    static int run(
            String[] args,
            PrintStream out,
            PrintStream err,
            TrelloBoardSetup.CodexModelDefaults codexModelDefaults,
            Map<String, String> properties) {
        return SetupSystemProperties.withLookup(properties::get, () -> run(args, out, err, codexModelDefaults));
    }

    static int run(
            String[] args,
            PrintStream out,
            PrintStream err,
            Supplier<TrelloBoardSetup.CodexModelDefaults> codexModelDefaults) {
        return runWithSelectionDefaults(args, out, err, () -> CodexModelSelectionDefaults.of(codexModelDefaults.get()));
    }

    private static int runWithSelectionDefaults(
            String[] args,
            PrintStream out,
            PrintStream err,
            Supplier<CodexModelSelectionDefaults> codexModelSelectionDefaults) {
        var json = new JsonMapper();
        var boardSetup = new TrelloBoardSetup(json, codexModelSelectionDefaults);
        var workerManager = new LocalWorkerManager(System.getenv());
        return run(
                args,
                new TrelloBoardSetupService(boardSetup, workerManager, System.getenv()),
                new LocalSetup(boardSetup, new ProcessCommandRunner()),
                workerManager,
                out,
                err);
    }

    private static CodexModelSelectionDefaults codexModelSelectionDefaults(
            TrelloBoardSetup.CodexModelDefaults codexModelDefaults) {
        return CodexModelSelectionDefaults.of(codexModelDefaults);
    }

    private static BufferedReader standardInputReader() {
        // System.in is process-owned. Picocli/setup commands borrow it and must not close it.
        return new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8)); // NOPMD - borrows System.in.
    }

    static int run(
            String[] args,
            TrelloBoardSetupService boardSetup,
            LocalSetup localSetup,
            LocalWorkerManager workerManager,
            PrintStream out,
            PrintStream err) {
        return run(args, boardSetup, localSetup, workerManager, new CardHelperClient(System.getenv()), out, err);
    }

    static int run(
            String[] args,
            TrelloBoardSetupService boardSetup,
            LocalSetup localSetup,
            LocalWorkerManager workerManager,
            CardCommandRunner cardCommands,
            PrintStream out,
            PrintStream err) {
        String[] effectiveArgs = InstalledCliDefaults.apply(args, System.getenv());
        BufferedReader input = standardInputReader(); // NOPMD - System.in is process-owned.
        CommandLine commandLine = new CommandLine(
                        new TrelloBoardSetupMain(boardSetup, workerManager, cardCommands, input, out, err))
                .addSubcommand(
                        "setup-local", new SetupLocalCommandFactory.SetupLocalCommand(localSetup, input, out, err))
                .addSubcommand(
                        CardHelperCommands.COMMAND,
                        new CardHelperCommands(new CardHelperManager(), System.getenv(), out))
                .setOut(new PrintWriter(out, true, StandardCharsets.UTF_8))
                .setErr(new PrintWriter(err, true, StandardCharsets.UTF_8))
                .setExecutionExceptionHandler((exception, ignored, parseResult) -> {
                    SetupLocalCommandFactory.printExecutionFailure(err, exception, errorCode(exception));
                    if (!(exception instanceof ParameterException)) {
                        SetupDiagnosticReporter.reportFailure(exception, effectiveArgs, input, out, err);
                    }
                    return exitCode(errorCode(exception));
                })
                .setParameterExceptionHandler(SetupLocalCommandFactory.usageErrors());
        SetupLocalCommandFactory.hideUnsupportedSubcommandOptions(
                commandLine.getSubcommands().get("setup-local"));
        return commandLine.execute(effectiveArgs);
    }

    @Override
    public Integer call() {
        spec.commandLine().usage(out);
        return 0;
    }

    private static String errorCode(Exception e) {
        return e instanceof TrelloBoardSetupException setupException
                ? setupException.code()
                : "setup_invalid_arguments";
    }

    private static int exitCode(String errorCode) {
        return CardHelperProtocol.START_FAILED_CODE.equals(errorCode)
                ? CliExitCodes.CARD_HELPER_NOT_STARTED
                : CliExitCodes.SETUP_FAILURE;
    }

    static final class ProjectVersion implements CommandLine.IVersionProvider {
        @Override
        public String[] getVersion() {
            return new String[] {"symphony-trello " + SymphonyVersion.currentText()};
        }
    }

    @Command(
            name = "new-board",
            description = "Create the recommended Trello board and workflow.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class NewBoardCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Mixin
        BoardSetupOptions options = new BoardSetupOptions();

        @Option(names = "--name", required = true, description = "Trello board name to create.")
        String boardName;

        @Option(names = "--workspace-id", description = "Trello Workspace id for the new board.")
        String workspaceId;

        @Override
        public Integer call() throws IOException {
            try {
                CliInputValidation.rejectBlankText("--name", boardName);
                CliInputValidation.rejectBlankText("--workspace-id", workspaceId);
                CliInputValidation.rejectControlCharacters("--name", boardName);
                CliInputValidation.rejectControlCharacters("--workspace-id", workspaceId);
                CliInputValidation.rejectWorkspaceIdReference("--workspace-id", workspaceId);
                options.validateCliPaths();
                options.validateRuntimeEnvTarget();
                if (options.workflowPathExplicit) {
                    parent.boardSetup.preflightWorkflowWrite(options.workflowPath, options.force);
                }
                parent.boardSetup.preflightConnectedBoardManifest(
                        options.manifestPath(parent.boardSetup.environment()));
                try (var _ = parent.boardSetup.connectionTransaction(
                        options.manifestPath(parent.boardSetup.environment()))) {
                    parent.boardSetup.preflightRequestedServerPort(
                            options.serverPort,
                            options.workflowPath,
                            options.force,
                            options.manifestPath(parent.boardSetup.environment()));
                    NewBoardRequest request = options.newBoardRequest(
                            boardName, workspaceId, parent.boardSetup.repositoryDefaults(options));
                    parent.boardSetup.prepareTelemetry(
                            options.manifestPath(parent.boardSetup.environment()),
                            options.workspaceRoot,
                            options.runtimeEnvPath(),
                            parent.out);
                    TrelloBoardSetup.NewBoardResult result = parent.boardSetup.createRecommendedBoard(request, options);
                    options.persistRuntimeCredentials(parent.input, parent.out, parent.err);
                    parent.boardSetup.persistConnectedBoard(
                            result,
                            options.runtimeEnvPath(),
                            options.workspaceRoot,
                            options.gitHubIntegration(),
                            options.manifestPath(parent.boardSetup.environment()),
                            parent.out);
                    printNewBoardResult(parent.out, result, options.runtimeEnvPath(), request.repositoryDefaults());
                    return 0;
                }
            } catch (TrelloBoardSetupException exception) {
                throw options.withRuntimeEnvHint(exception);
            }
        }
    }

    @Command(
            name = "import-board",
            description = "Create a workflow for an existing Trello board.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class ImportBoardCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Mixin
        BoardSetupOptions options = new BoardSetupOptions();

        @Option(names = "--board", required = true, description = "Trello board URL, short link, or id.")
        String boardId;

        @Option(
                names = "--active",
                description = "Queued-work Trello list name. Repeat for multiple lists.",
                preprocessor = AttachedListSelectorPreprocessor.class)
        List<String> activeStates = new ArrayList<>();

        @Option(
                names = "--terminal",
                description = "Terminal Trello list name. Repeat for multiple lists.",
                preprocessor = AttachedListSelectorPreprocessor.class)
        List<String> terminalStates = new ArrayList<>();

        @Option(
                names = "--in-progress",
                description = "In-progress Trello list name.",
                preprocessor = AttachedListSelectorPreprocessor.class)
        String inProgressState;

        @Option(names = "--no-in-progress", description = "Do not configure an in-progress list.")
        boolean noInProgress;

        @Option(
                names = "--blocked",
                description = "Blocked Trello list name.",
                preprocessor = AttachedListSelectorPreprocessor.class)
        String blockedState;

        @Spec
        CommandSpec spec;

        @Override
        public Integer call() throws IOException {
            if (noInProgress && inProgressState != null) {
                throw new ParameterException(spec.commandLine(), "--in-progress cannot be used with --no-in-progress.");
            }
            try {
                CliInputValidation.rejectBlankText("--board", boardId);
                CliInputValidation.rejectControlCharacters("--board", boardId);
                CliInputValidation.rejectBlankTextValues("--active", activeStates);
                CliInputValidation.rejectBlankTextValues("--terminal", terminalStates);
                CliInputValidation.rejectBlankText("--in-progress", inProgressState);
                CliInputValidation.rejectBlankText("--blocked", blockedState);
                CliInputValidation.rejectControlCharactersInTextValues("--active", activeStates);
                CliInputValidation.rejectControlCharactersInTextValues("--terminal", terminalStates);
                CliInputValidation.rejectControlCharacters("--in-progress", inProgressState);
                CliInputValidation.rejectControlCharacters("--blocked", blockedState);
                options.validateCliPaths();
                options.validateRuntimeEnvTarget();
                parent.boardSetup.preflightWorkflowWrite(options.workflowPath, options.force);
                parent.boardSetup.preflightConnectedBoardManifest(
                        options.manifestPath(parent.boardSetup.environment()));
                try (var _ = parent.boardSetup.connectionTransaction(
                        options.manifestPath(parent.boardSetup.environment()))) {
                    parent.boardSetup.preflightRequestedServerPort(
                            options.serverPort,
                            options.workflowPath,
                            options.force,
                            options.manifestPath(parent.boardSetup.environment()));
                    ImportBoardRequest request = options.importBoardRequest(
                            TrelloBoardIds.parseImportBoardSelector(boardId),
                            activeStates,
                            terminalStates,
                            inProgressState,
                            !noInProgress && inProgressState == null,
                            blockedState,
                            parent.boardSetup.repositoryDefaults(options));
                    parent.boardSetup.prepareTelemetry(
                            options.manifestPath(parent.boardSetup.environment()),
                            options.workspaceRoot,
                            options.runtimeEnvPath(),
                            parent.out);
                    TrelloBoardSetup.ImportBoardResult result = parent.boardSetup.importExistingBoard(request, options);
                    options.persistRuntimeCredentials(parent.input, parent.out, parent.err);
                    parent.boardSetup.persistConnectedBoard(
                            result,
                            options.runtimeEnvPath(),
                            options.workspaceRoot,
                            options.gitHubIntegration(),
                            options.manifestPath(parent.boardSetup.environment()),
                            parent.out);
                    printImportBoardResult(parent.out, result, options.runtimeEnvPath(), request.repositoryDefaults());
                    return 0;
                }
            } catch (TrelloBoardSetupException exception) {
                throw options.withRuntimeEnvHint(exception);
            }
        }
    }

    @Command(
            name = "list-workspaces",
            description = "List Trello Workspaces visible to the token.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class ListWorkspacesCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Mixin
        TrelloAuthOptions auth = new TrelloAuthOptions();

        @Option(names = "--endpoint", description = "Trello API endpoint.")
        URI endpoint = TrelloBoardSetup.DEFAULT_ENDPOINT;

        @Option(names = "--env", description = "Dotenv file with Trello credentials. Defaults to the installed .env.")
        Optional<Path> envPath = Optional.empty();

        @Option(
                names = "--config-dir",
                description = "Directory whose .env file provides Trello credentials. --env wins when both are set.")
        Optional<Path> configDir = Optional.empty();

        @Override
        public Integer call() {
            Path dotenv = credentialDotenv(envPath, configDir);
            URI normalizedEndpoint = TrelloApiEndpoint.normalize(endpoint);
            parent.boardSetup.listWorkspaces(
                    new WorkspaceListRequest(normalizedEndpoint, credentialsFrom(auth, dotenv, normalizedEndpoint)),
                    parent.out);
            return 0;
        }
    }

    /// Validates `--env` and `--config-dir` and returns the dotenv file with the Trello credentials:
    /// `--env` first, then the `.env` file in `--config-dir`, then the installed `.env`.
    private static Path credentialDotenv(Optional<Path> envPath, Optional<Path> configDir) {
        TrelloCredentialStore.validateEnvPathOption(envPath);
        CliInputValidation.rejectBlankPath("--config-dir", configDir, "--config-dir must not be empty.");
        CliInputValidation.rejectControlCharacters("--config-dir", configDir);
        CliInputValidation.rejectExistingNonDirectoryPath("--config-dir", configDir);
        return envPath.or(() -> configDir.map(dir -> dir.resolve(".env")))
                .map(path -> path.toAbsolutePath().normalize())
                .orElseGet(LocalEnvironment::defaultDotenv);
    }

    /// Reads the Trello credentials for a command that sends them to `endpoint`. A
    /// missing-credentials error names the dotenv file to fill in.
    private static TrelloCredentials credentialsFrom(TrelloAuthOptions auth, Path dotenv, URI endpoint) {
        try {
            return auth.credentials(dotenv, endpoint);
        } catch (TrelloBoardSetupException exception) {
            throw withCredentialEnvHint(exception, dotenv);
        }
    }

    private static TrelloBoardSetupException withCredentialEnvHint(TrelloBoardSetupException exception, Path dotenv) {
        return switch (exception.code()) {
            case "setup_missing_api_key", "setup_missing_api_token", "setup_missing_trello_credentials" ->
                exception.withDotenvPath(dotenv);
            default -> exception;
        };
    }

    @Command(
            name = "start",
            description = "Start managed local Symphony workers.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class StartCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Mixin
        LifecycleOptions options = new LifecycleOptions();

        @Option(names = "--env", description = "Dotenv file with Trello credentials for this worker.")
        Optional<Path> envPath = Optional.empty();

        @Option(names = "--all", description = "Start all connected Trello boards from the connected-board manifest.")
        boolean all;

        @Override
        public Integer call() throws Exception {
            options.validateCliPaths();
            TrelloCredentialStore.validateEnvPathOption(envPath);
            return parent.workerManager.start(
                    new StartWorkerRequest(
                            options.board,
                            options.workflow,
                            envPath,
                            options.appHome,
                            options.configDir,
                            options.workspaceRoot,
                            options.stateHome,
                            all),
                    parent.out);
        }
    }

    @Command(
            name = "stop",
            description = "Stop managed local Symphony workers.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class StopCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Mixin
        LifecycleOptions options = new LifecycleOptions();

        @Override
        public Integer call() throws Exception {
            options.validateCliPaths();
            return parent.workerManager.stop(
                    new StopWorkerRequest(
                            options.board,
                            options.workflow,
                            options.appHome,
                            options.configDir,
                            options.workspaceRoot,
                            options.stateHome),
                    parent.out);
        }
    }

    @Command(
            name = "disconnect",
            description = "Stop a board worker and remove its local connection.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class DisconnectCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Mixin
        LifecycleOptions options = new LifecycleOptions();

        @Override
        public Integer call() throws IOException {
            options.validateCliPaths();
            return parent.workerManager.disconnect(
                    new StopWorkerRequest(
                            options.board,
                            options.workflow,
                            options.appHome,
                            options.configDir,
                            options.workspaceRoot,
                            options.stateHome),
                    parent.out);
        }
    }

    @Command(
            name = "status",
            description = "Show the current runtime state of selected Symphony workflows.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class StatusCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Mixin
        LifecycleOptions options = new LifecycleOptions();

        @Override
        public Integer call() throws Exception {
            options.validateCliPaths();
            return parent.workerManager.status(
                    new WorkerStatusRequest(
                            options.board,
                            options.workflow,
                            options.appHome,
                            options.configDir,
                            options.workspaceRoot,
                            options.stateHome),
                    parent.out);
        }
    }

    @Command(
            name = "logs",
            description = "Show managed local Symphony worker logs.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class LogsCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Mixin
        LifecycleOptions options = new LifecycleOptions();

        @Option(names = "--follow", description = "Keep streaming appended log lines.")
        boolean follow;

        @Override
        public Integer call() throws Exception {
            options.validateCliPaths();
            return parent.workerManager.logs(
                    new WorkerLogsRequest(
                            options.board,
                            options.workflow,
                            follow,
                            options.appHome,
                            options.configDir,
                            options.workspaceRoot,
                            options.stateHome),
                    parent.out);
        }
    }

    @Command(
            name = "migrate-workflows",
            description = {
                "Check generated workflow bodies after a Symphony update or supported downgrade.",
                "Shows each workflow's classification and asks before replacing a generated body.",
                "Without a terminal or with --non-interactive, it only reports."
            },
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class MigrateWorkflowsCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @ArgGroup(exclusive = true, multiplicity = "0..1")
        MigrationSelector selector = new MigrationSelector();

        @Option(names = "--config-dir", description = "Directory for local .env, workflows, and board manifest.")
        Optional<Path> configDir = Optional.empty();

        @Option(names = "--dry-run", description = "Show classifications and planned actions without writing files.")
        boolean dryRun;

        @Option(names = "--non-interactive", description = "Report only; never ask and never change a workflow.")
        boolean nonInteractive;

        @Option(
                names = "--from-version",
                description = "Symphony version that was installed before this update; installers pass it.")
        Optional<String> fromVersion = Optional.empty();

        @Option(
                names = "--mark-migrated",
                description = "Record a manually migrated workflow as current, so later updates compare against"
                        + " the body this version generates.")
        boolean markMigrated;

        @Override
        public Integer call() throws IOException {
            CliInputValidation.rejectBlankBoardSelector(selector.board);
            CliInputValidation.rejectBlankWorkflowSelector(selector.workflow);
            CliInputValidation.rejectControlCharactersInText("--board", selector.board);
            CliInputValidation.rejectControlCharacters("--workflow", selector.workflow);
            CliInputValidation.rejectBlankPath("--config-dir", configDir, "--config-dir must not be empty.");
            CliInputValidation.rejectControlCharacters("--config-dir", configDir);
            CliInputValidation.rejectControlCharactersInText("--from-version", fromVersion);
            Path resolvedConfigDir = LocalWorkerPaths.from(
                            Optional.empty(),
                            configDir,
                            Optional.empty(),
                            Optional.empty(),
                            parent.boardSetup.environment())
                    .configDir();
            var migration = new WorkflowBodyMigration(
                    SymphonyVersion.currentText(),
                    new WorkflowBodyWriter(ApplicationClock.systemUtc()),
                    shellCommand(installedCliCommand()),
                    TrelloBoardSetupMain::shellQuote);
            return migration.run(
                    new WorkflowMigrationRequest(
                            resolvedConfigDir,
                            selector.board,
                            selector.workflow,
                            dryRun,
                            nonInteractive
                                    || !Optional.ofNullable(SystemConsole.current())
                                            .map(Console::isTerminal)
                                            .orElse(false),
                            fromVersion,
                            markMigrated),
                    new StreamTerminal(parent.input, parent.out, parent.err));
        }
    }

    static final class MigrationSelector {
        @Option(names = "--board", description = "Connected Trello board name, id, or short link.")
        Optional<String> board = Optional.empty();

        @Option(names = "--workflow", description = "Connected or explicitly configured workflow file to check.")
        Optional<Path> workflow = Optional.empty();
    }

    @Command(
            name = "diagnostics",
            description = "Print sanitized diagnostics for issue reports.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class DiagnosticsCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Mixin
        DiagnosticsOptions options = new DiagnosticsOptions();

        @Option(names = "--output", description = "Write diagnostics to this file instead of stdout.")
        Optional<Path> output = Optional.empty();

        @Option(names = "--json", description = "Write a JSON object containing the sanitized diagnostics.")
        boolean json;

        @Option(
                names = "--deep",
                description = "Run deeper public-safe diagnostics, including Codex and GitHub auth-status commands.")
        boolean deep;

        @Option(
                names = "--show-private-context",
                description = "Show private Trello identifiers, URLs, and local paths for local troubleshooting.")
        boolean privateContext;

        @Option(names = "--lookup", description = "Resolve one diagnostics token. Requires --show-private-context.")
        Optional<String> lookup = Optional.empty();

        @Spec
        CommandSpec spec;

        @Override
        public Integer call() throws Exception {
            options.validateCliPaths();
            CliInputValidation.rejectControlCharacters("--output", output);
            CliInputValidation.rejectDashOutputFile(output);
            CliInputValidation.rejectStandardStreamOutputFile(output);
            CliInputValidation.rejectNonRegularOutputFile(output);
            rejectLookupWithoutPrivateContext();
            var reporter = new SetupDiagnosticReporter(System.getenv(), new ProcessCommandRunner());
            var request = new DiagnosticsRequest(
                    options.board(),
                    output,
                    json,
                    deep,
                    options.appHome,
                    options.configDir,
                    options.workspaceRoot,
                    options.stateHome,
                    options.manifest,
                    options.workflow(),
                    lookup);
            String report = reporter.renderReport(request, privateContext);
            String body = json ? jsonReport(report) : report;
            output.ifPresentOrElse(path -> writeOutputFile(path, body), () -> printDiagnostics(body));
            return 0;
        }

        private void rejectLookupWithoutPrivateContext() {
            if (lookup.isPresent() && !privateContext) {
                throw new ParameterException(spec.commandLine(), "--lookup requires --show-private-context.");
            }
        }

        private void writeOutputFile(Path path, String body) {
            try {
                writeOutput(path, body);
            } catch (IOException e) {
                throw new ParameterException(
                        spec.commandLine(),
                        SetupFailureCauses.withCause("Could not write diagnostics output. Choose a writable file.", e),
                        e);
            }
            parent.out.println("Diagnostics written.");
            if (privateContext) {
                parent.out.println("Review it before sharing. It contains private diagnostics context.");
            } else {
                parent.out.println("Review it before sharing. It is intended to omit secrets and private context.");
            }
        }

        private void printDiagnostics(String body) {
            parent.out.print(body);
            if (!body.endsWith("\n")) {
                parent.out.println();
            }
        }

        private static String jsonReport(String report) throws IOException {
            return new JsonMapper().writeValueAsString(Map.of("format", "markdown", "report", report))
                    + System.lineSeparator();
        }

        private static void writeOutput(Path path, String body) throws IOException {
            Path absolute = path.toAbsolutePath().normalize();
            Path parent = absolute.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(absolute, body);
        }
    }

    @Command(
            name = GuidedTutorial.COMMAND,
            description = "Practice the Symphony card flow on a temporary Trello board.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class TutorialCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Mixin
        TrelloAuthOptions auth = new TrelloAuthOptions();

        @Option(names = "--endpoint", description = "Trello API endpoint.")
        URI endpoint = TrelloBoardSetup.DEFAULT_ENDPOINT;

        @Option(names = "--env", description = "Dotenv file with Trello credentials. Defaults to the installed .env.")
        Optional<Path> envPath = Optional.empty();

        @Option(
                names = "--config-dir",
                description = "Directory whose .env file and connected-board manifest the tutorial reads."
                        + " --env wins for credentials when both are set.")
        Optional<Path> configDir = Optional.empty();

        @Option(names = "--workspace-id", description = "Trello Workspace id for the temporary tutorial board.")
        Optional<String> workspaceId = Optional.empty();

        @Option(
                names = "--github",
                description = "Include the GitHub pull request part. Default: included when a connected board uses"
                        + " GitHub integration.")
        boolean github;

        @Option(names = "--no-github", description = "Leave out the GitHub pull request part.")
        boolean noGithub;

        @Option(
                names = "--no-cleanup",
                description = "Keep the temporary tutorial board at the end instead of offering to archive it.")
        boolean noCleanup;

        @Option(names = "--offer", description = "Ask before starting; skip when no terminal is attached.")
        boolean offer;

        @Spec
        CommandSpec spec;

        @Override
        public Integer call() throws IOException {
            if (offer && SystemConsole.current() == null) {
                return 0;
            }
            Terminal terminal = new StreamTerminal(parent.input, parent.out, parent.err);
            if (offer) {
                TutorialOffer.run(
                        terminal,
                        shellCommand(installedCliCommand()),
                        "Start the tutorial again with:",
                        () -> runTutorial(terminal));
            } else {
                runTutorial(terminal);
            }
            return 0;
        }

        private void runTutorial(Terminal terminal) throws IOException {
            if (github && noGithub) {
                throw new ParameterException(spec.commandLine(), "--github and --no-github cannot be used together.");
            }
            Path dotenv = credentialDotenv(envPath, configDir);
            CliInputValidation.rejectBlankText("--workspace-id", workspaceId);
            CliInputValidation.rejectControlCharactersInText("--workspace-id", workspaceId);
            CliInputValidation.rejectWorkspaceIdReference("--workspace-id", workspaceId);
            URI tutorialEndpoint = TrelloApiEndpoint.normalize(endpoint);
            TrelloCredentials credentials = credentialsFrom(auth, dotenv, tutorialEndpoint);
            var options = new GuidedTutorial.Options(
                    github || (!noGithub && connectedBoardUsesGithub()),
                    noCleanup ? GuidedTutorial.BoardCleanup.KEEP : GuidedTutorial.BoardCleanup.ARCHIVE_BY_DEFAULT,
                    workspaceId.map(String::strip),
                    shellCommand(installedCliCommand()));
            GuidedTutorial.forCli(tutorialEndpoint, credentials, terminal).run(options);
        }

        private boolean connectedBoardUsesGithub() throws IOException {
            Path manifest = configDir
                    .map(dir -> dir.toAbsolutePath().normalize().resolve(ConnectedBoardManifest.FILE_NAME))
                    .or(TrelloBoardSetupMain::configuredConfigDirManifestPath)
                    .orElseGet(() -> LocalWorkerPaths.defaultManifestPath(System.getenv()));
            return GuidedTutorial.connectedBoardUsesGithub(manifest);
        }
    }

    @Command(
            name = CardCommandRequest.COMMAND,
            description = {
                "List, show, create, move, comment on, and archive cards on a connected Trello board.",
                "Each command reads the board's Trello credentials itself and never prints them.",
                "Writes follow the trello_tools settings of the board's workflow."
            },
            footer = {
                "",
                "LIST accepts an open list name or a list role: " + TrelloListRoles.ROLE_NAMES + ".",
                "CARD accepts a Trello card id, a short link, or a https://trello.com/c/ URL.",
                "",
                "Examples:",
                "  symphony-trello card list --board \"Symphony Work Queue\"",
                "  symphony-trello card show abc12345 --json",
                "  symphony-trello card create --title \"Fix the login redirect\" --list Inbox",
                "  symphony-trello card move abc12345 --to human-review",
                "  symphony-trello card comment abc12345 --text \"Waiting for the API key.\"",
                "  symphony-trello card archive abc12345 --confirm-title \"Fix the login redirect\""
            },
            subcommands = {
                TrelloBoardSetupMain.CardListCommand.class,
                TrelloBoardSetupMain.CardShowCommand.class,
                TrelloBoardSetupMain.CardCreateCommand.class,
                TrelloBoardSetupMain.CardMoveCommand.class,
                TrelloBoardSetupMain.CardCommentCommand.class,
                TrelloBoardSetupMain.CardArchiveCommand.class
            },
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class CardCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Spec
        CommandSpec spec;

        @Override
        public Integer call() {
            spec.commandLine().usage(parent.out);
            return 0;
        }

        private int run(CardOptions options, CardCommandRequest.Operation operation) throws IOException {
            options.validate();
            return parent.cardCommands.run(
                    new CardCommandRequest(
                            options.board,
                            options.workflow,
                            options.configDir,
                            options.stateHome,
                            options.json,
                            operation),
                    parent.out);
        }
    }

    @Command(
            name = CardCommandRequest.LIST,
            description = "List the board's open lists with their roles and open cards.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class CardListCommand implements Callable<Integer> {
        @ParentCommand
        CardCommand card;

        @Mixin
        CardOptions options = new CardOptions();

        @Option(
                names = "--list",
                paramLabel = "LIST",
                description = "Show only this list, or every list with this role.")
        Optional<String> list = Optional.empty();

        @Override
        public Integer call() throws IOException {
            CliInputValidation.rejectBlankText("--list", list);
            return card.run(options, new CardCommandRequest.ListCards(list));
        }
    }

    @Command(
            name = CardCommandRequest.SHOW,
            description = "Show one card with its description, checklists, attachments, and recent comments.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class CardShowCommand implements Callable<Integer> {
        @ParentCommand
        CardCommand card;

        @Mixin
        CardOptions options = new CardOptions();

        @Mixin
        CardReference cardReference = new CardReference();

        @Override
        public Integer call() throws IOException {
            return card.run(options, new CardCommandRequest.ShowCard(cardReference.value));
        }
    }

    @Command(
            name = CardCommandRequest.CREATE,
            description = "Create a card at the bottom of a list.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class CardCreateCommand implements Callable<Integer> {
        @ParentCommand
        CardCommand card;

        @Mixin
        CardOptions options = new CardOptions();

        @Option(names = "--title", required = true, paramLabel = "TITLE", description = "One-line card title.")
        String title;

        @Option(
                names = "--description",
                paramLabel = "TEXT",
                description = "Card description in Markdown. Defaults to none.")
        String description = "";

        @Option(
                names = "--list",
                required = true,
                paramLabel = "LIST",
                description = "List name or list role for the new card.")
        String list;

        @Override
        public Integer call() throws IOException {
            CliInputValidation.rejectBlankText("--list", list);
            return card.run(options, new CardCommandRequest.CreateCard(title, description, list));
        }
    }

    @Command(
            name = CardCommandRequest.MOVE,
            description = "Move a card to a list that the workflow allows moves to.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class CardMoveCommand implements Callable<Integer> {
        @ParentCommand
        CardCommand card;

        @Mixin
        CardOptions options = new CardOptions();

        @Mixin
        CardReference cardReference = new CardReference();

        @Option(
                names = "--to",
                required = true,
                paramLabel = "LIST",
                description = "Destination list name or list role.")
        String to;

        @Override
        public Integer call() throws IOException {
            CliInputValidation.rejectBlankText("--to", to);
            return card.run(options, new CardCommandRequest.MoveCard(cardReference.value, to));
        }
    }

    @Command(
            name = CardCommandRequest.COMMENT,
            description = "Add a comment to a card. Symphony appends its attribution footer.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class CardCommentCommand implements Callable<Integer> {
        @ParentCommand
        CardCommand card;

        @Mixin
        CardOptions options = new CardOptions();

        @Mixin
        CardReference cardReference = new CardReference();

        @Option(names = "--text", required = true, paramLabel = "TEXT", description = "Comment text in Markdown.")
        String text;

        @Override
        public Integer call() throws IOException {
            return card.run(options, new CardCommandRequest.CommentOnCard(cardReference.value, text));
        }
    }

    @Command(
            name = CardCommandRequest.ARCHIVE,
            description = {
                "Archive a card. Trello keeps archived cards, and the board menu can restore them.",
                "Ask the person you work for before you archive a card, and pass the title they confirmed."
            },
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class CardArchiveCommand implements Callable<Integer> {
        @ParentCommand
        CardCommand card;

        @Mixin
        CardOptions options = new CardOptions();

        @Mixin
        CardReference cardReference = new CardReference();

        @Option(
                names = "--confirm-title",
                required = true,
                paramLabel = "TITLE",
                description = "The card title, exactly as the person you work for confirmed it.")
        String confirmTitle;

        @Override
        public Integer call() throws IOException {
            return card.run(options, new CardCommandRequest.ArchiveCard(cardReference.value, confirmTitle));
        }
    }

    static final class CardReference {
        @Parameters(index = "0", paramLabel = "CARD", description = "Card id, short link, or card URL.")
        String value;
    }

    static final class CardOptions {
        @Option(names = "--state-home", description = "Managed runtime state directory for the card helper.")
        Optional<Path> stateHome = Optional.empty();

        @Option(names = "--board", description = "Connected Trello board name, id, short link, or board URL.")
        Optional<String> board = Optional.empty();

        @Option(names = "--workflow", description = "Workflow file of a connected board.")
        Optional<Path> workflow = Optional.empty();

        @Option(names = "--config-dir", description = "Directory for local .env, workflows, and board manifest.")
        Optional<Path> configDir = Optional.empty();

        @Option(names = "--json", description = "Print the result as one line of JSON.")
        boolean json;

        private void validate() {
            CliInputValidation.rejectBlankPath("--state-home", stateHome, "--state-home must not be empty.");
            CliInputValidation.rejectControlCharacters("--state-home", stateHome);
            CliInputValidation.rejectBlankBoardSelector(board);
            CliInputValidation.rejectBlankWorkflowSelector(workflow);
            CliInputValidation.rejectControlCharactersInText("--board", board);
            CliInputValidation.rejectControlCharacters("--workflow", workflow);
            CliInputValidation.rejectBlankPath("--config-dir", configDir, "--config-dir must not be empty.");
            CliInputValidation.rejectControlCharacters("--config-dir", configDir);
        }
    }

    @Command(
            name = "telemetry",
            description = "Show, preview, or change optional usage reporting.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true,
            subcommands = {
                TelemetryStatusCommand.class,
                TelemetryPreviewCommand.class,
                TelemetryPrivacyCommand.class,
                TelemetryEnableCommand.class,
                TelemetryDisableCommand.class,
                TelemetryDebugCommand.class,
                TelemetryEraseCommand.class,
                TelemetryEraseStatusCommand.class
            })
    static final class TelemetryCommand implements Callable<Integer> {
        @ParentCommand
        TrelloBoardSetupMain parent;

        @Mixin
        TelemetryOptions options = new TelemetryOptions();

        @Spec
        CommandSpec spec;

        @Override
        public Integer call() {
            spec.commandLine().usage(parent.out);
            return 0;
        }

        TelemetryService service() {
            options.validateCliPaths();
            return parent.boardSetup.telemetry(LocalWorkerPaths.from(
                    options.appHome,
                    options.configDir,
                    options.workspaceRoot,
                    options.stateHome,
                    parent.boardSetup.environment()));
        }

        /// The disable review is shown only to a human terminal; piped input disables directly.
        static boolean interactiveTerminal() {
            Console console = SystemConsole.current();
            return console != null && console.isTerminal();
        }
    }

    @Command(
            name = "status",
            description = "Show the effective and stored reporting mode, identity, and schedule.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class TelemetryStatusCommand implements Callable<Integer> {
        @ParentCommand
        TelemetryCommand telemetry;

        @Override
        public Integer call() {
            return telemetry.service().status(telemetry.parent.out);
        }
    }

    @Command(
            name = "preview",
            description = "Print the complete JSON body of a report built now. Nothing is sent or stored.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class TelemetryPreviewCommand implements Callable<Integer> {
        @ParentCommand
        TelemetryCommand telemetry;

        @Override
        public Integer call() {
            return telemetry.service().preview(telemetry.parent.out);
        }
    }

    @Command(
            name = "privacy",
            description = "Print the bundled privacy information for usage reporting.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class TelemetryPrivacyCommand implements Callable<Integer> {
        @ParentCommand
        TelemetryCommand telemetry;

        @Override
        public Integer call() {
            return telemetry.service().privacy(telemetry.parent.out);
        }
    }

    @Command(
            name = "enable",
            description = "Turn daily usage reporting on for this installation.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class TelemetryEnableCommand implements Callable<Integer> {
        @ParentCommand
        TelemetryCommand telemetry;

        @Override
        public Integer call() {
            return telemetry.service().enable(telemetry.parent.out, telemetry.parent.err);
        }
    }

    @Command(
            name = "disable",
            description = "Turn usage reporting off for this installation after showing what a report contains.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class TelemetryDisableCommand implements Callable<Integer> {
        @ParentCommand
        TelemetryCommand telemetry;

        @Option(names = "--yes", description = "Disable without the interactive review.")
        boolean yes;

        @Override
        public Integer call() {
            TrelloBoardSetupMain parent = telemetry.parent;
            return telemetry
                    .service()
                    .disable(
                            new TelemetryService.DisableRequest(
                                    yes,
                                    TelemetryCommand.interactiveTerminal(),
                                    TelemetryService.lines(parent.input::readLine)),
                            parent.out,
                            parent.err);
        }
    }

    @Command(
            name = "debug",
            description = "Switch this installation to local-only mode: workers print reports instead of sending them.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class TelemetryDebugCommand implements Callable<Integer> {
        @ParentCommand
        TelemetryCommand telemetry;

        @Override
        public Integer call() {
            return telemetry.service().debug(telemetry.parent.out, telemetry.parent.err);
        }
    }

    @Command(
            name = "erase",
            description = "Disable reporting and request deletion of this installation's analytics.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class TelemetryEraseCommand implements Callable<Integer> {
        @ParentCommand
        TelemetryCommand telemetry;

        @Override
        public Integer call() {
            return telemetry.service().erase(telemetry.parent.out, telemetry.parent.err);
        }
    }

    @Command(
            name = "erase-status",
            description = "Check or retry a pending analytics deletion.",
            versionProvider = TrelloBoardSetupMain.ProjectVersion.class,
            mixinStandardHelpOptions = true)
    static final class TelemetryEraseStatusCommand implements Callable<Integer> {
        @ParentCommand
        TelemetryCommand telemetry;

        @Override
        public Integer call() {
            return telemetry.service().erasureStatus(telemetry.parent.out, telemetry.parent.err);
        }
    }

    static final class TelemetryOptions {
        @Option(names = "--config-dir", description = "Directory for local .env, workflows, and board manifest.")
        Optional<Path> configDir = Optional.empty();

        @Option(names = STATE_HOME, description = "Directory for managed worker state, including telemetry.json.")
        Optional<Path> stateHome = Optional.empty();

        @Option(names = "--workspace-root", hidden = true)
        Optional<Path> workspaceRoot = Optional.empty();

        @Option(names = "--app-home", hidden = true)
        Optional<Path> appHome = Optional.empty();

        private void validateCliPaths() {
            validateLocationPaths(configDir, workspaceRoot, stateHome, appHome);
        }
    }

    static final class LifecycleOptions {
        @Option(names = "--board", description = "Connected Trello board name, id, or short link.")
        Optional<String> board = Optional.empty();

        @Option(names = "--workflow", description = "Workflow file to manage.")
        Optional<Path> workflow = Optional.empty();

        @Option(names = "--config-dir", description = "Directory for local .env, workflows, and board manifest.")
        Optional<Path> configDir = Optional.empty();

        @Option(names = "--workspace-root", description = "Directory for per-card workspaces.")
        Optional<Path> workspaceRoot = Optional.empty();

        @Option(names = STATE_HOME, description = "Directory for managed worker PID and log files.")
        Optional<Path> stateHome = Optional.empty();

        @Option(names = "--app-home", hidden = true)
        Optional<Path> appHome = Optional.empty();

        private void validateCliPaths() {
            CliInputValidation.rejectBlankBoardSelector(board);
            CliInputValidation.rejectBlankWorkflowSelector(workflow);
            CliInputValidation.rejectControlCharactersInText("--board", board);
            CliInputValidation.rejectControlCharacters("--workflow", workflow);
            validateLocationPaths(configDir, workspaceRoot, stateHome, appHome);
        }
    }

    /// The installation location options that lifecycle and telemetry commands share. Their option
    /// declarations stay separate because the help differs: telemetry hides `--workspace-root` and
    /// describes `--state-home` by the telemetry file it holds.
    private static void validateLocationPaths(
            Optional<Path> configDir, Optional<Path> workspaceRoot, Optional<Path> stateHome, Optional<Path> appHome) {
        CliInputValidation.rejectBlankPath("--config-dir", configDir, "--config-dir must not be empty.");
        CliInputValidation.rejectBlankPath("--workspace-root", workspaceRoot, "--workspace-root must not be empty.");
        CliInputValidation.rejectBlankPath(STATE_HOME, stateHome, STATE_HOME + " must not be empty.");
        CliInputValidation.rejectBlankPath("--app-home", appHome, "--app-home must not be empty.");
        CliInputValidation.rejectControlCharacters("--config-dir", configDir);
        CliInputValidation.rejectControlCharacters("--workspace-root", workspaceRoot);
        CliInputValidation.rejectControlCharacters(STATE_HOME, stateHome);
        CliInputValidation.rejectControlCharacters("--app-home", appHome);
    }

    static final class DiagnosticsOptions {
        @ArgGroup(exclusive = true, multiplicity = "0..1")
        DiagnosticsSelector selector = new DiagnosticsSelector();

        @Option(names = "--config-dir", description = "Directory for local .env, workflows, and board manifest.")
        Optional<Path> configDir = Optional.empty();

        @Option(names = "--workspace-root", description = "Directory for per-card workspaces.")
        Optional<Path> workspaceRoot = Optional.empty();

        @Option(names = STATE_HOME, description = "Directory for managed worker PID and log files.")
        Optional<Path> stateHome = Optional.empty();

        @Option(names = "--manifest", description = "Connected-board manifest path.")
        Optional<Path> manifest = Optional.empty();

        @Option(names = "--app-home", hidden = true)
        Optional<Path> appHome = Optional.empty();

        Optional<String> board() {
            return selector.board;
        }

        Optional<Path> workflow() {
            return selector.workflow;
        }

        private void validateCliPaths() {
            CliInputValidation.rejectBlankBoardSelector(board());
            CliInputValidation.rejectControlCharactersInText("--board", board());
            rejectBlankDiagnosticsPath("--config-dir", configDir);
            rejectBlankDiagnosticsPath("--workspace-root", workspaceRoot);
            rejectBlankDiagnosticsPath(STATE_HOME, stateHome);
            rejectBlankDiagnosticsPath("--manifest", manifest);
            CliInputValidation.rejectBlankWorkflowSelector(workflow());
            CliInputValidation.rejectControlCharacters("--config-dir", configDir);
            CliInputValidation.rejectControlCharacters("--workspace-root", workspaceRoot);
            CliInputValidation.rejectControlCharacters(STATE_HOME, stateHome);
            CliInputValidation.rejectControlCharacters("--manifest", manifest);
            CliInputValidation.rejectControlCharacters("--app-home", appHome);
            CliInputValidation.rejectControlCharacters("--workflow", workflow());
            CliInputValidation.rejectExistingNonDirectoryPath("--config-dir", configDir);
        }

        private static void rejectBlankDiagnosticsPath(String optionName, Optional<Path> path) {
            CliInputValidation.rejectBlankPath(optionName, path, optionName + " must not be empty.");
        }
    }

    static final class DiagnosticsSelector {
        @Option(names = "--board", description = "Connected Trello board name, id, or short link.")
        Optional<String> board = Optional.empty();

        @Option(names = "--workflow", description = "Workflow file to include.")
        Optional<Path> workflow = Optional.empty();
    }

    static final class BoardSetupOptions {
        @Mixin
        TrelloAuthOptions auth = new TrelloAuthOptions();

        @Mixin
        GitHubMode github = new GitHubMode();

        @Option(names = "--endpoint", description = "Trello API endpoint.")
        URI endpoint = TrelloBoardSetup.DEFAULT_ENDPOINT;

        Path workflowPath = defaultWorkflowPath();

        boolean workflowPathExplicit;

        @Option(names = "--workflow", description = "Workflow file to write.")
        void workflowPath(Path workflowPath) {
            this.workflowPath = workflowPath;
            this.workflowPathExplicit = true;
        }

        Path workspaceRoot = defaultWorkspaceRoot();

        boolean workspaceRootExplicit;

        @Option(names = "--workspace-root", description = "Directory for per-card workspaces.")
        void workspaceRoot(Path workspaceRoot) {
            this.workspaceRoot = workspaceRoot;
            this.workspaceRootExplicit = true;
        }

        @Option(names = "--env", description = "Dotenv file to save Trello credentials for the generated worker.")
        Optional<Path> envPath = Optional.empty();

        @Option(names = "--manifest", description = "Connected-board manifest path.")
        Optional<Path> manifest = Optional.empty();

        @Option(names = "--repository-url", description = "Repository clone URL for generated workflows.")
        Optional<String> repositoryUrl = Optional.empty();

        @Option(names = "--server-port", description = SetupOptionHelp.SERVER_PORT)
        Integer serverPort;

        @Option(names = "--max-agents", description = SetupOptionHelp.MAX_AGENTS)
        int maxConcurrentAgents = TrelloBoardSetup.DEFAULT_MAX_CONCURRENT_AGENTS;

        @Option(names = "--codex-model", description = SetupOptionHelp.CODEX_MODEL)
        Optional<String> codexModel = Optional.empty();

        @Option(names = "--codex-reasoning-effort", description = SetupOptionHelp.CODEX_REASONING_EFFORT)
        Optional<String> codexReasoningEffort = Optional.empty();

        @Mixin
        CodexReviewerOptions codexReviewer = new CodexReviewerOptions();

        @Option(names = "--force", description = "Overwrite the workflow file when needed.")
        boolean force;

        NewBoardRequest newBoardRequest(
                String boardName, String workspaceId, TrelloBoardSetup.RepositoryDefaults repositoryDefaults) {
            validate();
            return new NewBoardRequest(
                    endpoint,
                    auth.credentials(runtimeEnvPath(), endpoint),
                    boardName,
                    workspaceId,
                    workflowPath,
                    workspaceRoot,
                    serverPort,
                    maxConcurrentAgents,
                    force,
                    !workflowPathExplicit,
                    gitHubIntegration(),
                    runtimeEnvPath(),
                    true,
                    false,
                    repositoryDefaults);
        }

        ImportBoardRequest importBoardRequest(
                String boardId,
                List<String> activeStates,
                List<String> terminalStates,
                String inProgressState,
                boolean detectInProgressState,
                String blockedState,
                TrelloBoardSetup.RepositoryDefaults repositoryDefaults) {
            validate();
            return new ImportBoardRequest(
                    endpoint,
                    auth.credentials(runtimeEnvPath(), endpoint),
                    boardId,
                    CliValueNormalizer.nonBlank(activeStates),
                    CliValueNormalizer.nonBlank(terminalStates),
                    CliValueNormalizer.nullIfBlank(inProgressState),
                    detectInProgressState,
                    CliValueNormalizer.nullIfBlank(blockedState),
                    workflowPath,
                    workspaceRoot,
                    serverPort,
                    maxConcurrentAgents,
                    force,
                    gitHubIntegration(),
                    false,
                    runtimeEnvPath(),
                    false,
                    repositoryDefaults);
        }

        private GitHubIntegration gitHubIntegration() {
            return github.selected().orElse(true) ? GitHubIntegration.ENABLED : GitHubIntegration.DISABLED;
        }

        private void validateRuntimeEnvTarget() throws IOException {
            if (!shouldUseRuntimeEnvTarget()) {
                return;
            }
            TrelloCredentialStore.validateEnvPath(runtimeEnvPath());
            TrelloCredentialResolver.CredentialSelection credentials =
                    auth.credentialSelection(runtimeEnvPath(), TrelloApiEndpoint.normalize(endpoint));
            if (credentials.persist()) {
                try {
                    TrelloCredentialStore.validateWritableEnvUpdate(credentials, runtimeEnvPath(), true);
                } catch (IOException exception) {
                    throw envWriteFailure(exception);
                }
            }
        }

        private void persistRuntimeCredentials(BufferedReader input, PrintStream out, PrintStream err)
                throws IOException {
            if (!shouldUseRuntimeEnvTarget()) {
                return;
            }
            TrelloCredentialResolver.CredentialSelection credentials =
                    auth.credentialSelection(runtimeEnvPath(), TrelloApiEndpoint.normalize(endpoint));
            if (!credentials.persist()) {
                return;
            }
            try {
                new TrelloCredentialStore(System.getenv())
                        .write(credentials, runtimeEnvPath(), new StreamTerminal(input, out, err), true);
            } catch (IOException exception) {
                throw envWriteFailure(exception);
            }
        }

        private static TrelloBoardSetupException envWriteFailure(IOException exception) {
            return SetupFailureCauses.setupFailure(
                    "setup_env_write_failed",
                    "Could not write Trello credentials to the selected .env file. Choose a writable .env or"
                            + " .env.NAME file.",
                    exception);
        }

        Path manifestPath(Map<String, String> environment) {
            return manifest.map(path -> path.toAbsolutePath().normalize())
                    .or(TrelloBoardSetupMain::configuredConfigDirManifestPath)
                    .orElseGet(() -> LocalWorkerPaths.defaultManifestPath(environment));
        }

        private boolean shouldUseRuntimeEnvTarget() {
            return envPath.isPresent()
                    || LocalEnvironment.configuredDotenv().isPresent()
                    || auth.hasDirectCredentials();
        }

        private Path runtimeEnvPath() {
            return envPath.orElseGet(LocalEnvironment::defaultDotenv)
                    .toAbsolutePath()
                    .normalize();
        }

        private TrelloBoardSetupException withRuntimeEnvHint(TrelloBoardSetupException exception) {
            return switch (exception.code()) {
                case "setup_missing_api_key", "setup_missing_api_token", "setup_missing_trello_credentials" ->
                    exception.withDotenvPath(runtimeEnvPath());
                default -> exception;
            };
        }

        boolean hasExplicitCodexModelRequest() {
            return codexModel().isPresent() || codexReasoningEffort().isPresent();
        }

        private void validateCliPaths() {
            CliInputValidation.rejectControlCharacters("--workflow", workflowPath);
            CliInputValidation.rejectBlankPath("--workflow", workflowPath);
            CliInputValidation.rejectControlCharacters("--workspace-root", workspaceRoot);
            if (workspaceRootExplicit) {
                CliInputValidation.rejectBlankPath(
                        "--workspace-root", workspaceRoot, "--workspace-root must not be empty.");
                CliInputValidation.rejectRelativePath(
                        "--workspace-root", workspaceRoot, "--workspace-root must be an absolute path.");
            }
            CliInputValidation.rejectExistingNonDirectoryPath("--workspace-root", workspaceRoot);
            CliInputValidation.rejectBlankPath("--manifest", manifest, "--manifest must not be empty.");
            CliInputValidation.rejectControlCharacters("--manifest", manifest);
            manifest.ifPresent(path -> CliInputValidation.rejectDirectoryPath("--manifest", path));
            TrelloCredentialStore.validateEnvPathOption(envPath);
            validateCodexModelOverrides();
            codexReviewer();
            repositoryUrl = RepositoryUrlInput.validateExplicit(repositoryUrl);
            if (serverPort != null) {
                LocalPort.validateCliServerPort(serverPort);
            }
        }

        Optional<String> codexModel() {
            return codexModel.map(String::strip).filter(value -> !value.isBlank());
        }

        Optional<String> codexReasoningEffort() {
            return codexReasoningEffort.map(String::strip).filter(value -> !value.isBlank());
        }

        CodexReviewerOverrides codexReviewer() {
            return codexReviewer.overrides();
        }

        private void validate() {
            endpoint = TrelloApiEndpoint.normalize(endpoint);
            github.validate();
            validateCodexModelOverrides();
            codexReviewer();
            repositoryUrl = RepositoryUrlInput.validateExplicit(repositoryUrl);
            TrelloBoardSetup.validateSetupMaxAgents(maxConcurrentAgents);
        }

        private void validateCodexModelOverrides() {
            CliInputValidation.rejectBlankText("--codex-model", codexModel);
            CliInputValidation.rejectBlankText("--codex-reasoning-effort", codexReasoningEffort);
            CliInputValidation.rejectControlCharactersInText("--codex-model", codexModel);
            CliInputValidation.rejectControlCharactersInText("--codex-reasoning-effort", codexReasoningEffort);
        }
    }

    static final class TrelloAuthOptions {
        @Option(
                names = "--key",
                description = "Trello API key. Defaults to " + TrelloEnvironment.API_KEY
                        + " or the configured credential file.")
        String key;

        @Option(
                names = "--token",
                description = "Trello API token. Defaults to " + TrelloEnvironment.API_TOKEN
                        + " or the configured credential file.")
        String token;

        /// The credentials for a command that sends them to `endpoint`.
        TrelloCredentials credentials(Path dotenv, URI endpoint) {
            return credentialSelection(dotenv, endpoint).credentials();
        }

        TrelloCredentialResolver.CredentialSelection credentialSelection(Path dotenv, URI endpoint) {
            return new TrelloCredentialResolver(System.getenv(), dotenv)
                    .resolveTrelloCredentials(Optional.ofNullable(key), Optional.ofNullable(token), endpoint);
        }

        /// A blank `--key` or `--token` counts as absent here even though the resolver lets it win.
        /// It fails as a missing credential before anything is saved, so it gives no reason to use
        /// the runtime credential file.
        boolean hasDirectCredentials() {
            return CliValueNormalizer.trimmedOrNull(key) != null || CliValueNormalizer.trimmedOrNull(token) != null;
        }
    }

    private static Optional<Path> configuredConfigDirManifestPath() {
        String configDir = property(CONFIG_DIR_PROPERTY);
        if (configDir == null || configDir.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(Path.of(configDir).toAbsolutePath().normalize().resolve(ConnectedBoardManifest.FILE_NAME));
    }

    private static Path defaultWorkspaceRoot() {
        String configured = property(CONFIG_DIR_PROPERTY);
        Path configDir = configured == null || configured.isBlank()
                ? Path.of(System.getenv().getOrDefault(CONFIG_DIR_ENV, "."))
                : Path.of(configured);
        return LocalWorkerPaths.defaultWorkspaceRoot(configDir, System.getenv());
    }

    private static Path defaultWorkflowPath() {
        String configDir = property(CONFIG_DIR_PROPERTY);
        if (configDir == null || configDir.isBlank()) {
            return TrelloBoardSetup.DEFAULT_WORKFLOW_PATH;
        }
        return Path.of(configDir).resolve(TrelloBoardSetup.DEFAULT_WORKFLOW_PATH);
    }

    private static void printNewBoardResult(
            PrintStream out,
            TrelloBoardSetup.NewBoardResult result,
            Path envPath,
            TrelloBoardSetup.RepositoryDefaults repositoryDefaults) {
        out.println("Created Trello board: " + DisplayNames.quotedName(result.boardName()));
        if (result.boardUrl() != null && !result.boardUrl().isBlank()) {
            out.println("Board URL: " + result.boardUrl());
        }
        out.println("Board identifier for WORKFLOW.md: " + result.boardKey());
        out.println("Created lists: " + DisplayNames.quotedList(result.lists()));
        out.println("Wrote workflow: " + result.workflowPath().toAbsolutePath().normalize());
        RepositoryDefaultSummary.printDirect(out, repositoryDefaults, result.workflowPath());
        out.println("HTTP status port: " + result.serverPort());
        out.println();
        out.println("Next:");
        printInstalledCliNextSteps(out, envPath, result.workflowPath());
    }

    private static void printImportBoardResult(
            PrintStream out,
            TrelloBoardSetup.ImportBoardResult result,
            Path envPath,
            TrelloBoardSetup.RepositoryDefaults repositoryDefaults) {
        out.println("Imported Trello board: " + DisplayNames.quotedName(result.boardName()));
        if (result.boardUrl() != null && !result.boardUrl().isBlank()) {
            out.println("Board URL: " + result.boardUrl());
        }
        out.println("Board identifier for WORKFLOW.md: " + result.boardKey());
        out.println("Open lists: " + DisplayNames.quotedList(result.openLists()));
        out.println("Active lists: " + DisplayNames.quotedList(result.activeStates()));
        out.println("In-progress list: " + optionalListName(result.inProgressState()));
        out.println("Terminal lists: " + DisplayNames.quotedList(result.terminalStates()));
        out.println("Blocked list: " + optionalListName(result.blockedState()));
        out.println("Wrote workflow: " + result.workflowPath().toAbsolutePath().normalize());
        RepositoryDefaultSummary.printDirect(out, repositoryDefaults, result.workflowPath());
        out.println("HTTP status port: " + result.serverPort());
        out.println();
        out.println("Next:");
        printInstalledCliNextSteps(out, envPath, result.workflowPath());
    }

    private static void printInstalledCliNextSteps(PrintStream out, Path envPath, Path workflowPath) {
        Path dotenv = envPath.toAbsolutePath().normalize();
        Path workflow = workflowPath.toAbsolutePath().normalize();
        String command = shellCommand(installedCliCommand());
        out.println("  " + command + " start --env " + shellQuote(dotenv.toString()) + " --workflow "
                + shellQuote(workflow.toString()));
        out.println("  " + command + " logs --workflow " + shellQuote(workflow.toString()));
    }

    private static String installedCliCommand() {
        String configured = property(CLI_COMMAND_PROPERTY);
        if (configured == null || configured.isBlank()) {
            return ShellCommandRenderer.DEFAULT_CLI_COMMAND;
        }
        return configured;
    }

    private static String shellCommand(String command) {
        return ShellCommandRenderer.executable(command, property(ShellCommandRenderer.SHELL_PROPERTY));
    }

    private static String shellQuote(String value) {
        return ShellCommandRenderer.argument(value, property(ShellCommandRenderer.SHELL_PROPERTY));
    }

    private static String property(String name) {
        return SetupSystemProperties.get(name);
    }

    private static String optionalListName(String value) {
        return value == null || value.isBlank() ? "<none>" : DisplayNames.quotedName(value);
    }

    public static final class AttachedListSelectorPreprocessor implements IParameterPreprocessor {
        @Override
        @SuppressWarnings("unchecked")
        public boolean preprocess(
                Stack<String> args, CommandSpec commandSpec, ArgSpec argSpec, Map<String, Object> info) {
            boolean attached = !" ".equals(info.get("separator"));
            if (args.empty() && !attached) {
                return false;
            }
            if (!attached && isKnownOptionToken(commandSpec, args.peek())) {
                return false;
            }
            String value = args.empty() ? "" : args.pop();
            Object currentValue = argSpec.getValue();
            if (currentValue instanceof List<?>) {
                argSpec.<List<String>>getValue().add(value);
            } else {
                argSpec.setValue(value);
            }
            return true;
        }

        private static boolean isKnownOptionToken(CommandSpec commandSpec, String value) {
            return commandSpec.findOption(optionName(value)) != null;
        }

        private static String optionName(String value) {
            int separator = value.indexOf('=');
            return separator < 0 ? value : value.substring(0, separator);
        }
    }
}
