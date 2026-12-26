package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.CliExitCodes.SETUP_FAILURE;
import static ch.fmartin.symphony.trello.setup.InstallerScriptFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ch.fmartin.symphony.trello.setup.InstallerScriptFixture.ProcessResult;
import ch.fmartin.symphony.trello.setup.InstallerScriptFixture.PseudoTerminalResult;
import ch.fmartin.symphony.trello.telemetry.TelemetryEnvironment;
import ch.fmartin.symphony.trello.telemetry.TelemetryNotice;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(WindowsUserPathGuard.class)
@ResourceLock("windows-user-path")
final class InstallerScriptLifecycleTest {
    private static final ObjectMapper JSON = new JsonMapper();
    private static final TypeReference<LinkedHashMap<String, Object>> JSON_OBJECT = new TypeReference<>() {};

    @TempDir
    Path temporaryDirectory;

    @Test
    void posixInstallerLifecycleInstallsUpdatesStartsAndUninstallsWithTestDoubles() throws Exception {
        // given
        assumeTrue(commandExists("bash"));
        assumeTrue(commandExists("git"));
        assumeTrue(commandExists("script"));
        Path installScript = Path.of("install.sh").toAbsolutePath();
        Path uninstallScript = Path.of("uninstall.sh").toAbsolutePath();
        Path sourceRepository = createSourceRepository(temporaryDirectory);
        Path fakeBin = createFakeToolchain(temporaryDirectory);
        Path homeDirectory = temporaryDirectory.resolve("installer-home");
        Path symphonyHome = temporaryDirectory.resolve("data-home/symphony-trello");
        Path installPrefix = symphonyHome.resolve("app");
        Path configDirectory = temporaryDirectory.resolve("config-home/symphony-trello");
        Path workspaceRoot = symphonyHome.resolve("workspaces");
        Path binDirectory = temporaryDirectory.resolve("bin");
        Path stateHome = temporaryDirectory.resolve("state-home/symphony-trello");
        Path userService = homeDirectory.resolve(".config/systemd/user/symphony-trello.service");
        Path autostartEnvironment = configDirectory.resolve("autostart.env");
        Path fakeLog = temporaryDirectory.resolve("fake-tools.log");
        Map<String, String> environment = new LinkedHashMap<>(Map.of(
                "PATH",
                fakeBin + System.getProperty("path.separator") + System.getenv("PATH"),
                "HOME",
                homeDirectory.toString(),
                "USER",
                "symphony-test",
                "SYMPHONY_TRELLO_REPO_URL",
                sourceRepository.toUri().toString(),
                "SYMPHONY_TRELLO_REF",
                "main",
                "SYMPHONY_HOME",
                symphonyHome.toString(),
                "SYMPHONY_FAKE_LOG",
                fakeLog.toString(),
                "SYMPHONY_FAKE_SLOW_TERM",
                FAKE_SLOW_TERM_DELAYED,
                "TRELLO_API_KEY",
                "runtime-key-100%",
                "TRELLO_API_TOKEN",
                "runtime-token"));
        environment.put("SYMPHONY_TRELLO_CONFIG_DIR", configDirectory.toString());
        environment.put("SYMPHONY_TRELLO_WORKSPACE_ROOT", workspaceRoot.toString());
        environment.put("SYMPHONY_TRELLO_STATE_HOME", stateHome.toString());
        environment.put("SYMPHONY_TRELLO_INSTALLER_COMPLETION", "preexisting");
        environment.put(TelemetryEnvironment.DISABLED_VARIABLE, "1");

        // when
        PseudoTerminalResult install = runWithPseudoTerminal(
                environment,
                "n\napi-key\napi-token\nLifecycle Board\n",
                "bash " + shellQuote(installScript.toString()) + " --bin-dir " + shellQuote(binDirectory.toString()));
        String userServiceContentAfterInstall = Files.readString(userService);
        String autostartEnvironmentAfterInstall = Files.readString(autostartEnvironment);
        Path installedCommand = binDirectory.resolve("symphony-trello");
        String installedCommandContent = Files.readString(installedCommand);
        Path callerDirectory = temporaryDirectory.resolve("posix caller");
        Files.createDirectories(callerDirectory);
        List<ProcessResult> picocliHelpResults = new ArrayList<>();
        for (String[] command : installedPicocliHelpCommands()) {
            picocliHelpResults.add(run(environment, commandWithPrefix(installedCommand.toString(), command)));
        }
        ProcessResult directBoardSetup = run(
                environment,
                callerDirectory,
                installedCommand.toString(),
                "new-board",
                "--name",
                "Wrapper Dispatch Board",
                "--key",
                "key",
                "--token",
                "token",
                "--workflow",
                "relative workflow.md",
                "--workspace-root",
                "relative workspaces");
        ProcessResult unknownCommand = run(environment, installedCommand.toString(), "definitely-not-a-command");
        ProcessResult statusAfterInstall = run(environment, installedCommand.toString(), "status");
        ProcessResult noArgStart = run(environment, installedCommand.toString(), "start");
        Path isolatedConfigDirectory = temporaryDirectory.resolve("isolated-config");
        Path isolatedCallerDirectory = temporaryDirectory.resolve("isolated caller");
        Files.createDirectories(isolatedConfigDirectory);
        Files.createDirectories(isolatedCallerDirectory);
        Files.writeString(isolatedConfigDirectory.resolve(ConnectedBoardManifest.FILE_NAME), """
                {"boards":[{"boardId":"isolated-board","boardName":"Isolated Board","workflowPath":"%s","envPath":"%s"}]}
                """.formatted(
                        configDirectory.resolve("WORKFLOW.lifecycle-board.md"), configDirectory.resolve(".env")));
        Path isolatedConfigArgument = isolatedConfigDirectory.resolve(".");
        ProcessResult isolatedSetupLocalHelp = run(
                environment,
                isolatedCallerDirectory,
                installedCommand.toString(),
                "setup-local",
                "--config-dir",
                isolatedConfigArgument.toString(),
                "--help");
        ProcessResult isolatedSetupLocalCheck = run(
                environment,
                isolatedCallerDirectory,
                installedCommand.toString(),
                "setup-local",
                "check",
                "--config-dir",
                isolatedConfigArgument.toString());
        ProcessResult isolatedStatus = run(
                environment,
                isolatedCallerDirectory,
                installedCommand.toString(),
                "status",
                "--config-dir",
                isolatedConfigArgument.toString());
        ProcessResult isolatedDiagnostics = run(
                environment,
                isolatedCallerDirectory,
                installedCommand.toString(),
                "diagnostics",
                "--config-dir",
                isolatedConfigArgument.toString());
        Path environmentWorkspaceRoot = temporaryDirectory.resolve("environment workspaces");
        Path environmentStateHome = temporaryDirectory.resolve("environment state");
        Map<String, String> environmentPathOverrides = new LinkedHashMap<>(environment);
        environmentPathOverrides.put("SYMPHONY_TRELLO_WORKSPACE_ROOT", environmentWorkspaceRoot.toString());
        environmentPathOverrides.put("SYMPHONY_TRELLO_STATE_HOME", environmentStateHome.toString());
        ProcessResult isolatedStatusWithEnvironmentRoots = run(
                environmentPathOverrides,
                isolatedCallerDirectory,
                installedCommand.toString(),
                "status",
                "--config-dir",
                isolatedConfigArgument.toString());
        Path telemetryState = stateHome.resolve("telemetry.json");
        String telemetryPreference = "{\"format_version\":1,\"mode\":\"DISABLED\",\"preference_revision\":1}\n";
        Files.writeString(telemetryState, telemetryPreference);
        LegacyStateFiles legacyStateFiles =
                moveManagedStateFilesToLegacy(configDirectory, stateHome, List.of(".log", ".log.err"));
        ProcessResult update = run(
                environment, "bash", installScript.toString(), "--no-onboard", "--bin-dir", binDirectory.toString());
        assertThat(update.exitCode()).as(update.output()).isZero();
        MigrationObservation migration = observeMigration(legacyStateFiles, stateHome);
        ProcessResult logsAfterMigration = run(
                environment,
                installedCommand.toString(),
                "logs",
                "--workflow",
                configDirectory.resolve("WORKFLOW.lifecycle-board.md").toString());
        addSourceRepositoryCommit(sourceRepository, "UPGRADE_MARKER", "updated\n");
        ProcessResult secondUpdate = run(
                environment, "bash", installScript.toString(), "--no-onboard", "--bin-dir", binDirectory.toString());
        String markerContentAfterUpdate = Files.readString(installPrefix.resolve("UPGRADE_MARKER"));
        ProcessResult statusWhileRunning = run(environment, installedCommand.toString(), "status");
        Path pidFile = singleFile(stateHome, ".pid");
        long managedPid = Long.parseLong(Files.readString(pidFile).trim());
        ProcessResult stop = run(
                environment,
                installedCommand.toString(),
                "stop",
                "--workflow",
                configDirectory.resolve("WORKFLOW.lifecycle-board.md").toString());
        ProcessResult restart = run(environment, installedCommand.toString(), "start");
        int fakeLogLengthBeforeUninstall = Files.readString(fakeLog).length();
        Path restartedPidFile = singleFile(stateHome, ".pid");
        long restartedManagedPid =
                Long.parseLong(Files.readString(restartedPidFile).trim());
        ProcessResult uninstall =
                run(environment, "bash", uninstallScript.toString(), "--yes", "--bin-dir", binDirectory.toString());

        // then
        assertThat(install.exitCode()).isZero();
        assertThat(installedCommandContent).contains("exec java " + LocalWorkerManager.ENABLE_NATIVE_ACCESS_FLAG + " ");
        assertThat(install.transcript())
                .contains("Usage reporting disabled (" + TelemetryEnvironment.DISABLED_VARIABLE + ")");
        assertThat(fakeLog).content(StandardCharsets.UTF_8).contains(TelemetryNotice.DISABLE_ARGUMENTS + " --yes");
        assertThat(install.transcript())
                .containsSubsequence(
                        "Install plan",
                        "[1/4] Checking prerequisites",
                        "Codex CLI is installed but not logged in.",
                        "Can this machine open a browser for Codex login?",
                        "RUN  codex login --device-auth",
                        "OK  Codex CLI logged in",
                        "[2/4] Installing Symphony",
                        "OK  Command installed",
                        "[3/4] Running setup",
                        "OK  Setup complete",
                        "[4/4] Starting managed workers",
                        "User systemd service enabled: symphony-trello.service",
                        "User lingering enabled for reboot autostart.",
                        "You're good to go - your Trello board is now a queue for Codex work.")
                .doesNotContain("Device auth");
        assertThat(install.transcript())
                .containsOnlyOnce("You're good to go - your Trello board is now a queue for Codex work.");
        assertThat(install.transcript().stripTrailing())
                .containsSubsequence(
                        "symphony-trello logs --workflow '" + configDirectory.resolve("WORKFLOW.lifecycle-board.md")
                                + "'",
                        " tutorial --offer",
                        GuidedTutorial.OFFER_PROMPT,
                        "You can start it later with:")
                .endsWith("symphony-trello tutorial");
        assertThat(userServiceContentAfterInstall)
                .contains(
                        "Description=Symphony for Trello managed local workers",
                        "Type=oneshot",
                        "RemainAfterExit=yes",
                        "Environment=\"PATH=",
                        "EnvironmentFile=-" + autostartEnvironment,
                        "symphony-trello\" start --all",
                        "symphony-trello\" stop",
                        "Restart=on-failure",
                        "SuccessExitStatus=3",
                        "RestartSec=10s",
                        "StartLimitBurst=12",
                        "StartLimitIntervalSec=300");
        assertThat(autostartEnvironmentAfterInstall)
                .contains(
                        "Installer-managed Symphony for Trello autostart environment.",
                        "SYMPHONY_HOME=\"" + symphonyHome + "\"",
                        "TRELLO_API_KEY=\"runtime-key-100%\"",
                        "TRELLO_API_TOKEN=\"runtime-token\"")
                .doesNotContain("\nHOME=", "\nUSER=", "SYMPHONY_TRELLO_INSTALLER_COMPLETION");
        assertThat(picocliHelpResults).allSatisfy(result -> {
            assertThat(result.exitCode()).as(result.output()).isZero();
            assertThat(result.output()).containsAnyOf("Usage: symphony-trello", "symphony-trello " + FAKE_APP_VERSION);
        });
        assertThat(directBoardSetup.exitCode()).as(directBoardSetup.output()).isZero();
        assertThat(unknownCommand.exitCode()).isEqualTo(SETUP_FAILURE);
        assertThat(unknownCommand.output())
                .contains("setup_failed code=setup_invalid_arguments")
                .contains("Unmatched argument: 'definitely-not-a-command'")
                .doesNotContain("at index", "from index");
        assertThat(statusAfterInstall.output())
                .contains("running WORKFLOW.lifecycle-board.md pid=")
                .doesNotContain("running WORKFLOW.lifecycle-board.md.");
        assertThat(noArgStart.output()).contains("already running", "WORKFLOW.lifecycle-board.md");
        assertThat(isolatedSetupLocalHelp.exitCode())
                .as(isolatedSetupLocalHelp.output())
                .isZero();
        assertThat(isolatedSetupLocalCheck.output())
                .doesNotContain("setup-local check does not support --workspace-root");
        assertThat(isolatedStatus.exitCode()).as(isolatedStatus.output()).isZero();
        assertThat(isolatedDiagnostics.exitCode())
                .as(isolatedDiagnostics.output())
                .isZero();
        assertThat(isolatedStatusWithEnvironmentRoots.exitCode())
                .as(isolatedStatusWithEnvironmentRoots.output())
                .isZero();
        assertThat(update.exitCode()).isZero();
        assertSuccessfulMigration(migration, "POSIX");
        assertThat(logsAfterMigration.exitCode())
                .as(logsAfterMigration.output())
                .isZero();
        assertThat(secondUpdate.exitCode()).isZero();
        assertThat(install.transcript()).doesNotContain("Checking generated workflows...");
        assertThat(update.output()).contains("Checking generated workflows...");
        assertThat(fakeLog)
                .content()
                .contains("TrelloBoardSetupMain migrate-workflows --from-version " + FAKE_APP_VERSION
                        + " --non-interactive");
        assertThat(telemetryState)
                .as("an installer rerun leaves the stored usage-reporting preference untouched")
                .content()
                .isEqualTo(telemetryPreference);
        assertThat(markerContentAfterUpdate).isEqualTo("updated\n");
        assertThat(statusWhileRunning.output())
                .contains("running WORKFLOW.lifecycle-board.md pid=")
                .doesNotContain("running WORKFLOW.lifecycle-board.md.");
        assertThat(stop.exitCode()).isZero();
        assertThat(stop.output())
                .contains("Stopped WORKFLOW.lifecycle-board.md")
                .doesNotContain("Stopped WORKFLOW.lifecycle-board.md.");
        assertThat(processStopsWithin(managedPid, 5))
                .as("the managed process stops within 5 seconds")
                .isTrue();
        assertThat(restart.exitCode()).isZero();
        assertThat(restart.output()).contains("Started Symphony for Trello");
        assertThat(uninstall.exitCode()).isZero();
        assertThat(uninstall.output())
                .contains("STOP", "REMOVE  " + binDirectory.resolve("symphony-trello"), "REMOVE  " + userService);
        String fakeLogAfterUninstall = Files.readString(fakeLog);
        String fakeLogDuringUninstall = fakeLogAfterUninstall.substring(fakeLogLengthBeforeUninstall);
        assertUninstallStoppedWorkerBeforeDisablingService(
                uninstall, fakeLogDuringUninstall, "WORKFLOW.lifecycle-board.md", restartedManagedPid);
        assertThat(userService).doesNotExist();
        assertThat(autostartEnvironment).doesNotExist();
        assertThat(processStopsWithin(restartedManagedPid, 5))
                .as("the restarted managed process stops during uninstall within 5 seconds")
                .isTrue();
        assertThat(installPrefix).doesNotExist();
        assertThat(binDirectory.resolve("symphony-trello")).doesNotExist();
        assertThat(configDirectory).exists();
        assertThat(configDirectory.resolve(".env"))
                .content(StandardCharsets.UTF_8)
                .contains("TRELLO_API_KEY=api-key");
        assertThat(configDirectory.resolve("WORKFLOW.lifecycle-board.md")).exists();
        assertThat(configDirectory.resolve(ConnectedBoardManifest.FILE_NAME))
                .content(StandardCharsets.UTF_8)
                .contains(configDirectory.resolve("WORKFLOW.lifecycle-board.md").toString());
        assertThat(workspaceRoot).exists();
        assertThat(stateHome).exists();
        ProcessResult cleanup = run(
                environment,
                "bash",
                uninstallScript.toString(),
                "--yes",
                "--yes-local-data",
                "--remove-config",
                "--remove-workspaces",
                "--remove-state",
                "--bin-dir",
                binDirectory.toString());
        assertThat(cleanup.exitCode()).isZero();
        assertThat(cleanup.output())
                .contains("REMOVE  " + configDirectory, "REMOVE  " + workspaceRoot, "REMOVE  " + stateHome);
        assertThat(configDirectory).doesNotExist();
        assertThat(workspaceRoot).doesNotExist();
        assertThat(stateHome).doesNotExist();
        assertThat(regularFilesUnder(binDirectory)).isEmpty();
        assertThat(fakeLog)
                .content()
                .contains(
                        "codex login --device-auth",
                        "setup-local key=api-key token=api-token board=Lifecycle Board",
                        "systemctl --user show-environment",
                        "systemctl --user daemon-reload",
                        "systemctl --user enable symphony-trello.service",
                        "systemctl --user restart symphony-trello.service",
                        "loginctl enable-linger",
                        "systemctl --user disable --now symphony-trello.service",
                        "setup-cli",
                        "setup-cli cwd=" + callerDirectory,
                        "-Dsymphony.trello.config.dir=" + configDirectory,
                        "new-board --name Wrapper Dispatch Board",
                        "--workflow relative workflow.md",
                        "--workspace-root relative workspaces",
                        "dotenv=" + configDirectory.resolve(".env"),
                        "definitely-not-a-command",
                        "mvnw -q -f " + installPrefix.resolveSibling(".symphony-source."),
                        "pom.xml -DskipTests clean package",
                        "completion_mode=defer",
                        "jar-start",
                        "app-present-before-exit",
                        "jar-stopped")
                .doesNotContain("new-board --workflow");
        assertThat(fakeLog).content().containsSubsequence("completion_mode=defer", "completion_mode=print");
        List<String> managedStartInvocations = Files.readString(fakeLog)
                .lines()
                .filter(line -> line.contains("TrelloBoardSetupMain start"))
                .filter(line -> line.contains(" --workflow ") || line.contains(" --all "))
                .toList();
        assertThat(managedStartInvocations)
                .isNotEmpty()
                .allSatisfy(line -> assertThat(line)
                        .contains("--state-home " + stateHome, "completion_mode=")
                        .doesNotContain(
                                "completion_mode=preexisting", "completion_mode=defer", "completion_mode=print"));
        List<String> isolatedInvocations = Files.readString(fakeLog)
                .lines()
                .filter(line -> line.startsWith("setup-cli "))
                .filter(line -> line.contains("TrelloBoardSetupMain status")
                        || line.contains("TrelloBoardSetupMain diagnostics"))
                .filter(line -> line.contains("--config-dir " + isolatedConfigArgument))
                .filter(line -> line.contains("--workspace-root " + isolatedConfigDirectory.resolve("workspaces")))
                .toList();
        assertThat(isolatedInvocations)
                .allSatisfy(line -> assertThat(line)
                        .contains(
                                "--workspace-root " + isolatedConfigDirectory.resolve("workspaces"),
                                "--state-home " + isolatedConfigDirectory.resolveSibling("state"))
                        .doesNotContain(
                                "--workspace-root " + isolatedConfigArgument.resolve("workspaces"),
                                "--state-home " + isolatedConfigArgument.resolveSibling("state"),
                                "--workspace-root " + workspaceRoot,
                                "--state-home " + stateHome))
                .hasSize(2);
        List<String> isolatedSetupLocalInvocations = Files.readString(fakeLog)
                .lines()
                .filter(line -> line.startsWith("setup-cli "))
                .filter(line -> line.contains("TrelloBoardSetupMain setup-local"))
                .filter(line -> line.contains("--config-dir " + isolatedConfigArgument))
                .filter(line -> line.contains("--help"))
                .toList();
        assertThat(isolatedSetupLocalInvocations)
                .singleElement()
                .satisfies(line -> assertThat(line)
                        .contains("--workspace-root " + isolatedConfigDirectory.resolve("workspaces"))
                        .doesNotContain(
                                "--workspace-root " + isolatedConfigArgument.resolve("workspaces"),
                                " state_env=" + isolatedConfigDirectory.resolveSibling("state") + " ",
                                "--workspace-root " + workspaceRoot));
        List<String> isolatedSetupLocalCheckInvocations = Files.readString(fakeLog)
                .lines()
                .filter(line -> line.startsWith("setup-cli "))
                .filter(line -> line.contains("TrelloBoardSetupMain setup-local"))
                .filter(line -> line.contains("check"))
                .filter(line -> line.contains("--config-dir " + isolatedConfigArgument))
                .toList();
        assertThat(isolatedSetupLocalCheckInvocations)
                .singleElement()
                .satisfies(line -> assertThat(line)
                        .doesNotContain(
                                "--workspace-root " + isolatedConfigDirectory.resolve("workspaces"),
                                "--workspace-root " + isolatedConfigArgument.resolve("workspaces"),
                                "--workspace-root " + workspaceRoot));
        List<String> environmentRootInvocations = Files.readString(fakeLog)
                .lines()
                .filter(line -> line.startsWith("setup-cli "))
                .filter(line -> line.contains("TrelloBoardSetupMain status"))
                .filter(line -> line.contains("--config-dir " + isolatedConfigArgument))
                .filter(line -> line.contains("--workspace-root " + environmentWorkspaceRoot))
                .toList();
        assertThat(environmentRootInvocations)
                .singleElement()
                .satisfies(line -> assertThat(line)
                        .contains("--state-home " + environmentStateHome)
                        .doesNotContain(
                                "--workspace-root " + isolatedConfigDirectory.resolve("workspaces"),
                                "--state-home " + isolatedConfigDirectory.resolveSibling("state"),
                                "--workspace-root " + workspaceRoot,
                                "--state-home " + stateHome));
    }

