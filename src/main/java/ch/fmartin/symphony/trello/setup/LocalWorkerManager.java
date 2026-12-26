package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.ConnectedWorkflowResolver.requireSelectedBoard;
import static ch.fmartin.symphony.trello.setup.ConnectedWorkflowResolver.stableBoardIdentifiers;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.APP_HOME_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.CONFIG_DIR_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.MANIFEST_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.STATE_HOME_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.WORKSPACE_ROOT_ENV;

import ch.fmartin.symphony.trello.TrelloEnvironment;
import ch.fmartin.symphony.trello.config.EffectiveConfig;
import ch.fmartin.symphony.trello.config.EnvironmentReferences;
import ch.fmartin.symphony.trello.config.EnvironmentSources;
import ch.fmartin.symphony.trello.process.PlatformEnvironment;
import ch.fmartin.symphony.trello.setup.TrelloCredentialResolver.CredentialValue;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

final class LocalWorkerManager {
    private static final Set<BoardHealthKind> REGISTERED_PORT_EVIDENCE =
            Set.of(BoardHealthKind.SAME_WORKFLOW, BoardHealthKind.PORT_USED);
    private static final int STARTUP_LOG_BYTE_LIMIT = 128 * 1024;
    /// How long stop waits for a worker to exit after TERM before it sends KILL.
    static final Duration WORKER_STOP_GRACE = Duration.ofSeconds(15);
    /// How long stop waits for a worker to exit after KILL before it reports the stop as failed.
    static final Duration WORKER_KILL_WAIT = Duration.ofSeconds(5);

    static final String ENABLE_NATIVE_ACCESS_FLAG = "--enable-native-access=ALL-UNNAMED";

    private final Map<String, String> environment;
    private final WorkflowConfigEditor workflowConfig;
    private final LocalHealthChecker healthChecker;
    private final ManagedProcessPlatform platform;
    private final LocalLogTailer logTailer;
    private final TrelloCredentialPreflight credentialPreflight;
    private final CardHelperManager cardHelper;
    private final ManagedWorkflowImport workflowImport;

    /// Verifies resolved Trello credentials against the configured endpoint before a worker launch.
    /// Implementations throw [TrelloBoardSetupException] with code `trello_auth_failed`
    /// or `trello_permission_denied` for credential problems and `trello_api_request`
    /// for transport problems.
    @FunctionalInterface
    interface TrelloCredentialPreflight {
        void verify(URI endpoint, String apiKey, String apiToken);
    }

    LocalWorkerManager(Map<String, String> environment) {
        this(environment, new WorkflowConfigEditor());
    }

    LocalWorkerManager(Map<String, String> environment, WorkflowConfigEditor workflowConfig) {
        this(
                environment,
                workflowConfig,
                new LocalHealthChecker(environment, workflowConfig),
                platformForCurrentOs(),
                new LocalLogTailer(),
                defaultCredentialPreflight(),
                new CardHelperManager(),
                new ManagedWorkflowImport(workflowConfig, environment));
    }

    LocalWorkerManager(
            Map<String, String> environment,
            WorkflowConfigEditor workflowConfig,
            LocalHealthChecker healthChecker,
            ManagedProcessPlatform platform,
            LocalLogTailer logTailer,
            TrelloCredentialPreflight credentialPreflight,
            CardHelperManager cardHelper,
            ManagedWorkflowImport workflowImport) {
        this.environment = Map.copyOf(environment);
        this.workflowConfig = workflowConfig;
        this.healthChecker = healthChecker;
        this.platform = platform;
        this.logTailer = logTailer;
        this.credentialPreflight = credentialPreflight;
        this.cardHelper = cardHelper;
        this.workflowImport = workflowImport;
    }

    private static TrelloCredentialPreflight defaultCredentialPreflight() {
        return (endpoint, apiKey, apiToken) -> new TrelloBoardSetup(ConnectedBoardRepository.jsonMapper())
                .getMemberInfo(new TrelloBoardSetup.MemberInfoRequest(
                        endpoint, new TrelloBoardSetup.TrelloCredentials(apiKey, apiToken)));
    }

    int start(StartWorkerRequest request, PrintStream out) throws IOException {
        LocalWorkerPaths paths = LocalWorkerPaths.from(
                request.appHome(), request.configDir(), request.workspaceRoot(), request.stateHome(), environment);
        ConnectedBoardManifest manifest = new ConnectedBoardRepository(paths.manifestPath()).loadForLifecycle();
        if (!request.all()
                && request.envPath().isPresent()
                && request.board().isEmpty()
                && request.workflow().isEmpty()) {
            throw new TrelloBoardSetupException(
                    "setup_worker_selection_conflict", "--env requires --board or --workflow.");
        }
        if (request.all() || request.plainStart()) {
            startAll(paths, manifest, request, out);
            startCardHelper(paths, out);
            return 0;
        }
        ConnectedWorkflowResolver.requireSingleSelector(request.board(), request.workflow());
        ConnectedBoard board;
        if (request.workflow().isPresent()) {
            Path workflow = request.workflow().orElseThrow();
            Path importEnvPath = request.envPath()
                    .or(() -> manifest.selectWorkflow(workflow).map(ConnectedBoard::envPath))
                    .orElseGet(paths::defaultEnvPath);
            board = importWorkflow(paths, workflow, importEnvPath, request.envPath(), out);
        } else {
            board = ConnectedWorkflowResolver.select(manifest, request.board(), Optional.empty(), "start");
        }
        Path envPath = request.envPath()
                .or(() -> Optional.ofNullable(board.envPath()))
                .orElseGet(paths::defaultEnvPath)
                .toAbsolutePath()
                .normalize();
        rejectBoardManagedByAnotherWorkflow(paths, manifest, board);
        start(paths, board, envPath, request.envPath().isPresent(), out);
        startCardHelper(paths, out);
        return 0;
    }

    /// Workers and the card helper run independently, so a helper failure never undoes or hides the
    /// worker starts that came before it; see
    /// docs/adr/0171-report-a-card-helper-start-failure-separately.md.
    private void startCardHelper(LocalWorkerPaths paths, PrintStream out) {
        try {
            cardHelper.start(paths, out);
        } catch (IOException | RuntimeException failure) {
            throw SetupFailureCauses.setupFailure(
                    CardHelperProtocol.START_FAILED_CODE,
                    "The selected workers are running, but the card helper did not start, so symphony-trello card commands are unavailable",
                    failure);
        }
    }

    /// Resolves registered metadata and credentials for the trusted card helper. Selection and
    /// board identity checks are shared with worker startup; worker liveness is not required.
    CardCommandTarget cardCommandTarget(
            LocalWorkerPaths paths, Optional<String> board, Optional<Path> workflow, String command)
            throws IOException {
        ConnectedBoardManifest manifest = loadLifecycleManifest(paths);
        Path fallbackEnvPath = paths.defaultEnvPath().toAbsolutePath().normalize();
        ConnectedBoard selected = ConnectedWorkflowResolver.select(manifest, board, workflow, command);
        Path envPath = Optional.ofNullable(selected.envPath())
                .orElse(fallbackEnvPath)
                .toAbsolutePath()
                .normalize();
        validateWorkerEnvPath(envPath);
        Optional<WorkerCredentialUsage> credentialUsage = workerCredentialUsage(selected.workflowPath(), envPath);
        EffectiveConfig config = workflowConfig.prepareConnectedWorkflow(
                selected, WorkflowEnvironmentResolver.resolver(environment, envPath), false, paths.configDir());
        requireSelectedBoard(selected, config);
        credentialUsage.ifPresent(usage -> validateWorkerCredentials(usage, command));
        return new CardCommandTarget(selected, config, failure -> withCredentialContext(failure, credentialUsage));
    }

