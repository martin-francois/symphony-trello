package ch.fmartin.symphony.trello.setup;

import ch.fmartin.symphony.trello.setup.TrelloBoardSetup.GitHubIntegration;
import ch.fmartin.symphony.trello.setup.TrelloBoardSetup.ImportBoardRequest;
import ch.fmartin.symphony.trello.setup.TrelloBoardSetup.NewBoardRequest;
import ch.fmartin.symphony.trello.setup.TrelloBoardSetup.WorkspaceListRequest;
import ch.fmartin.symphony.trello.telemetry.BoardOperation;
import ch.fmartin.symphony.trello.telemetry.TelemetryService;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

final class TrelloBoardSetupService {
    private final TrelloBoardSetup setup;
    private final LocalWorkerManager workerManager;
    private final Map<String, String> environment;
    private final WorkflowConfigEditor workflowConfig;

    TrelloBoardSetupService(TrelloBoardSetup setup) {
        this(setup, new LocalWorkerManager(System.getenv()), System.getenv());
    }

    TrelloBoardSetupService(TrelloBoardSetup setup, LocalWorkerManager workerManager, Map<String, String> environment) {
        this.setup = setup;
        this.workerManager = workerManager;
        this.environment = Map.copyOf(environment);
        this.workflowConfig = new WorkflowConfigEditor();
    }

    TrelloBoardSetup.NewBoardResult createRecommendedBoard(NewBoardRequest request) {
        return setup.createRecommendedBoard(request);
    }

    TrelloBoardSetup.NewBoardResult createRecommendedBoard(
            NewBoardRequest request, TrelloBoardSetupMain.BoardSetupOptions options) {
        return setup(options).createRecommendedBoard(request);
    }

    TrelloBoardSetup.ImportBoardResult importExistingBoard(ImportBoardRequest request) {
        return setup.importExistingBoard(request);
    }

    TrelloBoardSetup.ImportBoardResult importExistingBoard(
            ImportBoardRequest request, TrelloBoardSetupMain.BoardSetupOptions options) {
        return setup(options).importExistingBoard(request);
    }

    TrelloBoardSetup.RepositoryDefaults repositoryDefaults(TrelloBoardSetupMain.BoardSetupOptions options) {
        TrelloBoardSetup.RepositoryDefaults existingDefaults = options.force
                ? workflowConfig.repositoryDefaults(options.workflowPath)
                : TrelloBoardSetup.RepositoryDefaults.empty();
        return existingDefaults
                .withExplicitDefaultUrl(options.repositoryUrl)
                .withExplicitCodexReviewer(options.codexReviewer());
    }

    void preflightWorkflowWrite(Path workflowPath, boolean force) {
        setup.preflightWorkflowWrite(workflowPath, force);
    }

    void preflightConnectedBoardManifest(Path manifestPath) {
        GeneratedWorkflowStore.validateManifestPath(manifestPath);
        var boards = new ConnectedBoardRepository(manifestPath);
        try {
            boards.loadForLifecycle();
            boards.validateWritable();
        } catch (IOException exception) {
            throw manifestUnavailable(exception);
        }
    }

    ManagedFileLock connectionTransaction(Path manifestPath) throws IOException {
        return new ConnectedBoardRepository(manifestPath).lock();
    }

    /// `import-board` picks no other name for its default workflow file, so a path that belongs to
    /// another connected board stops the import like an existing file does.
    void preflightDefaultImportWorkflow(TrelloBoardSetupMain.BoardSetupOptions options, String board) {
        if (options.workflowPathExplicit || options.force) {
            return;
        }
        connectedBoards(options.manifestPath(environment))
                .otherBoardUsingWorkflow(options.workflowPath, TrelloBoardIds.parseImportBoardSelector(board))
                .ifPresent(owner -> {
                    throw new TrelloBoardSetupException(
                            "setup_workflow_exists",
                            "Workflow path already belongs to the connected board "
                                    + DisplayNames.quotedName(owner.boardName()) + ": "
                                    + options.workflowPath.toAbsolutePath().normalize()
                                    + "\nIts workflow file is missing."
                                    + " Re-run with --workflow PATH to use another path and keep that board connected.");
                });
    }

    private static ConnectedBoardManifest connectedBoards(Path manifestPath) {
        try {
            return new ConnectedBoardRepository(manifestPath).loadForLifecycle();
        } catch (IOException exception) {
            throw manifestUnavailable(exception);
        }
    }