    @Test
    void posixUninstallerKillsWorkerThatOutlastsTermGraceBeforeDisablingService() throws Exception {
        // given
        assumeTrue(commandExists("bash"));
        Path fakeBin = createFakeToolchain(temporaryDirectory);
        Path homeDirectory = temporaryDirectory.resolve("outlasting-home");
        Path symphonyHome = temporaryDirectory.resolve("outlasting-symphony-home");
        Path app = symphonyHome.resolve("app").toAbsolutePath().normalize();
        Path stateHome = symphonyHome.resolve("state");
        Path userService = homeDirectory.resolve(".config/systemd/user/symphony-trello.service");
        Path fakeLog = temporaryDirectory.resolve("fake-tools.log");
        Files.createDirectories(app.resolve("target/quarkus-app"));
        Files.writeString(app.resolve(".symphony-trello-install"), "marker");
        Files.createDirectories(stateHome);
        Files.createDirectories(userService.getParent());
        Files.writeString(userService, "[Unit]\n");
        // The worker's TERM handler never finishes, so the uninstaller's grace always runs out while it is
        // still inside the handler: the interleaving behind #778, forced instead of left to host load.
        ProcessBuilder workerBuilder = new ProcessBuilder(
                        fakeBin.resolve("java").toString(),
                        "-Dsymphony.trello.managed.app_home=" + app,
                        "-jar",
                        app.resolve("target/quarkus-app/quarkus-run.jar").toString())
                .directory(app.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        workerBuilder.environment().put("SYMPHONY_FAKE_LOG", fakeLog.toString());
        workerBuilder.environment().put("SYMPHONY_FAKE_SLOW_TERM", FAKE_SLOW_TERM_UNTIL_KILLED);
        Process worker = workerBuilder.start();
        try {
            assertThat(fileContainsWithin(fakeLog, "jar-start pid=" + worker.pid() + " ", FAKE_WORKER_READY_SECONDS))
                    .as(
                            "the fake worker installs its TERM handler and reports jar-start within %s seconds",
                            FAKE_WORKER_READY_SECONDS)
                    .isTrue();
            Files.writeString(
                    stateHome.resolve("WORKFLOW.outlasting.md.abcdef123456.pid"), Long.toString(worker.pid()));
            Map<String, String> environment = Map.of(
                    "PATH",
                    fakeBin + System.getProperty("path.separator") + System.getenv("PATH"),
                    "HOME",
                    homeDirectory.toString(),
                    "SYMPHONY_HOME",
                    symphonyHome.toString(),
                    "SYMPHONY_FAKE_LOG",
                    fakeLog.toString());

            // when
            ProcessResult uninstall = run(environment, "bash", "uninstall.sh", "--yes", "--prefix", app.toString());

            // then
            assertThat(uninstall.exitCode()).as(uninstall.output()).isZero();
            assertThat(uninstall.output()).contains("KILL  pid=" + worker.pid() + " did not stop after SIGTERM");
            String fakeLogAfterUninstall = Files.readString(fakeLog);
            assertUninstallStoppedWorkerBeforeDisablingService(
                    uninstall, fakeLogAfterUninstall, "WORKFLOW.outlasting.md", worker.pid());
            assertThat(fakeLogAfterUninstall)
                    .as("the worker was killed inside its TERM handler, after the app check and before jar-stopped")
                    .contains("app-present-before-exit")
                    .doesNotContain("jar-stopped");
            assertThat(app).doesNotExist();
            assertThat(userService).doesNotExist();
        } finally {
            worker.destroyForcibly();
        }
    }

    /// Windows PowerShell 5 reads a script without a byte order mark in the system code page.
    private static ProcessResult runWindowsPowerShellScript(String launcher, Path script) throws Exception {
        Files.writeString(script, "\uFEFF" + Files.readString(script));
        return run(Map.of(), launcher, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script.toString());
    }

    private static void assertRefusedBeforeStopping(ProcessResult result, Path stopProof) {
        result.assertSuccess();
        assertThat(result.output()).contains("cannot migrate managed worker state", "selected configuration");
        assertThat(stopProof).as("no worker stops before every root is checked").doesNotExist();
    }

    /// Defines functions of a script without running it. Without names it defines all of them, so a new
    /// call between them cannot fail as an unknown command, and the strict mode reports a variable that
    /// the test forgot to set. The test then replaces the functions that it does not want.
    private static String scriptFunctions(String script, String... names) {
        var selected = new StringJoiner(", ");
        for (String name : names) {
            selected.add(powerShellLiteral(name));
        }
        return """
                $ErrorActionPreference = 'Stop'
                $tokens = $null
                $errors = $null
                $ast = [Management.Automation.Language.Parser]::ParseFile(%s, [ref]$tokens, [ref]$errors)
                $names = @(%s)
                if (-not $names) { Set-StrictMode -Version 1 }
                foreach ($function in $ast.FindAll({ param($node)
                  $node -is [Management.Automation.Language.FunctionDefinitionAst] -and (-not $names -or $node.Name -in $names)
                }, $false)) { . ([scriptblock]::Create($function.Extent.Text)) }
                """.formatted(powerShellLiteral(Path.of(script).toAbsolutePath().toString()), selected);
    }

    /// `java -version` and `codex login status` report success on stderr, and `schtasks.exe` reports a missing task
    /// there.
    @ParameterizedTest
    @ValueSource(strings = {"pwsh", "powershell.exe"})
    void powershellScriptsAcceptProgramsThatReportOnStderrOnWindows(String launcher) throws Exception {
        // given
        assumeTrue(isWindows());
        Path bin = Files.createDirectories(temporaryDirectory.resolve("stderr-bin"));
        Files.writeString(bin.resolve("java.cmd"), "@echo openjdk version \"25.0.1\" 2026-04-21 1>&2\r\n");
        Files.writeString(bin.resolve("javac.cmd"), "@echo javac 25.0.1 1>&2\r\n");
        Files.writeString(bin.resolve("codex.cmd"), "@echo Logged in using ChatGPT 1>&2\r\n");
        Files.writeString(bin.resolve("missing-task.cmd"), "@echo ERROR: no such task 1>&2\r\n@exit /b 1\r\n");
        Path script = temporaryDirectory.resolve("native-stderr.ps1");
        // Each script brings its own Invoke-NativeCommand, so each gets its own scope.
        Files.writeString(script, """
                $env:PATH = %s + ';' + $env:PATH
                & {
                %s
                Write-Output "java=$(Test-Java25) codex=$(Test-CodexAuthenticated)"
                }
                & {
                %s
                function schtasks.exe { & missing-task.cmd }
                function Write-Status {}
                $DryRun = $false
                $StartupCommandPath = $AutostartScriptPath = $AutostartEnvironmentPath = Join-Path $PSScriptRoot 'missing'
                Remove-WindowsAutostart
                Write-Output 'task-removal=done'
                }
                """.formatted(
                        powerShellLiteral(bin.toString()),
                        scriptFunctions(
                                "install.ps1",
                                "Invoke-NativeCommand",
                                "Test-Command",
                                "Test-Java25",
                                "Test-CodexAuthenticated"),
                        scriptFunctions("uninstall.ps1", "Invoke-NativeCommand", "Remove-WindowsAutostart")));

        // when
        ProcessResult result = runWindowsPowerShellScript(launcher, script);

        // then
        result.assertSuccess();
        assertThat(result.output()).contains("java=True codex=True", "task-removal=done");
    }

    @ParameterizedTest
    @ValueSource(strings = {"pwsh", "powershell.exe"})
    void powershellUpdateSwapsTheAppOrPutsThePreviousOneBackOnWindows(String launcher) throws Exception {
        // given
        assumeTrue(isWindows());
        Path script = temporaryDirectory.resolve("app-swap.ps1");
        Path app = Files.createDirectories(temporaryDirectory.resolve("swap [x]/app"));
        Files.writeString(app.resolve("version.txt"), "old");
        Files.createFile(app.resolve(".symphony-trello-install"));
        Path staged = Files.createDirectories(temporaryDirectory.resolve("swap [x]/staged"));
        Files.writeString(staged.resolve("version.txt"), "new");
        Files.writeString(script, """
                %s
                function Assert-NoWorkerStartedDuringUpdate {
                  if ($WorkerStartsOffline -and -not (Test-Path -LiteralPath $Prefix)) { throw 'worker started offline' }
                }
                function Write-Status {}
                function Invoke-Step($Label, $Action) { & $Action }
                $InstallerMarker = '.symphony-trello-install'
                $InstallSource = 'release-archive'
                $SourceCheckout = $null
                $AppReplaced = $false
                $UpdatingExistingApp = $true
                $Prefix = %s
                Initialize-AppSwapPaths
                $StagedApp = %s
                $WorkerStartsOffline = $true
                $failed = ''
                try { Install-StagedApp } catch { $failed = $_.Exception.Message }
                $restored = Restore-PreviousApp
                $versions = @([IO.File]::ReadAllText((Join-Path $Prefix 'version.txt')))
                $WorkerStartsOffline = $false
                Install-StagedApp
                $versions += [IO.File]::ReadAllText((Join-Path $Prefix 'version.txt'))
                Write-Output "failed=$failed restored=$restored versions=$($versions -join ',')"
                """.formatted(
                        scriptFunctions("install.ps1"),
                        powerShellLiteral(app.toString()),
                        powerShellLiteral(staged.toString())));

        // when
        ProcessResult result = runWindowsPowerShellScript(launcher, script);

        // then
        result.assertSuccess();
        assertThat(result.output()).contains("failed=worker started offline restored=True versions=old,new");
        assertThat(regularFilesUnder(app.getParent()))
                .containsExactlyInAnyOrder(app.resolve("version.txt"), app.resolve(".symphony-trello-install"));
    }

    @Test
    void powershellInstallerStartsWorkersWithoutWaitingForAScheduledTaskOnWindows() throws Exception {
        // given
        assumeTrue(isWindows());
        Path script = temporaryDirectory.resolve("immediate-start.ps1");
        Path proof = temporaryDirectory.resolve("started.txt");
        Path bin = Files.createDirectory(temporaryDirectory.resolve("bin"));
        Files.writeString(
                bin.resolve("symphony-trello.ps1"),
                "[IO.File]::WriteAllText(" + powerShellLiteral(proof.toString()) + ", ($args -join ' '))");
        Files.writeString(script, """
                %s
                function Write-AutostartLauncher {}
                function Install-ScheduledTaskAutostart { return '' }
                function Start-ScheduledTask {}
                function Write-Status {}
                function Invoke-Step($Label, $Action) { & $Action }
                $DryRun = $false
                $NoOnboard = $false
                $RestartWorkflows = @()
                $ScheduledTaskName = 'Synthetic deferred task'
                $BinDir = %s
                Start-ManagedWorkers
                """.formatted(scriptFunctions("install.ps1"), powerShellLiteral(bin.toString())));

        // when
        ProcessResult result = run(Map.of(), "pwsh", "-NoProfile", "-File", script.toString());

        // then
        result.assertSuccess();
        assertThat(proof).hasContent("start --all");
    }

    @CsvSource({"pwsh,3,3", "pwsh,2,1", "powershell.exe,3,3", "powershell.exe,2,1"})
    @ParameterizedTest
    void powershellInstallerReportsAMissingCardHelperSeparatelyOnWindows(
            String launcher, int startStatus, int expectedStatus) throws Exception {
        // given
        assumeTrue(isWindows());
        Path script = temporaryDirectory.resolve("missing-helper.ps1");
        Path bin = Files.createDirectory(temporaryDirectory.resolve("bin"));
        Files.writeString(bin.resolve("symphony-trello.ps1"), "exit " + startStatus);
        Files.writeString(script, """
                trap { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }
                %s
                function Enable-WindowsAutostart { return $true }
                function Write-Status {}
                function Clear-RestartRecord { [Console]::Error.WriteLine('restart record cleared') }
                $DryRun = $false
                $NoOnboard = $false
                $RestartWorkflows = @()
                $CardHelperNotStartedExitCode = 3
                $CardHelperRestartFailed = $false
                $global:SymphonyTrelloUpdateLock = $null
                $InstalledCommand = 'symphony-trello'
                $BinDir = %s
                Start-ManagedWorkers
                """.formatted(scriptFunctions("install.ps1"), powerShellLiteral(bin.toString())));

        // when
        ProcessResult result = runWindowsPowerShellScript(launcher, script);

        // then
        assertThat(result.exitCode()).as(result.output()).isEqualTo(expectedStatus);
        assertThat(result.output().contains("then run: symphony-trello card-helper start"))
                .as("only a missing card helper has the helper recovery:%n%s", result.output())
                .isEqualTo(startStatus == 3);
        assertThat(result.output()).contains(startStatus == 3 ? "restart record cleared" : "exit code " + startStatus);
    }

    @CsvSource({"pwsh,false", "pwsh,true", "powershell.exe,false", "powershell.exe,true"})
    @ParameterizedTest
    void powershellLegacyMigrationRejectsAnotherConfigurationBeforeStoppingOnWindows(
            String launcher, boolean normalizedCommand) throws Exception {
        // given
        assumeTrue(isWindows());
        Path script = temporaryDirectory.resolve("shared-legacy.ps1");
        Path proof = temporaryDirectory.resolve("stop-invoked.txt");
        Files.writeString(script, """
                $ErrorActionPreference = 'Stop'
                %s
                function Test-WindowsPlatform { return $true }
                function Get-Process { return @{ Id = 42 } }
                function Get-CimInstance($Class, $Filter) {
                  $workflow = if ($Filter -match '41$') { $WorkflowA } else { $WorkflowB }
                  if ($NormalizeWorkflow) { $workflow = [IO.Path]::GetFullPath($workflow) }
                  return @{ CommandLine = 'java "-Dsymphony.trello.managed.app_home=' + $Prefix +
                    '" -jar "' + (Join-Path $Prefix 'target\\quarkus-app\\quarkus-run.jar') + '" "' + $workflow + '"' }
                }
                function Invoke-Step($Label, $Action) { [IO.File]::WriteAllText(%s, 'stop called') }
                $Prefix = Join-Path %s 'app'
                $NormalizeWorkflow = %s
                $ConfigDir = Join-Path %s 'config-a é'
                $ConnectedBoardsPath = Join-Path $ConfigDir 'connected-boards.json'
                $ConfigB = Join-Path %s 'config-b'
                $StateHome = Join-Path %s 'new-state'
                $Legacy = Join-Path %s 'state'
                $BinDir = Join-Path $Prefix 'bin'
                $WorkflowA = Join-Path $ConfigDir '.\\WORKFLOW.md'
                $WorkflowB = $WorkflowA + ' backup.md'
                New-Item -ItemType Directory -Path $ConfigDir, $ConfigB, $Legacy | Out-Null
                [IO.File]::WriteAllText((Join-Path $ConfigDir 'connected-boards.json'),
                  (@{ boards = @(@{ workflowPath = $WorkflowA }) } | ConvertTo-Json -Depth 4))
                [IO.File]::WriteAllText((Join-Path $ConfigB 'connected-boards.json'),
                  (@{ boards = @(@{ workflowPath = $WorkflowB }) } | ConvertTo-Json -Depth 4))
                $PidA = Join-Path $Legacy 'WORKFLOW.a.aaaaaaaaaaaa.pid'
                $PidB = Join-Path $Legacy 'WORKFLOW.b.bbbbbbbbbbbb.pid'
                [IO.File]::WriteAllText($PidA, '41')
                [IO.File]::WriteAllText($PidB, '42')
                if (-not (Test-LegacyPidOwnership $PidA)) { throw 'cannot select owned worker: expected configuration A' }
                $UpdatePidFiles = @($PidA, $PidB)
                try { Stop-ManagedWorkersInRoot $Legacy } catch { Write-Output $_.Exception.Message; exit 0 }
                throw 'cannot validate migration: expected refusal before invoking stop'
                """.formatted(
                        scriptFunctions("install.ps1"),
                        powerShellLiteral(proof.toString()),
                        powerShellLiteral(temporaryDirectory.toString()),
                        normalizedCommand ? "$true" : "$false",
                        powerShellLiteral(temporaryDirectory.toString()),
                        powerShellLiteral(temporaryDirectory.toString()),
                        powerShellLiteral(temporaryDirectory.toString()),
                        powerShellLiteral(temporaryDirectory.toString())));

        // when
        ProcessResult result = runWindowsPowerShellScript(launcher, script);

        // then
        assertRefusedBeforeStopping(result, proof);
        assertThat(temporaryDirectory.resolve("state/WORKFLOW.a.aaaaaaaaaaaa.pid"))
                .hasContent("41");
        assertThat(temporaryDirectory.resolve("state/WORKFLOW.b.bbbbbbbbbbbb.pid"))
                .hasContent("42");
    }

    @ParameterizedTest
    @ValueSource(strings = {"pwsh", "powershell.exe"})
    void powershellUpdateChecksEveryRootBeforeStoppingAnyWorkerOnWindows(String launcher) throws Exception {
        // given
        assumeTrue(isWindows());
        Path script = temporaryDirectory.resolve("late-foreign-worker.ps1");
        Path proof = temporaryDirectory.resolve("stop-invoked.txt");
        Files.writeString(script, """
                $ErrorActionPreference = 'Stop'
                %s
                function Test-WindowsPlatform { return $true }
                function Get-Process { return @{ Id = 42 } }
                # The legacy record belongs to a worker that another configuration started after the plan check.
                function Get-CimInstance($Class, $Filter) {
                  $workflow = if ($Filter -match '41$') { $WorkflowA } else { $WorkflowB }
                  return @{ CommandLine = 'java "-Dsymphony.trello.managed.app_home=' + $Prefix +
                    '" -jar "' + (Join-Path $Prefix 'target\\quarkus-app\\quarkus-run.jar') + '" "' + $workflow + '"' }
                }
                function Invoke-Step($Label, $Action) { [IO.File]::WriteAllText(%s, 'stop called') }
                $Root = %s
                $Prefix = Join-Path $Root 'app'
                $ConfigDir = Join-Path $Root 'config-a'
                $ConnectedBoardsPath = Join-Path $ConfigDir 'connected-boards.json'
                $ConfigB = Join-Path $Root 'config-b'
                $StateHome = Join-Path $Root 'new-state'
                $Legacy = Join-Path $Root 'state'
                $BinDir = Join-Path $Prefix 'bin'
                $WorkflowA = Join-Path $ConfigDir 'WORKFLOW.md'
                $WorkflowB = Join-Path $ConfigB 'WORKFLOW.md'
                New-Item -ItemType Directory -Path $ConfigDir, $ConfigB, $StateHome, $Legacy | Out-Null
                [IO.File]::WriteAllText((Join-Path $ConfigDir 'connected-boards.json'),
                  (@{ boards = @(@{ workflowPath = $WorkflowA }) } | ConvertTo-Json -Depth 4))
                [IO.File]::WriteAllText((Join-Path $StateHome 'WORKFLOW.a.aaaaaaaaaaaa.pid'), '41')
                [IO.File]::WriteAllText((Join-Path $Legacy 'WORKFLOW.b.bbbbbbbbbbbb.pid'), '42')
                try { Stop-ManagedWorkersForUpdate @($StateHome, $Legacy) } catch { Write-Output $_.Exception.Message; exit 0 }
                throw 'cannot validate migration: expected refusal before invoking stop'
                """.formatted(
                        scriptFunctions("install.ps1"),
                        powerShellLiteral(proof.toString()),
                        powerShellLiteral(temporaryDirectory.toString())));

        // when
        ProcessResult result = runWindowsPowerShellScript(launcher, script);

        // then
        assertRefusedBeforeStopping(result, proof);
        assertThat(temporaryDirectory.resolve("new-state/WORKFLOW.a.aaaaaaaaaaaa.pid"))
                .hasContent("41");
        assertThat(temporaryDirectory.resolve("state/WORKFLOW.b.bbbbbbbbbbbb.pid"))
                .hasContent("42");
    }

    /// Windows hides the command line of the processes of other accounts, but not their name.
    @CsvSource({
        "pwsh, java.exe, WORKER, true, true",
        "pwsh, java.exe, WORKER, false, true",
        "pwsh, notepad.exe, notepad.exe notes.txt, false, false",
        "pwsh, svchost.exe, , false, false",
        "powershell.exe, java.exe, WORKER, true, true",
        "powershell.exe, java.exe, WORKER, false, true",
        "powershell.exe, notepad.exe, notepad.exe notes.txt, false, false",
        "powershell.exe, svchost.exe, , false, false"
    })
    @ParameterizedTest
    void powershellUpdateStopsOnlyWorkersAndRestartsTheirBoardsOnWindows(
            String launcher, String process, String commandLine, boolean recordsEnv, boolean stopped) throws Exception {
        // given
        assumeTrue(isWindows());
        Path workflow = temporaryDirectory.resolve("config/WORKFLOW.md");
        Path pidFile = recordWorker(workflow, recordsEnv);
        Path stopProof = temporaryDirectory.resolve("stop-requests.txt");

        // when
        ProcessResult result =
                runWindowsPowerShellScript(launcher, workerStopScript(workflow, stopProof, process, commandLine));

        // then
        result.assertSuccess();
        assertThat(result.output()).contains("restart: " + workflow);
        assertThat(pidFile).doesNotExist();
        assertThat(Files.readString(stopProof).strip()).isEqualTo(stopped ? PathNames.fileName(pidFile) : "");
    }

    @ParameterizedTest
    @ValueSource(strings = {"pwsh", "powershell.exe"})
    void powershellUpdateRefusesAProcessThatItCannotInspectOnWindows(String launcher) throws Exception {
        // given
        assumeTrue(isWindows());
        Path workflow = temporaryDirectory.resolve("config/WORKFLOW.md");
        Path pidFile = recordWorker(workflow, false);
        Path stopProof = temporaryDirectory.resolve("stop-requests.txt");

        // when
        ProcessResult result =
                runWindowsPowerShellScript(launcher, workerStopScript(workflow, stopProof, "java.exe", null));

        // then
        assertThat(result.exitCode()).as(result.output()).isNotZero();
        assertThat(result.output()).contains("cannot tell whether process 42 is a worker of this app");
        assertThat(pidFile).hasContent("42");
        assertThat(stopProof).isEmptyFile();
    }

    @ParameterizedTest
    @ValueSource(strings = {"pwsh", "powershell.exe"})
    void powershellUpdateRefusesAnUnknownProcessThatAppearsAfterTheStopOnWindows(String launcher) throws Exception {
        // given
        assumeTrue(isWindows());
        Path workflow = temporaryDirectory.resolve("config/WORKFLOW.md");
        Path pidFile = recordWorker(workflow, true);
        Path stopProof = temporaryDirectory.resolve("stop-requests.txt");
        Path script = workerStopScript(workflow, stopProof, "java.exe", "WORKER");
        String check = "Assert-NoWorkerStartedDuringUpdate\nWrite-Output";
        String content = Files.readString(script);
        assertThat(content).containsOnlyOnce(check);
        Files.writeString(script, content.replace(check, """
                [IO.File]::WriteAllText(%s, '42')
                [IO.File]::WriteAllText($StopProof, '')
                $CommandLine = $null
                """.formatted(powerShellLiteral(pidFile.toString())) + check));

        // when
        ProcessResult result = runWindowsPowerShellScript(launcher, script);

        // then
        assertThat(result.exitCode()).as(result.output()).isNotZero();
        assertThat(result.output())
                .contains("cannot replace the installed app: cannot tell whether process 42 is a worker of this app");
        assertThat(pidFile).hasContent("42");
    }

    @ParameterizedTest
    @ValueSource(strings = {"pwsh", "powershell.exe"})
    void powershellFailedRewriteOfTheRestartRecordKeepsTheOldOneOnWindows(String launcher) throws Exception {
        // given
        assumeTrue(isWindows());
        Path directory = Files.createDirectory(temporaryDirectory.resolve("config [x]"));
        Path manifest = Files.writeString(directory.resolve("connected-boards.json"), """
                {"boards":[{"workflowPath":"first.md"},{"workflowPath":"second.md"},{"workflowPath":"third.md"}]}
                """);
        Path record = directory.resolve("update-restart-workflows.txt");
        Path script = Files.writeString(temporaryDirectory.resolve("restart-record.ps1"), """
                $ErrorActionPreference = 'Stop'
                %s
                $ConnectedBoardsPath = %s
                $RestartRecordPath = %s
                $BoardsBeforeUpdate = @()
                Write-RestartRecord @('first.md')
                Write-RestartRecord @('second.md')
                # Others can read the record now, but nobody can replace or delete it.
                $reader = [IO.File]::Open($RestartRecordPath, 'Open', 'Read', 'Read')
                try { Write-RestartRecord @('third.md'); Write-Output 'replaced' } catch { Write-Output 'refused' }
                $reader.Dispose()
                """.formatted(
                        scriptFunctions("install.ps1"),
                        powerShellLiteral(manifest.toString()),
                        powerShellLiteral(record.toString())));

        // when
        ProcessResult result = runWindowsPowerShellScript(launcher, script);

        // then
        result.assertSuccess();
        assertThat(result.output()).contains("refused").doesNotContain("replaced");
        assertThat(record).hasContent("second.md");
        assertThat(regularFilesUnder(directory)).containsExactlyInAnyOrder(manifest, record);
    }

    private Path recordWorker(Path workflow, boolean recordsEnv) throws IOException {
        var store = new ManagedProcessStore(Files.createDirectory(temporaryDirectory.resolve("worker-state")));
        store.recordStartAttempt(workflow, workflow.resolveSibling(".env"));
        ManagedProcessStore.ManagedProcessFiles files = store.files(workflow);
        if (!recordsEnv) {
            Files.writeString(files.workflowPathFile(), workflow.toString());
        }
        return Files.writeString(files.pidFile(), "42");
    }

    /// Collects and stops the workers of one board like an update. Only a stopped worker ends.
    private Path workerStopScript(Path workflow, Path stopProof, String process, @Nullable String commandLine)
            throws IOException {
        Files.createDirectories(workflow.getParent());
        Files.createFile(stopProof);
        Path manifest = Files.writeString(
                workflow.resolveSibling("connected-boards.json"),
                "{\"boards\":[{\"workflowPath\":%s}]}".formatted(JSON.writeValueAsString(workflow.toString())));
        return Files.writeString(temporaryDirectory.resolve("stop-workers.ps1"), """
                trap { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }
                %s
                $Root = %s
                $Workflow = %s
                $StopProof = %s
                $ConnectedBoardsPath = %s
                $CommandLine = %s
                $Prefix = Join-Path $Root 'app'
                $BinDir = Join-Path $Root 'bin'
                $ConfigDir = Join-Path $Root 'config'
                $StateHome = Join-Path $Root 'worker-state'
                $RestartRecordPath = Join-Path $ConfigDir 'update-restart-workflows.txt'
                $UpdatingExistingApp = $true
                if ($CommandLine -eq 'WORKER') {
                  $CommandLine = 'java "-Dsymphony.trello.managed.app_home=' + $Prefix + '" -jar "' +
                    (Join-Path $Prefix 'target\\quarkus-app\\quarkus-run.jar') + '" "' + $Workflow.Replace('/', '\\') + '"'
                }
                function Test-WindowsPlatform { return $true }
                function Get-Process { if (-not [IO.File]::ReadAllText($StopProof)) { return @{ Id = 42 } } }
                function Get-CimInstance { return @{ Name = %s; CommandLine = $CommandLine } }
                function Invoke-Step($Label, $Action) {
                  $copies = @(Get-ChildItem -LiteralPath $temporaryState -Filter '*.pid')
                  [IO.File]::WriteAllLines($StopProof, [string[]]@($copies | ForEach-Object { $_.Name }))
                  $copies | Remove-Item
                }
                Find-RestartWorkflows @($StateHome)
                Stop-ManagedWorkersForUpdate @($StateHome)
                Assert-NoWorkerStartedDuringUpdate
                Write-Output "restart: $RestartWorkflows"
                """.formatted(
                        scriptFunctions("install.ps1"),
                        powerShellLiteral(temporaryDirectory.toString()),
                        powerShellLiteral(workflow.toString()),
                        powerShellLiteral(stopProof.toString()),
                        powerShellLiteral(manifest.toString()),
                        commandLine == null ? "$null" : powerShellLiteral(commandLine),
                        powerShellLiteral(process)));
    }

    @Test
    void powershellCodexShimPreservesUnicodePrefixAndArgumentsOnWindows() throws Exception {
        // given
        assumeTrue(isWindows());
        assumeTrue(commandExists("pwsh"));
        Path script = temporaryDirectory.resolve("codex-shim-probe.ps1");
        Path proof = temporaryDirectory.resolve("arguments.txt");
        // The brackets are wildcards wherever a script does not use a path literally.
        Path binDirectory = temporaryDirectory.resolve("bin é & (demo) [x]");
        Path npmPrefix = temporaryDirectory.resolve("npm O'Brien é & (demo) [x]");
        Path npmPackage = Files.createDirectories(npmPrefix.resolve("node_modules/@openai/codex"));
        Files.writeString(npmPackage.resolve("package.json"), "{\"bin\":{\"codex\":\"cli.mjs\"}}");
        Files.writeString(
                npmPackage.resolve("cli.mjs"),
                "import fs from 'node:fs'; fs.writeFileSync(" + JSON.writeValueAsString(proof.toString())
                        + ", process.argv.slice(2).join('|')); process.exit(17);");
        Files.writeString(script, """
                %s
                function Test-Command { return $true }
                function Invoke-VisibleStep {}
                function Invoke-Step($Label, $Action) { & $Action }
                $BinDir = Join-Path %s 'bin é & (demo) [x]'
                $CodexNpmPrefix = %s
                $InstalledCodexNpmPrefix = $CodexNpmPrefix
                Install-CodexWithUserLocalNpm
                %s
                foreach ($wrapper in @('codex.cmd', 'codex.ps1')) {
                  if (-not (Test-ManagedCodexWrapper (Join-Path $BinDir $wrapper))) {
                    throw "The uninstaller did not recognize its generated $wrapper shim."
                  }
                }
                $CodexNpmPrefix = Join-Path $CodexNpmPrefix 'unrelated'
                foreach ($wrapper in @('codex.cmd', 'codex.ps1')) {
                  if (Test-ManagedCodexWrapper (Join-Path $BinDir $wrapper)) {
                    throw "The uninstaller claimed a $wrapper shim for another installation."
                  }
                }
                [IO.File]::WriteAllText((Join-Path $InstalledCodexNpmPrefix 'codex.ps1'), '"npm shim $args"; $global:LASTEXITCODE = 0')
                & (Join-Path $BinDir 'codex.ps1') --version
                """.formatted(
                        scriptFunctions(
                                "install.ps1",
                                "Write-PowerShellScript",
                                "ConvertTo-PowerShellLiteral",
                                "Install-CodexWithUserLocalNpm",
                                "Get-CodexNpmInstallCommand"),
                        powerShellLiteral(temporaryDirectory.toString()),
                        powerShellLiteral(npmPrefix.toString()),
                        scriptFunctions("uninstall.ps1", "Test-ManagedCodexWrapper")));

        ProcessResult powershellShim = run(Map.of(), "pwsh", "-NoProfile", "-File", script.toString());
        powershellShim.assertSuccess();
        assertThat(powershellShim.output()).contains("npm shim --version");

        // when
        ProcessResult result = run(
                Map.of(),
                "cmd.exe",
                "/d",
                "/s",
                "/c",
                "\"\"" + binDirectory.resolve("codex.cmd") + "\" --version \"two words\" é \"\" model=\\\"gpt-5\\\"\"");

        // then
        assertThat(result.exitCode()).as(result.output()).isEqualTo(17);
        assertThat(proof).hasContent("--version|two words|é||model=\"gpt-5\"");
    }

    @Test
    void powershellStartupFallbackPreservesUnicodePathsOnWindows() throws Exception {
        // given
        assumeTrue(isWindows());
        assumeTrue(commandExists("pwsh"));
        Path script = temporaryDirectory.resolve("startup-probe.ps1");
        Path proof = temporaryDirectory.resolve("started.txt");
        Files.writeString(script, """
                %s
                function Write-AutostartEnvironmentFile {}
                function Write-Status {}
                $DryRun = $false
                $BinDir = Join-Path %s 'bin é & (demo) [x]'
                $StartupFolder = Join-Path %s 'startup é [x]'
                $AutostartScriptPath = Join-Path $BinDir 'symphony-trello-autostart.ps1'
                $AutostartEnvironmentPath = Join-Path $BinDir 'absent-env.ps1'
                $StartupCommandPath = Join-Path $StartupFolder 'symphony-trello.cmd'
                New-Item -ItemType Directory -Path $BinDir | Out-Null
                "[IO.File]::WriteAllText(%s, (`$args -join ' '))" |
                  Write-PowerShellScript -Path (Join-Path $BinDir 'symphony-trello.ps1')
                Install-StartupFolderCommand | Out-Null
                & $StartupCommandPath
                exit $LASTEXITCODE
                """.formatted(
                        scriptFunctions(
                                "install.ps1",
                                "Write-PowerShellScript",
                                "ConvertTo-PowerShellLiteral",
                                "Write-AutostartLauncher",
                                "Get-StartAllCommand",
                                "Install-StartupFolderCommand"),
                        powerShellLiteral(temporaryDirectory.toString()),
                        powerShellLiteral(temporaryDirectory.toString()),
                        powerShellLiteral(proof.toString())));

        // when
        ProcessResult result = run(Map.of(), "pwsh", "-NoProfile", "-File", script.toString());

        // then
        result.assertSuccess();
        assertThat(proof).hasContent("start --all");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void powershellGuardRestoresExpandablePathOnWindows(boolean failFixture) throws Exception {
        // given
        assumeTrue(isWindows());
        String key = "Software\\SymphonyTest-" + UUID.randomUUID();
        var guard = new WindowsUserPathGuard(key);
        try {
            run(Map.of("KEY", key), "powershell.exe", "-NoProfile", "-Command", """
                    $key = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey($env:KEY)
                    $key.SetValue('Path', '%USERPROFILE%\\bin', [Microsoft.Win32.RegistryValueKind]::ExpandString)
                    """)
                    .assertSuccess();
            String before = guard.capture();

            // when
            guard.beforeAll(null);
            ProcessResult result;
            try {
                result = run(Map.of("KEY", key), "powershell.exe", "-NoProfile", "-Command", """
                        $key = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey($env:KEY, $true)
                        $key.SetValue('Path', 'fixture')
                        exit %d
                        """.formatted(
                                failFixture ? 1 : 0));
                assertThat(guard.capture()).isNotEqualTo(before);
            } finally {
                guard.afterAll(null);
            }

            // then
            assertThat(result.exitCode()).isEqualTo(failFixture ? 1 : 0);
            assertThat(before).startsWith("ExpandString:");
            assertThat(guard.capture()).isEqualTo(before);
        } finally {
            run(
                            Map.of("KEY", key),
                            "powershell.exe",
                            "-NoProfile",
                            "-Command",
                            "[Microsoft.Win32.Registry]::CurrentUser.DeleteSubKey($env:KEY, $false)")
                    .assertSuccess();
        }
    }

    private Path isolatedWindowsScript(String fileName) throws IOException {
        // Keep native Java and wrapper dispatch, but never register or remove the user's logon task.
        return Files.writeString(temporaryDirectory.resolve(fileName), """
                function New-ScheduledTaskAction { return 'action' }
                function New-ScheduledTaskTrigger { return 'trigger' }
                function Register-ScheduledTask {}
                function schtasks.exe {}
                & %s @args
                exit $LASTEXITCODE
                """.formatted(
                        powerShellLiteral(Path.of(fileName).toAbsolutePath().toString())));
    }

    @Test
    void powershellInstallerLifecycleInstallsStartsStopsAndUninstallsWithFakeJavaOnWindows() throws Exception {
        // given
        assumeTrue(isWindows());
        assumeTrue(commandExists("pwsh"));
        assumeTrue(commandExists("git"));
        Path installScript = isolatedWindowsScript("install.ps1");
        Path uninstallScript = isolatedWindowsScript("uninstall.ps1");
        Path sourceRepository = createWindowsSourceRepository(temporaryDirectory);
        Path fakeBin = createFakeWindowsToolchain(temporaryDirectory);
        Path symphonyHome = temporaryDirectory.resolve("home $value & (demo)");
        Path installPrefix = symphonyHome.resolve("app");
        Path configDirectory = temporaryDirectory.resolve("config home $value/symphony-trello");
        Path workspaceRoot = symphonyHome.resolve("workspaces");
        Path stateHome = temporaryDirectory.resolve("state home $value/symphony-trello");
        Path binDirectory = temporaryDirectory.resolve("bin $value & (demo) é");
        Path workflow = temporaryDirectory.resolve("WORKFLOW $value & (demo).md");
        Path envFile = temporaryDirectory.resolve(".env $value & (demo)");
        Path fakeLog = temporaryDirectory.resolve("fake powershell tools.log");
        Map<String, String> environment = Map.of(
                "APPDATA", temporaryDirectory.resolve("profile").toString(),
                "PATH", fakeBin + System.getProperty("path.separator") + System.getenv("PATH"),
                "SYMPHONY_FAKE_LOG", fakeLog.toString(),
                "SYMPHONY_FAKE_JAVA", fakeBin.resolve("fake-java.ps1").toString(),
                "SYMPHONY_TRELLO_CONFIG_DIR", configDirectory.toString(),
                "SYMPHONY_TRELLO_STATE_HOME", stateHome.toString());

        // when
        ProcessResult install = run(
                environment,
                "pwsh",
                "-NoProfile",
                "-File",
                installScript.toString(),
                "--no-onboard",
                "--symphony-home",
                symphonyHome.toString(),
                "--prefix",
                installPrefix.toString(),
                "--bin-dir",
                binDirectory.toString(),
                "--repo",
                sourceRepository.toUri().toString(),
                "--ref",
                "main");
        install.assertSuccess();
        Path canonicalInstallPrefix = installPrefix.toRealPath();
        Path installedScript = binDirectory.resolve("symphony-trello.ps1");
        Path installedCmdShim = binDirectory.resolve("symphony-trello.cmd");
        Path callerDirectory = temporaryDirectory.resolve("windows caller");
        Files.createDirectories(callerDirectory);
        List<ProcessResult> picocliHelpResults = new ArrayList<>();
        for (String[] command : installedPicocliHelpCommands()) {
            picocliHelpResults.add(run(environment, powerShellFileCommand(installedScript.toString(), command)));
        }
        ProcessResult directBoardSetup =
                run(environment, callerDirectory, powerShellFileCommand(installedScript.toString(), new String[] {
                    "new-board",
                    "--name",
                    "Wrapper Dispatch Board",
                    "--key",
                    "key",
                    "--token",
                    "token",
                    "--workflow",
                    "relative workflow.md",
                    "--workspace-root",
                    "relative workspaces"
                }));
        ProcessResult cmdShimBoardSetup =
                run(environment, callerDirectory, commandPromptCommand(installedCmdShim.toString(), new String[] {
                    "new-board",
                    "--name",
                    "Command Prompt Wrapper Dispatch Board",
                    "--key",
                    "key",
                    "--token",
                    "token",
                    "--workflow",
                    "cmd workflow.md",
                    "--workspace-root",
                    "cmd workspaces"
                }));
        ProcessResult unknownCommand =
                run(environment, "pwsh", "-NoProfile", "-File", installedScript.toString(), "definitely-not-a-command");
        Files.writeString(workflow, "# Windows workflow\n");
        Files.writeString(envFile, "TRELLO_API_KEY=key\n");
        ProcessResult start = run(
                environment,
                "pwsh",
                "-NoProfile",
                "-File",
                installedScript.toString(),
                "start",
                "--env",
                envFile.toString(),
                "--workflow",
                workflow.toString());
        ProcessResult status = run(
                environment,
                "pwsh",
                "-NoProfile",
                "-File",
                installedScript.toString(),
                "status",
                "--workflow",
                workflow.toString());
        ProcessResult logs = run(
                environment,
                "pwsh",
                "-NoProfile",
                "-Command",
                "& "
                        + powerShellLiteral(installedScript.toString())
                        + " logs --workflow "
                        + powerShellLiteral(workflow.toString())
                        + " | Select-Object -First 1");
        JSON.writeValue(
                configDirectory.resolve(ConnectedBoardManifest.FILE_NAME).toFile(),
                Map.of(
                        "boards",
                        List.of(Map.of(
                                "boardId",
                                "windows-board",
                                "boardName",
                                "Windows Board",
                                "workflowPath",
                                workflow.toString(),
                                "envPath",
                                envFile.toString()))));
        LegacyStateFiles legacyStateFiles = moveManagedStateFilesToLegacy(configDirectory, stateHome, List.of(".log"));
        ProcessResult update = run(
                environment,
                "pwsh",
                "-NoProfile",
                "-File",
                installScript.toString(),
                "--no-onboard",
                "--symphony-home",
                symphonyHome.toString(),
                "--prefix",
                installPrefix.toString(),
                "--bin-dir",
                binDirectory.toString(),
                "--repo",
                sourceRepository.toUri().toString(),
                "--ref",
                "main");
        assertThat(update.exitCode()).as(update.output()).isZero();
        assertThat(stateHome.resolve(workflow.getFileName() + ".abcdef123456.pid"))
                .as("the installer restores managed PID tracking before returning")
                .isRegularFile();
        MigrationObservation migration = observeMigration(legacyStateFiles, stateHome);
        ProcessResult stop = run(
                environment,
                "pwsh",
                "-NoProfile",
                "-File",
                installedScript.toString(),
                "stop",
                "--workflow",
                workflow.toString());
        ProcessResult uninstall = run(
                environment,
                "pwsh",
                "-NoProfile",
                "-File",
                uninstallScript.toString(),
                "--yes",
                "--symphony-home",
                symphonyHome.toString(),
                "--prefix",
                installPrefix.toString(),
                "--bin-dir",
                binDirectory.toString());

        // then
        assertThat(picocliHelpResults).allSatisfy(result -> {
            assertThat(result.exitCode()).as(result.output()).isZero();
            assertThat(result.output()).containsAnyOf("Usage: symphony-trello", "symphony-trello " + FAKE_APP_VERSION);
        });
        assertThat(directBoardSetup.exitCode()).as(directBoardSetup.output()).isZero();
        assertThat(cmdShimBoardSetup.exitCode()).as(cmdShimBoardSetup.output()).isZero();
        assertThat(unknownCommand.exitCode()).isEqualTo(SETUP_FAILURE);
        assertThat(unknownCommand.output())
                .contains("setup_failed code=setup_invalid_arguments")
                .contains("Unmatched argument: 'definitely-not-a-command'")
                .doesNotContain("at index", "from index");
        assertThat(start.exitCode()).as(start.output()).isZero();
        assertThat(status.output()).contains("running WORKFLOW $value & (demo).md");
        assertThat(logs.output()).contains("fake wrapper log");
        assertThat(update.exitCode()).as(update.output()).isZero();
        assertSuccessfulMigration(migration, "PowerShell");
        assertThat(stop.output()).contains("Stopped WORKFLOW $value & (demo).md");
        assertThat(install.output()).doesNotContain("Checking generated workflows...");
        assertThat(update.output()).contains("Checking generated workflows...");
        String fakeLogContent = Files.readString(fakeLog);
        assertThat(eventArguments(setupCliEvent(fakeLogContent, "migrate-workflows", "--non-interactive")))
                .contains("migrate-workflows --from-version " + FAKE_APP_VERSION + " --non-interactive");
        Map<String, Object> powerShellSetup = setupCliEvent(fakeLogContent, "new-board", "Wrapper Dispatch Board");
        assertThat(String.valueOf(powerShellSetup.get("cwd"))).contains("windows caller");
        assertThat(String.valueOf(powerShellSetup.get("dotenv"))).contains("config home $value\\symphony-trello\\.env");
        assertThat(eventArguments(powerShellSetup))
                .contains(
                        "-Dsymphony.trello.config.dir=",
                        "config home $value\\symphony-trello",
                        "-Dsymphony.trello.shell=powershell",
                        "new-board --name Wrapper Dispatch Board",
                        "--workflow relative workflow.md",
                        "--workspace-root relative workspaces");
        Map<String, Object> commandPromptSetup =
                setupCliEvent(fakeLogContent, "new-board", "Command Prompt Wrapper Dispatch Board");
        assertThat(String.valueOf(commandPromptSetup.get("cwd"))).contains("windows caller");
        assertThat(String.valueOf(commandPromptSetup.get("dotenv")))
                .contains("config home $value\\symphony-trello\\.env");
        assertThat(eventArguments(commandPromptSetup))
                .contains(
                        "-Dsymphony.trello.config.dir=",
                        "config home $value\\symphony-trello",
                        "-Dsymphony.trello.shell=cmd",
                        "new-board --name Command Prompt Wrapper Dispatch Board",
                        "--workflow cmd workflow.md",
                        "--workspace-root cmd workspaces");
        assertThat(fakeLogContent).doesNotContain("new-board --workflow");
        assertThat(uninstall.exitCode()).as(uninstall.output()).isZero();
        assertThat(installPrefix).doesNotExist();
        assertThat(binDirectory.resolve("symphony-trello.ps1")).doesNotExist();
        assertThat(configDirectory).exists();
        assertThat(workspaceRoot).exists();
        assertThat(stateHome).exists();
        ProcessResult cleanup = run(
                environment,
                "pwsh",
                "-NoProfile",
                "-File",
                uninstallScript.toString(),
                "--yes",
                "--yes-local-data",
                "--remove-config",
                "--remove-workspaces",
                "--remove-state",
                "--symphony-home",
                symphonyHome.toString(),
                "--prefix",
                installPrefix.toString(),
                "--bin-dir",
                binDirectory.toString());
        assertThat(cleanup.exitCode()).as(cleanup.output()).isZero();
        assertThat(configDirectory).doesNotExist();
        assertThat(workspaceRoot).doesNotExist();
        assertThat(stateHome).doesNotExist();
        assertThat(eventArguments(setupCliEvent(fakeLogContent, "start", "--env")))
                .contains(".env $value & (demo)", "--workflow", "WORKFLOW $value & (demo).md");
        assertThat(fakeLogContent)
                .contains(
                        "mvnw.cmd -q -f",
                        "-DskipTests clean package",
                        "build-cwd=" + canonicalInstallPrefix.resolveSibling(".symphony-source-"));
    }

    private static Map<String, Object> setupCliEvent(String log, String... requiredFragments) throws IOException {
        return structuredEvents(log).stream()
                .filter(event -> "setup-cli".equals(event.get("event")))
                .filter(event -> containsAll(eventArguments(event), requiredFragments))
                .findAny()
                .orElseThrow(() -> new AssertionError(
                        "Expected setup-cli event containing: " + String.join(", ", requiredFragments)));
    }

    private static List<Map<String, Object>> structuredEvents(String log) throws IOException {
        List<Map<String, Object>> events = new ArrayList<>();
        for (String line : log.lines().toList()) {
            if (line.stripLeading().startsWith("{")) {
                events.add(JSON.readValue(line, JSON_OBJECT));
            }
        }
        return events;
    }

    private static boolean containsAll(String value, String... fragments) {
        for (String fragment : fragments) {
            if (!value.contains(fragment)) {
                return false;
            }
        }
        return true;
    }

    private static String eventArguments(Map<String, Object> event) {
        Object args = event.get("args");
        assertThat(args).as("structured fake-tool event args").isInstanceOf(List.class);
        return ((List<?>) args).stream().map(String::valueOf).collect(Collectors.joining(" "));
    }

    private static LegacyStateFiles moveManagedStateFilesToLegacy(
            Path configDirectory, Path stateHome, List<String> logSuffixes) throws IOException {
        Path legacyStateHome = configDirectory.resolveSibling("state");
        Files.createDirectories(legacyStateHome);
        Path currentPid = singleFile(stateHome, ".pid");
        Path legacyPid = legacyStateHome.resolve(currentPid.getFileName());
        Files.move(currentPid, legacyPid);
        List<Path> legacyLogs = new ArrayList<>();
        for (String suffix : logSuffixes) {
            Path currentLog = singleFile(stateHome, suffix);
            Path legacyLog = legacyStateHome.resolve(currentLog.getFileName());
            Files.move(currentLog, legacyLog);
            legacyLogs.add(legacyLog);
        }
        return new LegacyStateFiles(legacyPid, List.copyOf(legacyLogs));
    }

    private static MigrationObservation observeMigration(LegacyStateFiles legacyStateFiles, Path stateHome)
            throws IOException {
        boolean legacyLogsPreserved = true;
        for (Path legacyLog : legacyStateFiles.logs()) {
            legacyLogsPreserved &= Files.isRegularFile(legacyLog);
        }
        return new MigrationObservation(
                Files.notExists(legacyStateFiles.pid()),
                Files.isRegularFile(singleFile(stateHome, ".pid")),
                legacyLogsPreserved);
    }

    private static void assertSuccessfulMigration(MigrationObservation migration, String platform) {
        assertThat(migration.legacyPidRemoved())
                .as("the %s update removes legacy managed-worker PID tracking", platform)
                .isTrue();
        assertThat(migration.configuredPidCreated())
                .as("the %s update restarts managed-worker PID tracking in the configured state home", platform)
                .isTrue();
        assertThat(migration.legacyLogsPreserved())
                .as("the %s update keeps legacy worker logs as history", platform)
                .isTrue();
    }

    private record LegacyStateFiles(Path pid, List<Path> logs) {}

    private record MigrationObservation(
            boolean legacyPidRemoved, boolean configuredPidCreated, boolean legacyLogsPreserved) {}
}