    private void rejectBoardManagedByAnotherWorkflow(
            LocalWorkerPaths paths, ConnectedBoardManifest manifest, ConnectedBoard board) throws IOException {
        boardManagedByAnotherRunningWorkflow(paths, manifest, board).ifPresent(row -> {
            throw new TrelloBoardSetupException(
                    "setup_worker_board_already_managed",
                    "Trello board " + DisplayNames.quotedName(row.boardName())
                            + " is already managed by a running worker for another workflow."
                            + "\nStop that worker first with symphony-trello stop --workflow, or start that workflow instead.");
        });
    }

    private Optional<ConnectedBoard> boardManagedByAnotherRunningWorkflow(
            LocalWorkerPaths paths, ConnectedBoardManifest manifest, ConnectedBoard board) throws IOException {
        for (ConnectedBoard row : manifest.boards()) {
            if (PathsEqual.samePath(row.workflowPath(), board.workflowPath())) {
                continue;
            }
            if (!sameTrelloBoard(row, board)) {
                continue;
            }
            if (isRunningManagedWorker(paths, row)) {
                return Optional.of(row);
            }
        }
        return Optional.empty();
    }

    private static boolean sameTrelloBoard(ConnectedBoard row, ConnectedBoard board) {
        Set<String> rowIdentifiers = stableBoardIdentifiers(row);
        return stableBoardIdentifiers(board).stream().anyMatch(rowIdentifiers::contains);
    }

    private boolean isRunningManagedWorker(LocalWorkerPaths paths, ConnectedBoard row) throws IOException {
        if (canStopManagedWorker(paths, row)) {
            return true;
        }
        try {
            return healthChecker.boardHealth(row).kind() == BoardHealthKind.SAME_WORKFLOW;
        } catch (TrelloBoardSetupException e) {
            // A row with unresolvable port configuration cannot be probed; do not block this start
            // because of an unrelated broken manifest row.
            return false;
        }
    }

    private void startAll(
            LocalWorkerPaths paths, ConnectedBoardManifest manifest, StartWorkerRequest request, PrintStream out)
            throws IOException {
        if (request.board().isPresent()
                || request.workflow().isPresent()
                || request.envPath().isPresent()) {
            throw new TrelloBoardSetupException(
                    "setup_worker_selection_conflict", "--all cannot be used with --board, --workflow, or --env.");
        }
        if (manifest.boards().isEmpty()) {
            throw new TrelloBoardSetupException(
                    ConnectedWorkflowResolver.BOARD_NOT_FOUND_CODE, "No Trello boards are connected to Symphony.");
        }
        for (ConnectedBoard board : manifest.boards()) {
            // Plain branching because the absent branch starts the worker with checked IO.
            Optional<ConnectedBoard> managedElsewhere = boardManagedByAnotherRunningWorkflow(paths, manifest, board);
            if (managedElsewhere.isPresent()) {
                ConnectedBoard running = managedElsewhere.get();
                out.println("Skipped workflow file because Trello board "
                        + DisplayNames.quotedName(running.boardName())
                        + " is already managed by another running workflow.");
                continue;
            }
            Path envPath = (board.envPath() == null ? paths.defaultEnvPath() : board.envPath())
                    .toAbsolutePath()
                    .normalize();
            start(paths, board, envPath, out);
        }
    }

    void start(LocalWorkerPaths paths, ConnectedBoard board, Path envPath, PrintStream out) throws IOException {
        start(paths, board, envPath, false, out);
    }

    private void start(
            LocalWorkerPaths paths, ConnectedBoard board, Path envPath, boolean explicitEnvOverride, PrintStream out)
            throws IOException {
        try (var ignored = new ConnectedBoardRepository(paths.manifestPath()).lock()) {
            startConnected(paths, board, envPath, explicitEnvOverride, out);
        }
    }

    private void startConnected(
            LocalWorkerPaths paths, ConnectedBoard board, Path envPath, boolean explicitEnvOverride, PrintStream out)
            throws IOException {
        if (!ManagedWorkflowImport.managed(board.workflowPath(), paths.configDir())) {
            board = importWorkflow(paths, board.workflowPath(), envPath, Optional.of(envPath), out);
        }
        validateWorkerWorkflowPath(board.workflowPath());
        validateWorkerEnvPath(envPath);
        workflowConfig.requireLaunchableWorkflowFile(board.workflowPath());
        EnvironmentSources workflowEnvironment = WorkflowEnvironmentResolver.resolver(environment, envPath);
        var store = new ManagedProcessStore(paths.stateHome());
        ManagedProcessStore.ManagedProcessFiles files = store.files(board.workflowPath());
        Files.createDirectories(paths.stateHome());
        startWithProcessLock(paths, board, envPath, explicitEnvOverride, out, store, files, workflowEnvironment);
        settleUpdateRestart(paths, board, out);
    }

    /// The worker already runs or stopped as asked, so a record that cannot be updated is reported
    /// instead of failing the command.
    private static void settleUpdateRestart(LocalWorkerPaths paths, ConnectedBoard board, PrintStream out) {
        try {
            var record = new UpdateRestartRecord(paths.configDir());
            record.forget(board.workflowPath());
            if (board.sourceWorkflowPath() != null) {
                record.forget(board.sourceWorkflowPath());
            }
        } catch (IOException e) {
            out.println(SetupFailureCauses.withCause(
                    "cannot update " + UpdateRestartRecord.FILE_NAME
                            + ": the next installer update may start this worker again; delete the file in the config directory",
                    e));
        }
    }

    /// Records the start of a workflow that is imported first, because the import already resolves
    /// its secret files. The process lock is released before the import: the import takes the
    /// connected-board manifest lock, and other commands take the process lock while holding that one.
    private ConnectedBoard importWorkflow(
            LocalWorkerPaths paths, Path workflow, Path recordedEnvPath, Optional<Path> envPath, PrintStream out)
            throws IOException {
        workflowConfig.requireLaunchableWorkflowFile(workflow);
        validateWorkerEnvPath(recordedEnvPath);
        recordImportAttempt(paths, workflow, recordedEnvPath);
        ManagedWorkflowImport.StopReplaced stop = replaced -> {
            stopWorker(paths, new ManagedProcessStore(paths.stateHome()), replaced, out);
            // That stop also forgets the source, but this attempt can still fail and print its paths.
            recordImportAttempt(paths, workflow, recordedEnvPath);
        };
        return workflowImport.connect(paths, workflow, envPath, stop, out);
    }

    private static void recordImportAttempt(LocalWorkerPaths paths, Path workflow, Path envPath) throws IOException {
        Files.createDirectories(paths.stateHome());
        var store = new ManagedProcessStore(paths.stateHome());
        try (var ignored = acquireProcessLock(store.files(workflow))) {
            store.recordStartAttempt(workflow, envPath);
        }
    }

    /// A start from outside the config directory also records the source it imported, which has no
    /// worker of its own. A source with a PID file is a worker that this stop did not reach.
    private static void forgetImportAttempt(LocalWorkerPaths paths, ManagedProcessStore store, ConnectedBoard board)
            throws IOException {
        Path source = board.sourceWorkflowPath();
        if (source == null || !Files.isDirectory(paths.stateHome())) {
            return;
        }
        ManagedProcessStore.ManagedProcessFiles files = store.files(source);
        try (var ignored = acquireProcessLock(files)) {
            if (!Files.exists(files.pidFile())) {
                store.deleteWorkflowPathRecord(files);
            }
        }
    }