    void preflightRequestedServerPort(Integer requestedPort, Path workflowPath, boolean force, Path manifestPath) {
        if (requestedPort == null || requestedPort == 0) {
            return;
        }

        ConnectedBoardManifest manifest = connectedBoards(manifestPath);
        Optional<ConnectedBoard> replaceableBoard = force
                ? manifest.selectWorkflow(workflowPath).filter(board -> board.serverPort() == requestedPort)
                : Optional.empty();
        ConnectedBoardManifest otherBoards = force ? manifest.withoutWorkflow(workflowPath) : manifest;
        if (otherBoards.serverPorts().contains(requestedPort)) {
            throw new TrelloBoardSetupException(
                    "setup_server_port_conflict",
                    "--server-port %d is already reserved by another connected workflow.".formatted(requestedPort));
        }
        if (setup.portInUse(requestedPort)
                && !canReuseLivePortForForcedWorkflowUpdate(manifestPath, replaceableBoard)) {
            throw new TrelloBoardSetupException(
                    "setup_server_port_conflict",
                    "--server-port %d is already in use on %s."
                            .formatted(requestedPort, LocalHealthChecker.LOOPBACK_HOST));
        }
    }

    private boolean canReuseLivePortForForcedWorkflowUpdate(
            Path manifestPath, Optional<ConnectedBoard> replaceableBoard) {
        return replaceableBoard
                .map(board -> canStopRunningWorker(manifestPath, board))
                .orElse(false);
    }

    private boolean canStopRunningWorker(Path manifestPath, ConnectedBoard board) {
        try {
            return workerManager.canStopRunningWorker(localWorkerPaths(manifestPath, board.workspaceRoot()), board);
        } catch (IOException exception) {
            return false;
        }
    }

    void persistConnectedBoard(
            TrelloBoardSetup.NewBoardResult result,
            Path envPath,
            Path workspaceRoot,
            GitHubIntegration githubIntegration,
            Path manifestPath,
            PrintStream out)
            throws IOException {
        persistConnectedBoard(
                ConnectedBoard.from(result, envPath, workspaceRoot, githubIntegration),
                result.workflowPath(),
                result.bodyInputs(),
                manifestPath,
                workspaceRoot,
                out,
                BoardOperation.CREATE);
    }

    void persistConnectedBoard(
            TrelloBoardSetup.ImportBoardResult result,
            Path envPath,
            Path workspaceRoot,
            GitHubIntegration githubIntegration,
            Path manifestPath,
            PrintStream out)
            throws IOException {
        persistConnectedBoard(
                ConnectedBoard.from(result, envPath, workspaceRoot, githubIntegration),
                result.workflowPath(),
                result.bodyInputs(),
                manifestPath,
                workspaceRoot,
                out,
                BoardOperation.IMPORT);
    }

    /// Counts the operation only for a board that was not connected before.
    private void persistConnectedBoard(
            ConnectedBoard board,
            Path workflowPath,
            GeneratedWorkflowBodyInputs bodyInputs,
            Path manifestPath,
            Path workspaceRoot,
            PrintStream out,
            BoardOperation operation)
            throws IOException {
        ConnectedBoardManifest.Registration registration = persistConnectedBoard(board, manifestPath, out);
        GeneratedWorkflowStore.recordGenerated(manifestPath, workflowPath, bodyInputs)
                .ifPresent(out::println);
        registration.count(telemetry(manifestPath, workspaceRoot, board.envPath()), operation);
    }

    /// Prints the one-time usage-reporting notice and registers the installation before a board
    /// operation, so the operation's success can be counted.
    void prepareTelemetry(Path manifestPath, Path workspaceRoot, Path envPath, PrintStream out) {
        telemetry(manifestPath, workspaceRoot, envPath).prepareForSetup(out);
    }

    TelemetryService telemetry(LocalWorkerPaths paths) {
        return TelemetryInstallations.service(paths, environment);
    }

    private TelemetryService telemetry(Path manifestPath, Path workspaceRoot, Path envPath) {
        return TelemetryInstallations.service(
                localWorkerPaths(manifestPath, workspaceRoot),
                manifestPath.toAbsolutePath().normalize(),
                envPath,
                environment);
    }

    Map<String, String> environment() {
        return environment;
    }

    void listWorkspaces(WorkspaceListRequest request, PrintStream out) {
        printWorkspaces(out, setup.listWorkspaces(request));
    }