    private static void validateWorkerEnvPath(Path envPath) {
        if (Files.exists(envPath) && !Files.isRegularFile(envPath)) {
            throw new TrelloBoardSetupException(
                    "setup_invalid_arguments", "--env must point to a regular dotenv file.");
        }
    }

    private static void validateWorkerWorkflowPath(Path workflowPath) {
        if (Files.exists(workflowPath) && !Files.isRegularFile(workflowPath)) {
            throw new TrelloBoardSetupException(
                    "setup_invalid_arguments", "--workflow must point to a regular workflow file.");
        }
    }

    private void startWithProcessLock(
            LocalWorkerPaths paths,
            ConnectedBoard board,
            Path envPath,
            boolean explicitEnvOverride,
            PrintStream out,
            ManagedProcessStore store,
            ManagedProcessStore.ManagedProcessFiles files,
            EnvironmentSources workflowEnvironment)
            throws IOException {
        try (var ignored = acquireProcessLock(files)) {
            // Recorded before the workflow is resolved, so a failed start can still be looked up.
            store.recordStartAttempt(board.workflowPath(), envPath);
            startLocked(paths, board, envPath, explicitEnvOverride, out, store, files, workflowEnvironment);
        }
    }

    private void startLocked(
            LocalWorkerPaths paths,
            ConnectedBoard board,
            Path envPath,
            boolean explicitEnvOverride,
            PrintStream out,
            ManagedProcessStore store,
            ManagedProcessStore.ManagedProcessFiles files,
            EnvironmentSources workflowEnvironment)
            throws IOException {
        ConnectedBoard registered = ConnectedWorkflowResolver.select(
                loadLifecycleManifest(paths), Optional.empty(), Optional.of(board.workflowPath()), "start");
        if (!registered.equals(board)) {
            throw new TrelloBoardSetupException(
                    "setup_connection_changed",
                    "cannot start connected board: its connection changed during startup; rerun start");
        }
        int healthPort = healthChecker.managedHealthPort(board.workflowPath(), board.serverPort(), envPath);
        Optional<WorkerCredentialUsage> credentialUsage = workerCredentialUsage(board.workflowPath(), envPath);

        Long existingPid = store.readPid(files.pidFile());
        boolean restartManagedWorker = false;
        BoardHealth existingHealth;
        if (existingPid != null && platform.isAlive(existingPid)) {
            if (!platform.isManaged(existingPid, paths.appHome(), board.workflowPath())) {
                String pidToken = pathToken(paths, files.pidFile());
                throw new TrelloBoardSetupException(
                        "setup_worker_pid_unmanaged",
                        "State file belongs to another process for selected workflow file pid=" + existingPid
                                + " pid_file_token=" + pidToken + lookupHint(pidToken));
            }
            BoardHealth health =
                    healthChecker.workflowHealth(board.workflowPath(), board.boardId(), board.boardKey(), healthPort);
            if (health.kind() == BoardHealthKind.SAME_WORKFLOW) {
                handleSameWorkflowWorker(
                        paths,
                        board,
                        envPath,
                        explicitEnvOverride,
                        health,
                        store,
                        files,
                        out,
                        Optional.of(existingPid));
                return;
            }
            existingHealth = health;
            restartManagedWorker = true;
        } else {
            existingHealth =
                    healthChecker.workflowHealth(board.workflowPath(), board.boardId(), board.boardKey(), healthPort);
        }

        if (existingHealth.kind() == BoardHealthKind.SAME_WORKFLOW) {
            handleSameWorkflowWorker(
                    paths, board, envPath, explicitEnvOverride, existingHealth, store, files, out, Optional.empty());
            return;
        }

        boolean workflowServerPortUsed = workflowServerPortUsed(envPath);
        EffectiveConfig launchConfig = workflowConfig.prepareConnectedWorkflow(
                board, workflowEnvironment, workflowServerPortUsed, paths.configDir());
        credentialUsage.ifPresent(usage -> validateWorkerCredentials(usage, "worker start"));
        workflowConfig.validateLaunchDispatch(launchConfig);
        requireSelectedBoard(board, launchConfig);

        if (!restartManagedWorker) {
            rejectPortConflict(board, existingHealth, healthPort);
        }

        verifyTrelloCredentialsBeforeLaunch(launchConfig, credentialUsage);
        if (restartManagedWorker) {
            stopPid(store, files, existingPid);
            BoardHealth postStopHealth =
                    healthChecker.workflowHealth(board.workflowPath(), board.boardId(), board.boardKey(), healthPort);
            if (handlePostStopHealth(paths, board, envPath, explicitEnvOverride, store, files, out, postStopHealth)) {
                return;
            }
        } else if (existingPid != null && !platform.isAlive(existingPid)) {
            store.deletePid(files.pidFile());
        }

        List<String> command = List.of(
                javaExecutable(),
                // Telemetry platform detection uses the Foreign Function and Memory API; without this
                // flag the JDK prints a restricted-method warning into the worker log.
                ENABLE_NATIVE_ACCESS_FLAG,
                "-Dsymphony.trello.managed.app_home=" + paths.appHome(),
                "-jar",
                paths.appHome().resolve("target/quarkus-app/quarkus-run.jar").toString(),
                board.workflowPath().toString());
        Map<String, String> processEnvironment = Map.of(
                APP_HOME_ENV,
                paths.appHome().toString(),
                "SYMPHONY_TRELLO_DOTENV",
                envPath.toString(),
                CONFIG_DIR_ENV,
                paths.configDir().toString(),
                MANIFEST_ENV,
                paths.manifestPath().toString(),
                WORKSPACE_ROOT_ENV,
                paths.workspaceRoot().toString(),
                STATE_HOME_ENV,
                paths.stateHome().toString());
        StartupLogOffsets logOffsets = StartupLogOffsets.capture(files);
        ManagedProcessHandle handle =
                platform.start(command, paths.appHome(), processEnvironment, files.stdoutLog(), files.stderrLog());
        store.writePid(files.pidFile(), handle.pid());
        BoardHealth health = healthChecker.waitForSameWorkflow(board, healthPort, () -> platform.isAlive(handle.pid()));
        if (health.kind() != BoardHealthKind.SAME_WORKFLOW) {
            stopPid(store, files, handle.pid());
            throwKnownStartupFailure(files, logOffsets, platform.appendsToExistingLogs(), credentialUsage);
            throw new TrelloBoardSetupException(
                    "setup_start_unhealthy",
                    "Symphony start returned successfully, but " + LocalHealthChecker.localStateUrl(health.port())
                            + " did not report the expected workflow and board for "
                            + DisplayNames.quotedName(board.boardName()) + ". Run symphony-trello diagnostics "
                            + "to collect safe troubleshooting details, or rerun symphony-trello logs with the same "
                            + "board or workflow selector for local log output."
                            + startupPrivateContextHint(paths, board, files));
        }
        if (!platform.isAlive(handle.pid())
                || !platform.isManaged(handle.pid(), paths.appHome(), board.workflowPath())) {
            stopStartedProcess(store, files, handle.pid());
            throw new TrelloBoardSetupException(
                    "setup_start_unhealthy",
                    "Symphony reported the expected workflow and board on "
                            + LocalHealthChecker.localStateUrl(health.port())
                            + ", but the newly started managed process is not running for this install. "
                            + "Run symphony-trello diagnostics to collect safe troubleshooting details, "
                            + "or rerun symphony-trello logs with the same board or workflow selector for local log output."
                            + startupPrivateContextHint(paths, board, files));
        }
        out.println("Started Symphony for Trello: " + DisplayNames.quotedName(board.boardName()));
    }

    private boolean workflowServerPortUsed(Path envPath) {
        return healthChecker.externalHttpPortOverrideSource(envPath).isEmpty();
    }

    private boolean handlePostStopHealth(
            LocalWorkerPaths paths,
            ConnectedBoard board,
            Path envPath,
            boolean explicitEnvOverride,
            ManagedProcessStore store,
            ManagedProcessStore.ManagedProcessFiles files,
            PrintStream out,
            BoardHealth postStopHealth)
            throws IOException {
        return switch (postStopHealth.kind()) {
            case STOPPED -> false;
            case PORT_USED, WRONG_WORKFLOW -> {
                rejectPortConflict(board, postStopHealth, postStopHealth.port());
                yield true;
            }
            case SAME_WORKFLOW -> {
                handleSameWorkflowWorker(
                        paths,
                        board,
                        envPath,
                        explicitEnvOverride,
                        postStopHealth,
                        store,
                        files,
                        out,
                        Optional.empty());
                yield true;
            }
        };
    }

    private static void rejectPortConflict(ConnectedBoard board, BoardHealth health, int healthPort) {
        switch (health.kind()) {
            case PORT_USED ->
                throw new TrelloBoardSetupException(
                        "setup_worker_port_in_use",
                        "Local HTTP status port " + healthPort
                                + " is already in use by another process, so the worker for "
                                + DisplayNames.quotedName(board.boardName())
                                + " cannot start.\nFree the port or change the workflow server.port, then rerun symphony-trello start.");
            case WRONG_WORKFLOW -> {
                String servingWorkflow = health.actualWorkflowPath()
                        .map(ignored -> " It currently serves another Symphony workflow.")
                        .orElse("");
                throw new TrelloBoardSetupException(
                        "setup_worker_port_in_use",
                        "Local HTTP status port " + healthPort
                                + " is already serving another Symphony workflow, so the worker for "
                                + DisplayNames.quotedName(board.boardName()) + " cannot start." + servingWorkflow
                                + "\nStop that worker or change the workflow server.port, then rerun symphony-trello start.");
            }
            case SAME_WORKFLOW, STOPPED -> {}
        }
    }

    private void handleSameWorkflowWorker(
            LocalWorkerPaths paths,
            ConnectedBoard board,
            Path envPath,
            boolean explicitEnvOverride,
            BoardHealth health,
            ManagedProcessStore store,
            ManagedProcessStore.ManagedProcessFiles files,
            PrintStream out,
            Optional<Long> recordedManagedPid)
            throws IOException {
        printIgnoredEnvOverride(paths, board, envPath, explicitEnvOverride, out);
        recordedManagedPid.ifPresentOrElse(
                pid -> out.println("Symphony for Trello is already running for "
                        + DisplayNames.quotedName(board.boardName()) + " pid=" + pid),
                () -> out.println("Symphony for Trello is already running for "
                        + DisplayNames.quotedName(board.boardName()) + " at "
                        + LocalHealthChecker.localServerUrl(health.port())));
        if (recordedManagedPid.isEmpty()) {
            repairOrReportUntrackedWorker(paths, board, health, store, files, out);
        }
    }

    private void repairOrReportUntrackedWorker(
            LocalWorkerPaths paths,
            ConnectedBoard board,
            BoardHealth health,
            ManagedProcessStore store,
            ManagedProcessStore.ManagedProcessFiles files,
            PrintStream out)
            throws IOException {
        Optional<Long> verifiedPid = verifiedManagedWorkerPid(paths, board, health);
        // Plain branching because the present branch writes the pid file with checked IO.
        if (verifiedPid.isPresent()) {
            store.writePid(files.pidFile(), verifiedPid.get());
            out.println("Restored missing managed worker tracking pid=" + verifiedPid.get());
            return;
        }
        out.println("This worker is untracked because it has no managed pid for this install.");
        health.workerPid()
                .ifPresentOrElse(
                        pid -> out.println(
                                "Stop the worker process manually, then rerun symphony-trello start. Reported worker pid="
                                        + pid),
                        () -> out.println("Stop the worker process manually, then rerun symphony-trello start."));
    }

    private Optional<Long> verifiedManagedWorkerPid(LocalWorkerPaths paths, ConnectedBoard board, BoardHealth health) {
        if (health.kind() != BoardHealthKind.SAME_WORKFLOW) {
            return Optional.empty();
        }
        return health.workerPid()
                .filter(pid -> platform.isAlive(pid) && platform.isManaged(pid, paths.appHome(), board.workflowPath()));
    }

    private static void printIgnoredEnvOverride(
            LocalWorkerPaths paths, ConnectedBoard board, Path envPath, boolean explicitEnvOverride, PrintStream out) {
        if (!explicitEnvOverride) {
            return;
        }
        Path configuredEnvPath = (board.envPath() == null ? paths.defaultEnvPath() : board.envPath())
                .toAbsolutePath()
                .normalize();
        if (PathsEqual.samePath(envPath, configuredEnvPath)) {
            return;
        }
        out.println("Supplied --env was not applied because Symphony for Trello is already running.");
        out.println("Stop and start this worker to use: " + envPath);
    }

    private Optional<WorkerCredentialUsage> workerCredentialUsage(Path workflowPath, Path envPath) {
        return workflowConfig
                .trackerCredentialReferences(workflowPath)
                .map(references -> workerCredentialUsage(
                        envPath,
                        requiredEnvironmentCredential(references.apiKey(), TrelloEnvironment.API_KEY),
                        requiredEnvironmentCredential(references.apiToken(), TrelloEnvironment.API_TOKEN)));
    }

    private WorkerCredentialUsage workerCredentialUsage(
            Path envPath, Optional<String> apiKeyEnvironment, Optional<String> apiTokenEnvironment) {
        var resolver = new TrelloCredentialResolver(environment, envPath);
        return new WorkerCredentialUsage(
                envPath,
                workerCredential(resolver, apiKeyEnvironment, TrelloEnvironment.API_KEY),
                workerCredential(resolver, apiTokenEnvironment, TrelloEnvironment.API_TOKEN));
    }

    /// The worker reads a credential from the shell environment or the credential file only when
    /// the workflow references an environment variable. Error context then names the default
    /// variable for a workflow-configured value, as the remediation hints expect.
    private static CredentialValue workerCredential(
            TrelloCredentialResolver resolver, Optional<String> environmentName, String defaultEnvironmentName) {
        return environmentName
                .map(name -> resolver.resolve(name, Optional.empty()))
                .orElseGet(() -> CredentialValue.workflowConfig(defaultEnvironmentName));
    }

    private void verifyTrelloCredentialsBeforeLaunch(
            EffectiveConfig launchConfig, Optional<WorkerCredentialUsage> credentialUsage) {
        try {
            credentialPreflight.verify(
                    URI.create(launchConfig.tracker().endpoint()),
                    launchConfig.tracker().apiKey(),
                    launchConfig.tracker().apiToken());
        } catch (TrelloBoardSetupException e) {
            if (isCredentialFailure(e)) {
                throw withCredentialContext(e, credentialUsage);
            }
            if (isMalformedCredentialRejection(e)) {
                // The preflight request only carries the resolved key and token, so a Trello
                // invalid-request rejection here means the resolved credential values are
                // malformed, not that the request shape is wrong.
                throw withCredentialContext(
                        new TrelloBoardSetupException(
                                "trello_auth_failed",
                                "Trello rejected the resolved API credentials while starting Symphony.",
                                e),
                        credentialUsage);
            }
            // Transport or transient Trello API problems must not block the launch; the worker
            // retries them and the post-start health check still classifies startup failures.
        }
    }