    private ConnectedBoardManifest.Registration persistConnectedBoard(
            ConnectedBoard board, Path manifestPath, PrintStream out) throws IOException {
        boolean restartReplacedWorker;
        ConnectedBoardManifest.Registration registration;
        var boards = new ConnectedBoardRepository(manifestPath);
        try (var _ = boards.lock()) {
            registration = boards.loadForLifecycle().register(board);
            List<ConnectedBoard> replacedBoards = registration.replacedBoards();
            restartReplacedWorker = replacedBoards.stream()
                    .anyMatch(replacedBoard -> canStopRunningWorker(manifestPath, replacedBoard));
            stopReplacedBoards(manifestPath, board.workspaceRoot(), replacedBoards);
            workerManager.rotateLogsForReplacedBoards(
                    localWorkerPaths(manifestPath, board.workspaceRoot()), board, replacedBoards);
            boards.save(registration.manifest());
            registration.printDisconnectedBoards(out);
        } catch (IOException exception) {
            throw SetupFailureCauses.setupFailure(
                    "setup_manifest_write_failed",
                    "Could not update the connected-board manifest. Check the config directory permissions.",
                    exception);
        }
        if (restartReplacedWorker) {
            restartUpdatedBoardWorker(board, manifestPath, out);
        }
        return registration;
    }

    private void restartUpdatedBoardWorker(ConnectedBoard board, Path manifestPath, PrintStream out) {
        out.println("This update stopped the running worker for " + DisplayNames.quotedName(board.boardName())
                + ". Restarting it with the updated workflow.");
        LocalWorkerPaths paths = localWorkerPaths(manifestPath, board.workspaceRoot());
        Path envPath = (board.envPath() == null ? paths.defaultEnvPath() : board.envPath())
                .toAbsolutePath()
                .normalize();
        String failurePrefix = "Could not restart the worker for " + DisplayNames.quotedName(board.boardName());
        try {
            workerManager.start(paths, board, envPath, out);
        } catch (IOException exception) {
            printRestartFailure(SetupFailureCauses.withCause(failurePrefix, exception), out);
        } catch (TrelloBoardSetupException exception) {
            printRestartFailure(SetupFailureCauses.withSetupFailure(failurePrefix, exception), out);
        }
    }

    private static void printRestartFailure(String failure, PrintStream out) {
        out.println(failure);
        out.println("Start it again with the start command shown under Next.");
    }

    private static TrelloBoardSetupException manifestUnavailable(IOException exception) {
        return SetupFailureCauses.setupFailure(
                "setup_manifest_unavailable",
                "Could not read or write the connected-board manifest. Check the config directory permissions.",
                exception);
    }

    private void stopReplacedBoards(Path manifestPath, Path workspaceRoot, List<ConnectedBoard> replacedBoards) {
        if (replacedBoards.isEmpty()) {
            return;
        }
        List<Path> stoppedWorkflowPaths = new ArrayList<>();
        LocalWorkerPaths paths = localWorkerPaths(manifestPath, workspaceRoot);
        for (ConnectedBoard board : replacedBoards) {
            if (stoppedWorkflowPaths.stream().anyMatch(stopped -> PathsEqual.samePath(stopped, board.workflowPath()))) {
                continue;
            }
            try {
                workerManager.stop(
                        paths, board, new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8));
            } catch (IOException exception) {
                throw SetupFailureCauses.setupFailure(
                        "setup_stop_failed",
                        "Could not stop Symphony for " + DisplayNames.quotedName(board.boardName()),
                        exception);
            }
            stoppedWorkflowPaths.add(board.workflowPath());
        }
    }

    private LocalWorkerPaths localWorkerPaths(Path manifestPath, Path workspaceRoot) {
        Path configDir = Objects.requireNonNullElseGet(
                manifestPath.toAbsolutePath().normalize().getParent(), () -> Path.of("."));
        return LocalWorkerPaths.fromSetup(configDir, workspaceRoot, environment).withManifestPath(manifestPath);
    }

    private TrelloBoardSetup setup(TrelloBoardSetupMain.BoardSetupOptions options) {
        TrelloBoardSetup configured = setup;
        if (options.hasExplicitCodexModelRequest()) {
            configured = setup.withCodexModelOverrides(
                    setup.resolvedCodexModelSelectionDefaults(), options.codexModel(), options.codexReasoningEffort());
        }
        return configured.withConnectedBoards(
                connectedBoards(options.manifestPath(environment)), options.workflowPath, options.force);
    }

    private static void printWorkspaces(PrintStream out, List<TrelloBoardSetup.WorkspaceInfo> workspaces) {
        if (workspaces.isEmpty()) {
            out.println("No Trello workspaces found for this token.");
            return;
        }
        out.println("Trello workspaces:");
        for (TrelloBoardSetup.WorkspaceInfo workspace : workspaces) {
            out.println("  %s  %s"
                    .formatted(
                            DisplayNames.escapedText(workspace.id()),
                            DisplayNames.quotedName(workspace.displayName())));
        }
    }
}