    private static boolean isCredentialFailure(TrelloBoardSetupException e) {
        return "trello_auth_failed".equals(e.code()) || "trello_permission_denied".equals(e.code());
    }

    private static boolean isMalformedCredentialRejection(TrelloBoardSetupException e) {
        return "trello_invalid_request".equals(e.code());
    }

    private static TrelloBoardSetupException withCredentialContext(
            TrelloBoardSetupException exception, Optional<WorkerCredentialUsage> credentialUsage) {
        return credentialUsage
                .map(usage -> exception
                        .withDotenvPath(usage.envPath())
                        .withTrelloCredentialEnvironmentNames(
                                usage.apiKey().name(), usage.apiToken().name())
                        .withTrelloCredentialSources(
                                usage.apiKey().source(), usage.apiToken().source()))
                .orElse(exception);
    }

    /// `purpose` completes "Missing Trello credentials for ...", so an error names the command
    /// that needed them.
    private void validateWorkerCredentials(WorkerCredentialUsage usage, String purpose) {
        boolean hasApiKey = usage.apiKey().source() != TrelloCredentialSource.MISSING;
        boolean hasApiToken = usage.apiToken().source() != TrelloCredentialSource.MISSING;
        if (!hasApiKey && !hasApiToken) {
            throw missingWorkerCredentialException(
                    "setup_worker_missing_trello_credentials",
                    "Missing Trello credentials for " + purpose + ".",
                    usage);
        }
        if (!hasApiKey) {
            throw missingWorkerCredentialException(
                    "setup_worker_missing_api_key", "Missing Trello API key for " + purpose + ".", usage);
        }
        if (!hasApiToken) {
            throw missingWorkerCredentialException(
                    "setup_worker_missing_api_token", "Missing Trello API token for " + purpose + ".", usage);
        }
        requireLiteralCredentialFileValue(usage.envPath(), usage.apiKey());
        requireLiteralCredentialFileValue(usage.envPath(), usage.apiToken());
    }

    /// Runs the shared credential-file check after the missing-credential checks and before the
    /// Trello credential preflight and the worker launch, so a reference-looking value fails
    /// locally instead of reaching Trello as a literal credential.
    private static void requireLiteralCredentialFileValue(Path envPath, CredentialValue credential) {
        try {
            credential.requireLiteralCredentialFileValue();
        } catch (TrelloBoardSetupException e) {
            // withDotenvPath copies code, message, and cause into a context-enriched copy,
            // and the fresh trace still names this rejection site.
            throw e.withDotenvPath(envPath); // NOPMD - PreserveStackTrace: enriched copy
        }
    }

    private static TrelloBoardSetupException missingWorkerCredentialException(
            String code, String message, WorkerCredentialUsage usage) {
        return new TrelloBoardSetupException(code, message)
                .withDotenvPath(usage.envPath())
                .withTrelloCredentialEnvironmentNames(
                        usage.apiKey().name(), usage.apiToken().name());
    }

    private static Optional<String> requiredEnvironmentCredential(
            Optional<String> configuredValue, String defaultEnvironmentName) {
        if (configuredValue.isEmpty()) {
            return Optional.of(defaultEnvironmentName);
        }
        return configuredValue.map(String::trim).flatMap(LocalWorkerManager::environmentCredentialName);
    }

    private static Optional<String> environmentCredentialName(String configuredValue) {
        return EnvironmentReferences.referenceName(configuredValue);
    }

    private static void throwKnownStartupFailure(
            ManagedProcessStore.ManagedProcessFiles files,
            StartupLogOffsets logOffsets,
            boolean appendsToExistingLogs,
            Optional<WorkerCredentialUsage> credentialUsage) {
        String logs = startupLogs(files, logOffsets, appendsToExistingLogs);
        if (logs.contains("Trello authentication failed")) {
            throw withCredentialContext(
                    new TrelloBoardSetupException(
                            "trello_auth_failed", "Trello authentication failed while starting Symphony."),
                    credentialUsage);
        }
        if (logs.contains("Trello permission denied")) {
            throw new TrelloBoardSetupException(
                    "trello_permission_denied", "Trello permission denied while starting Symphony.");
        }
        if (logs.contains("Trello board is archived")) {
            throw new TrelloBoardSetupException(
                    "trello_board_closed", "Configured Trello board is archived while starting Symphony.");
        }
    }

    private static String startupLogs(
            ManagedProcessStore.ManagedProcessFiles files,
            StartupLogOffsets logOffsets,
            boolean appendsToExistingLogs) {
        return startupLog(files.stdoutLog(), logOffsets.stdoutOffset(), appendsToExistingLogs) + "\n"
                + startupLog(files.stderrLog(), logOffsets.stderrOffset(), appendsToExistingLogs);
    }

    private static String startupLog(Path path, StartupLogSnapshot snapshot, boolean appendsToExistingLogs) {
        if (!Files.isRegularFile(path)) {
            return "";
        }
        try {
            long size = Files.size(path);
            long start = startupLogStart(path, snapshot, size, appendsToExistingLogs);
            if (start < 0L) {
                return "";
            }
            try (FileChannel channel = FileChannel.open(path)) {
                channel.position(start);
                ByteBuffer buffer = ByteBuffer.allocate((int) (size - start));
                channel.read(buffer);
                buffer.flip();
                return StandardCharsets.UTF_8.decode(buffer).toString();
            }
        } catch (IOException ignored) {
            return "";
        }
    }

    private static long startupLogStart(
            Path path, StartupLogSnapshot snapshot, long size, boolean appendsToExistingLogs) throws IOException {
        if (!appendsToExistingLogs) {
            return size != snapshot.size() || modifiedAfterSnapshot(path, snapshot)
                    ? Math.max(0L, size - STARTUP_LOG_BYTE_LIMIT)
                    : -1L;
        }
        if (size > snapshot.size()) {
            return Math.max(snapshot.size(), size - STARTUP_LOG_BYTE_LIMIT);
        }
        if (size < snapshot.size() || modifiedAfterSnapshot(path, snapshot)) {
            return Math.max(0L, size - STARTUP_LOG_BYTE_LIMIT);
        }
        return -1L;
    }

    private static boolean modifiedAfterSnapshot(Path path, StartupLogSnapshot snapshot) throws IOException {
        long modifiedMillis = Files.getLastModifiedTime(path).toMillis();
        return modifiedMillis > snapshot.modifiedMillis();
    }

    private record StartupLogOffsets(StartupLogSnapshot stdoutOffset, StartupLogSnapshot stderrOffset) {
        static StartupLogOffsets capture(ManagedProcessStore.ManagedProcessFiles files) {
            return new StartupLogOffsets(
                    StartupLogSnapshot.snapshot(files.stdoutLog()), StartupLogSnapshot.snapshot(files.stderrLog()));
        }
    }

    private record WorkerCredentialUsage(Path envPath, CredentialValue apiKey, CredentialValue apiToken) {}

    private record StartupLogSnapshot(long size, long modifiedMillis) {
        private static StartupLogSnapshot snapshot(Path path) {
            try {
                if (!Files.isRegularFile(path)) {
                    return new StartupLogSnapshot(0L, 0L);
                }
                return new StartupLogSnapshot(
                        Files.size(path), Files.getLastModifiedTime(path).toMillis());
            } catch (IOException ignored) {
                return new StartupLogSnapshot(0L, 0L);
            }
        }
    }

    private void stopStartedProcess(ManagedProcessStore store, ManagedProcessStore.ManagedProcessFiles files, long pid)
            throws IOException {
        if (platform.isAlive(pid)) {
            stopPid(store, files, pid);
        } else {
            store.deletePid(files.pidFile());
        }
    }

    int stop(StopWorkerRequest request, PrintStream out) throws IOException {
        LocalWorkerPaths paths = LocalWorkerPaths.from(
                request.appHome(), request.configDir(), request.workspaceRoot(), request.stateHome(), environment);
        ConnectedBoardManifest manifest = loadLifecycleManifest(paths);
        List<ConnectedBoard> boards = selectForStop(manifest, request.board(), request.workflow());
        var store = new ManagedProcessStore(paths.stateHome());
        if (boards.isEmpty()) {
            stopPidFiles(paths, store, out);
            return 0;
        }
        for (ConnectedBoard board : boards) {
            stop(paths, store, board, out);
        }
        return 0;
    }

    void stop(LocalWorkerPaths paths, ConnectedBoard board, PrintStream out) throws IOException {
        stop(paths, new ManagedProcessStore(paths.stateHome()), board, out);
    }

    int disconnect(StopWorkerRequest request, PrintStream out) throws IOException {
        LocalWorkerPaths paths = LocalWorkerPaths.from(
                request.appHome(), request.configDir(), request.workspaceRoot(), request.stateHome(), environment);
        return disconnect(request, paths.manifestPath(), out);
    }

    int disconnect(StopWorkerRequest request, Path manifestPath, PrintStream out) throws IOException {
        LocalWorkerPaths paths = LocalWorkerPaths.from(
                request.appHome(), request.configDir(), request.workspaceRoot(), request.stateHome(), environment);
        var repository = new ConnectedBoardRepository(manifestPath);
        try (var ignored = repository.lock()) {
            ConnectedBoardManifest manifest = repository.loadForLifecycle();
            ConnectedBoard board =
                    ConnectedWorkflowResolver.select(manifest, request.board(), request.workflow(), "disconnect");
            var store = new ManagedProcessStore(paths.stateHome());
            var files = store.files(board.workflowPath());
            Files.createDirectories(paths.stateHome());
            try (var _ = acquireProcessLock(files)) {
                stopLocked(paths, store, board, out, files);
                repository.save(manifest.withoutBoard(board.boardId()));
            }
            forgetImportAttempt(paths, store, board);
            out.println("Disconnected " + DisplayNames.quotedName(board.boardName()) + ". Trello board unchanged.");
            return 0;
        }
    }

    void rotateLogsForReplacedBoards(LocalWorkerPaths paths, ConnectedBoard board, List<ConnectedBoard> replacedBoards)
            throws IOException {
        new ManagedProcessStore(paths.stateHome()).rotateLogsForReplacedBoards(board, replacedBoards);
    }

    boolean canStopManagedWorker(LocalWorkerPaths paths, ConnectedBoard board) throws IOException {
        var store = new ManagedProcessStore(paths.stateHome());
        ManagedProcessStore.ManagedProcessFiles files = store.files(board.workflowPath());
        Long pid = store.readPid(files.pidFile());
        return pid != null && platform.isAlive(pid) && platform.isManaged(pid, paths.appHome(), board.workflowPath());
    }

    /// True when stop would actually stop a running worker for this board: either a managed pid
    /// file exists, or the board is healthy without a pid file and reports a worker pid that
    /// verifies as managed for this install. Setup flows use this to decide whether a replaced
    /// board needs a restart after its worker was stopped.
    boolean canStopRunningWorker(LocalWorkerPaths paths, ConnectedBoard board) throws IOException {
        if (canStopManagedWorker(paths, board)) {
            return true;
        }
        BoardHealth health = recoveryHealth(board);
        return health.kind() == BoardHealthKind.SAME_WORKFLOW
                && verifiedManagedWorkerPid(paths, board, health).isPresent();
    }

    int status(WorkerStatusRequest request, PrintStream out) throws IOException {
        LocalWorkerPaths paths = LocalWorkerPaths.from(
                request.appHome(), request.configDir(), request.workspaceRoot(), request.stateHome(), environment);
        ConnectedBoardManifest manifest = loadLifecycleManifest(paths);
        List<ConnectedBoard> boards = selectForStatus(manifest, request.board(), request.workflow());
        if (boards.isEmpty()) {
            printPidFileStatus(paths, out);
            return 0;
        }
        var store = new ManagedProcessStore(paths.stateHome());
        Set<String> duplicateBoardNames = duplicateBoardNames(boards);
        for (ConnectedBoard board : boards) {
            String boardLabel = statusBoardLabel(board, duplicateBoardNames);
            try {
                printWorkflowStatus(paths, store, board, boardLabel, out);
            } catch (TrelloBoardSetupException failure) {
                out.println("invalid " + boardLabel + " local status configuration (" + failure.code() + ")");
            } catch (RuntimeException failure) {
                out.println("invalid " + boardLabel + " local status evidence (setup_status_evidence_unavailable)");
            }
        }
        return 0;
    }

    private void printWorkflowStatus(
            LocalWorkerPaths paths,
            ManagedProcessStore store,
            ConnectedBoard board,
            String boardLabel,
            PrintStream out) {
        ManagedProcessStore.ManagedProcessFiles files = store.files(board.workflowPath());
        WorkflowValidation workflowDiagnostics = workflowConfig.diagnosticsValidation(
                board.workflowPath(), WorkflowEnvironmentResolver.resolver(environment, board.envPath()));
        if (!workflowDiagnostics.ok()) {
            out.println(
                    "invalid " + boardLabel + " " + workflowDiagnostics.message() + " in that board's workflow file");
            return;
        }
        Long pid = store.readPid(files.pidFile());
        BoardHealth health = healthChecker.boardHealth(board);
        boolean livePid = pid != null && platform.isAlive(pid);
        boolean managedPid = livePid && platform.isManaged(pid, paths.appHome(), board.workflowPath());
        if (managedPid) {
            printManagedStatus(boardLabel, pid, health, out);
            return;
        }
        verifiedManagedWorkerPid(paths, board, health)
                .ifPresentOrElse(
                        verifiedPid -> printVerifiedWorkerStatus(boardLabel, pid, health, verifiedPid, out),
                        () -> printUnverifiedStatus(paths, files, boardLabel, pid, livePid, health, out));
    }

    private static void printManagedStatus(String boardLabel, long pid, BoardHealth health, PrintStream out) {
        boolean matchingEndpointPid = health.kind() == BoardHealthKind.SAME_WORKFLOW
                && health.workerPid()
                        .filter(reportedPid -> reportedPid.equals(pid))
                        .isPresent();
        if (matchingEndpointPid) {
            out.println(
                    "running " + boardLabel + " pid=" + pid + " " + LocalHealthChecker.localServerUrl(health.port()));
            return;
        }
        String reason = health.kind() == BoardHealthKind.SAME_WORKFLOW
                ? "WORKER_PID_MISMATCH"
                : health.kind().toString();
        out.println("unhealthy " + boardLabel + " pid=" + pid + " " + LocalHealthChecker.localServerUrl(health.port())
                + " (" + reason + ")");
    }

    private static void printVerifiedWorkerStatus(
            String boardLabel, Long recordedPid, BoardHealth health, long verifiedPid, PrintStream out) {
        String tracking = recordedPid == null ? "untracked, no managed pid" : "stale managed pid=" + recordedPid;
        out.println("running " + boardLabel + " pid=" + verifiedPid + " "
                + LocalHealthChecker.localServerUrl(health.port()) + " (" + tracking + ")");
    }

    private static void printUnverifiedStatus(
            LocalWorkerPaths paths,
            ManagedProcessStore.ManagedProcessFiles files,
            String boardLabel,
            Long pid,
            boolean livePid,
            BoardHealth health,
            PrintStream out) {
        if (livePid) {
            out.println("stale " + boardLabel + " pid=" + pid + " does not belong to this install pid_file_token="
                    + pathToken(paths, files.pidFile()));
        } else if (health.kind() == BoardHealthKind.SAME_WORKFLOW) {
            out.println("unhealthy " + boardLabel + " " + LocalHealthChecker.localServerUrl(health.port())
                    + " (UNVERIFIED_WORKER_PID)");
        } else if (health.kind() == BoardHealthKind.STOPPED) {
            out.println("stopped " + boardLabel);
        } else {
            out.println("unhealthy " + boardLabel + " " + LocalHealthChecker.localServerUrl(health.port()) + " ("
                    + health.kind() + ")");
        }
    }

    private static Set<String> duplicateBoardNames(List<ConnectedBoard> boards) {
        Set<String> seen = new HashSet<>();
        Set<String> duplicates = new HashSet<>();
        for (ConnectedBoard board : boards) {
            if (!seen.add(board.boardName())) {
                duplicates.add(board.boardName());
            }
        }
        return duplicates;
    }

    private static String statusBoardLabel(ConnectedBoard board, Set<String> duplicateBoardNames) {
        String label = DisplayNames.quotedName(board.boardName());
        if (!duplicateBoardNames.contains(board.boardName())) {
            return label;
        }
        // Duplicate connected board names need a safe disambiguator so the user can pick the right
        // --board or --workflow selector.
        return label + " [" + DisplayNames.escapedText(board.boardKey()) + " "
                + PathNames.fileName(board.workflowPath()) + "]";
    }

    int logs(WorkerLogsRequest request, PrintStream out) throws IOException {
        LocalWorkerPaths paths = LocalWorkerPaths.from(
                request.appHome(), request.configDir(), request.workspaceRoot(), request.stateHome(), environment);
        ConnectedBoardManifest manifest = loadLifecycleManifest(paths);
        ConnectedBoard board = ConnectedWorkflowResolver.select(manifest, request.board(), request.workflow(), "logs");
        ManagedProcessStore.ManagedProcessFiles files =
                new ManagedProcessStore(paths.stateHome()).files(board.workflowPath());
        List<Path> logFiles = List.of(files.stdoutLog(), files.stderrLog());
        if (!logTailer.hasLogs(logFiles)) {
            throw missingLogs(paths, board);
        }
        if (request.follow()) {
            logTailer.follow(logFiles, out);
        } else {
            logTailer.printRecent(logFiles, 100, out);
        }
        return 0;
    }

    /// Setup and `logs` can use different state homes, so the message names the searched one, and the
    /// start command passes it on so the worker writes its logs where the next `logs` call looks.
    private static TrelloBoardSetupException missingLogs(LocalWorkerPaths paths, ConnectedBoard board) {
        String shell = SetupSystemProperties.get(ShellCommandRenderer.SHELL_PROPERTY);
        Path envPath = board.envPath() == null ? paths.defaultEnvPath() : board.envPath();
        return new TrelloBoardSetupException(
                "setup_logs_missing",
                "No managed log files found in state home " + paths.stateHome() + ".\nStart the worker with:\n  "
                        + ShellCommandRenderer.startCommand(
                                ShellCommandRenderer.installedCliCommand(), envPath, board.workflowPath(), shell)
                        + ShellCommandRenderer.configAndStateArguments(
                                paths.configDir(), Optional.of(paths.stateHome()), shell));
    }

    private void stop(LocalWorkerPaths paths, ManagedProcessStore store, ConnectedBoard board, PrintStream out)
            throws IOException {
        stopWorker(paths, store, board, out);
        if (!UpdateRestartRecord.STOP_FOR_UPDATE.equals(environment.get(UpdateRestartRecord.INSTALLER_UPDATE_ENV))) {
            settleUpdateRestart(paths, board, out);
        }
    }

    /// Stops without settling whether an update still has to start the board, for a caller that starts
    /// it again.
    private void stopWorker(LocalWorkerPaths paths, ManagedProcessStore store, ConnectedBoard board, PrintStream out)
            throws IOException {
        ManagedProcessStore.ManagedProcessFiles files = store.files(board.workflowPath());
        if (!Files.isDirectory(paths.stateHome())) {
            stopLocked(paths, store, board, out, files);
        } else {
            stopWithProcessLock(paths, store, board, out, files);
        }
        forgetImportAttempt(paths, store, board);
    }

    private void stopLocked(
            LocalWorkerPaths paths,
            ManagedProcessStore store,
            ConnectedBoard board,
            PrintStream out,
            ManagedProcessStore.ManagedProcessFiles files)
            throws IOException {
        Long pid = store.readPid(files.pidFile());
        if (pid == null || !platform.isAlive(pid)) {
            store.deletePid(files.pidFile());
            if (stopHealthyUntrackedWorker(paths, store, board, out, files)) {
                return;
            }
            store.deleteWorkflowPathRecord(files);
            out.println("Symphony for Trello is already stopped for " + DisplayNames.quotedName(board.boardName()));
            return;
        }
        if (!platform.isManaged(pid, paths.appHome(), board.workflowPath())) {
            // The process is not ours, but the pid file is managed state pointing at a foreign
            // process; remove it so repeated stops do not keep reporting the same stale pid.
            out.println("Skipped unmanaged stale pid for " + DisplayNames.quotedName(board.boardName()) + " pid=" + pid
                    + " pid_file_token=" + pathToken(paths, files.pidFile()));
            if (stopHealthyUntrackedWorker(paths, store, board, out, files)) {
                return;
            }
            removeStaleProcessState(paths, store, files.pidFile(), out);
            return;
        }
        stopAndForget(store, files, pid);
        out.println("Stopped Symphony for Trello for " + DisplayNames.quotedName(board.boardName()));
    }

    private boolean stopHealthyUntrackedWorker(
            LocalWorkerPaths paths,
            ManagedProcessStore store,
            ConnectedBoard board,
            PrintStream out,
            ManagedProcessStore.ManagedProcessFiles files)
            throws IOException {
        BoardHealth health = recoveryHealth(board);
        if (health.kind() == BoardHealthKind.PORT_USED) {
            throw new TrelloBoardSetupException(
                    "setup_worker_identity_unavailable",
                    "cannot verify worker shutdown: restore the local status endpoint or stop the process from a trusted terminal before retrying");
        }
        if (health.kind() != BoardHealthKind.SAME_WORKFLOW) {
            return false;
        }
        Optional<Long> verifiedPid = verifiedManagedWorkerPid(paths, board, health);
        // Plain branching because the present branch stops the worker with checked IO.
        if (verifiedPid.isPresent()) {
            stopAndForget(store, files, verifiedPid.get());
            out.println("Stopped untracked managed worker for " + DisplayNames.quotedName(board.boardName()) + " pid="
                    + verifiedPid.get());
            return true;
        }
        throw new TrelloBoardSetupException(
                "setup_worker_untracked",
                "Cannot stop the worker for "
                        + DisplayNames.quotedName(board.boardName())
                        + " because the worker is healthy but has no managed pid. Stop the process manually, then start it again with symphony-trello start."
                        + health.workerPid()
                                .map(reportedPid -> " Reported worker pid=" + reportedPid)
                                .orElse(""));
    }

    /// A worker keeps the port it started on, so a port changed afterwards must not make it look
    /// stopped. A listener there that identifies itself as another workflow does not count; one that
    /// cannot be identified does, because it may be this worker.
    private BoardHealth recoveryHealth(ConnectedBoard board) {
        try {
            BoardHealth configured = healthChecker.boardHealth(board);
            if (configured.kind() == BoardHealthKind.SAME_WORKFLOW
                    || configured.port() == board.serverPort()
                    || !LocalPort.isValid(board.serverPort())) {
                return configured;
            }
            BoardHealth registered = registeredPortHealth(board);
            return REGISTERED_PORT_EVIDENCE.contains(registered.kind()) ? registered : configured;
        } catch (TrelloBoardSetupException failure) {
            if (!Set.of("setup_managed_port_required", "setup_invalid_http_port_override")
                            .contains(failure.code())
                    || !LocalPort.isValid(board.serverPort())) {
                throw failure;
            }
            return registeredPortHealth(board);
        }
    }

    private BoardHealth registeredPortHealth(ConnectedBoard board) {
        return healthChecker.workflowHealth(
                board.workflowPath(), board.boardId(), board.boardKey(), board.serverPort());
    }

    private void stopAndForget(ManagedProcessStore store, ManagedProcessStore.ManagedProcessFiles files, long pid)
            throws IOException {
        stopPid(store, files, pid);
        store.deleteWorkflowPathRecord(files);
    }

    private void stopPid(ManagedProcessStore store, ManagedProcessStore.ManagedProcessFiles files, long pid)
            throws IOException {
        if (!platform.stop(pid, WORKER_STOP_GRACE, WORKER_KILL_WAIT)) {
            throw new TrelloBoardSetupException("setup_stop_failed", "Managed process did not stop: pid=" + pid);
        }
        store.deletePid(files.pidFile());
    }

    private void stopWithProcessLock(
            LocalWorkerPaths paths,
            ManagedProcessStore store,
            ConnectedBoard board,
            PrintStream out,
            ManagedProcessStore.ManagedProcessFiles files)
            throws IOException {
        try (var ignored = acquireProcessLock(files)) {
            stopLocked(paths, store, board, out, files);
        }
    }

    private static ManagedFileLock acquireProcessLock(ManagedProcessStore.ManagedProcessFiles files)
            throws IOException {
        return ManagedFileLock.acquire(files.processLockFile());
    }

    private void stopPidFiles(LocalWorkerPaths paths, ManagedProcessStore store, PrintStream out) throws IOException {
        List<ManagedProcessStore.ManagedProcessFiles> candidates = store.stoppableFiles();
        if (candidates.isEmpty()) {
            out.println("No managed Symphony process found");
            return;
        }
        for (ManagedProcessStore.ManagedProcessFiles files : candidates) {
            try (var ignored = acquireProcessLock(files)) {
                stopStateFiles(paths, store, out, files);
            }
        }
    }

    private void stopStateFiles(
            LocalWorkerPaths paths,
            ManagedProcessStore store,
            PrintStream out,
            ManagedProcessStore.ManagedProcessFiles files)
            throws IOException {
        Path pidFile = files.pidFile();
        Long pid = store.readPid(pidFile);
        String label = stateFileLabel(pidFile);
        if (pid != null && platform.isAlive(pid) && platform.isManaged(pid, paths.appHome())) {
            stopAndForget(store, files, pid);
            out.println("Stopped " + label);
        } else if (pid != null && platform.isAlive(pid)) {
            out.println("Skipped unmanaged stale pid " + label + " pid=" + pid + " pid_file_token="
                    + pathToken(paths, pidFile));
            removeStaleProcessState(paths, store, pidFile, out);
        } else {
            store.deleteStoppedProcessFiles(files);
        }
    }

    /// Pid-file fallback output runs only when no boards are connected, so no board name exists;
    /// the label is the workflow file name without the internal state-file hash suffix.
    private static String stateFileLabel(Path pidFile) {
        String name = PathNames.fileName(pidFile).replaceFirst("\\.pid$", "");
        return name.replaceFirst("\\.[0-9a-f]{12}$", "");
    }

    /// Refusing to kill the unrelated process is the safety contract; state cleanup is best effort.
    /// A record deletion can fail after the PID file was removed, so failure output names the
    /// state home where either remaining file needs attention.
    private void removeStaleProcessState(
            LocalWorkerPaths paths, ManagedProcessStore store, Path pidFile, PrintStream out) {
        try {
            if (store.deleteStoppedProcessFiles(store.filesFromPidFile(pidFile))) {
                out.println("Removed the stale managed pid file. The unrelated process was not stopped.");
            } else {
                out.println("The stale managed pid file was already removed. The unrelated process was not stopped.");
            }
        } catch (IOException e) {
            out.println(SetupFailureCauses.withCause(
                    "cannot remove stale managed process state: cleanup failed; the unrelated process was not stopped",
                    e));
            String stateToken = pathToken(paths, paths.stateHome());
            out.println("Check permissions in the state home, then rerun stop. state_home_token=" + stateToken
                    + lookupHint(stateToken));
        }
    }

    private static String startupPrivateContextHint(
            LocalWorkerPaths paths, ConnectedBoard board, ManagedProcessStore.ManagedProcessFiles files) {
        String workflowToken = pathToken(paths, board.workflowPath());
        return " Private context tokens: workflow=" + workflowToken + ", stdout_log="
                + pathToken(paths, files.stdoutLog()) + ", stderr_log=" + pathToken(paths, files.stderrLog()) + "."
                + lookupHint(workflowToken);
    }

    private static String lookupHint(String token) {
        return PrivateContextTokens.lookupHint(token);
    }

    private static String pathToken(LocalWorkerPaths paths, Path path) {
        return PrivateContextTokens.pathToken(paths.configDir(), path);
    }

    private void printPidFileStatus(LocalWorkerPaths paths, PrintStream out) throws IOException {
        var store = new ManagedProcessStore(paths.stateHome());
        List<Path> pidFiles = store.pidFiles();
        if (pidFiles.isEmpty()) {
            out.println("No managed Symphony process found");
            return;
        }
        for (Path pidFile : pidFiles) {
            Long pid = store.readPid(pidFile);
            String label = stateFileLabel(pidFile);
            if (pid != null && platform.isAlive(pid) && platform.isManaged(pid, paths.appHome())) {
                out.println("untracked " + label + " pid=" + pid
                        + " (no connected workflow metadata; runtime identity not verified)");
            } else if (pid != null && platform.isAlive(pid)) {
                out.println("stale " + label + " pid=" + pid + " does not belong to this install pid_file_token="
                        + pathToken(paths, pidFile));
            } else {
                out.println("stopped " + label);
            }
        }
    }

    private static ConnectedBoardManifest loadLifecycleManifest(LocalWorkerPaths paths) throws IOException {
        return new ConnectedBoardRepository(paths.manifestPath()).loadForLifecycle();
    }

    private List<ConnectedBoard> selectForStop(
            ConnectedBoardManifest manifest, Optional<String> board, Optional<Path> workflow) {
        if (board.isPresent() || workflow.isPresent()) {
            return List.of(ConnectedWorkflowResolver.select(manifest, board, workflow, "stop"));
        }
        return manifest.boards();
    }

    private List<ConnectedBoard> selectForStatus(
            ConnectedBoardManifest manifest, Optional<String> board, Optional<Path> workflow) {
        if (board.isPresent() || workflow.isPresent()) {
            return List.of(ConnectedWorkflowResolver.select(manifest, board, workflow, "status"));
        }
        return manifest.boards();
    }

    private static ManagedProcessPlatform platformForCurrentOs() {
        return isWindows() ? new WindowsManagedProcessPlatform() : new PosixManagedProcessPlatform();
    }

    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java")
                .toString();
    }

    private static boolean isWindows() {
        return PlatformEnvironment.isWindows(System.getProperty("os.name", ""));
    }
}
