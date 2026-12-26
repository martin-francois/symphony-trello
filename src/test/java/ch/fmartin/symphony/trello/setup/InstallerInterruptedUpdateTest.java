package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.InstallerScriptFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/// Updates of an install with one running and one deliberately stopped board that fail or stop at a
/// chosen point. The commands go to a fake `java` that logs worker requests, so each test controls
/// exactly when the update breaks without waiting for real workers.
final class InstallerInterruptedUpdateTest {
    private static final String NEW_VERSION = "1.1.0";
    private static final String OLD_APP = "old app\n";
    private static final String WORKER_LOG = "original worker log\n";
    private static final String RECORD_NAME = "update-restart-workflows.txt";

    @TempDir
    Path temporaryDirectory;

    @EnumSource(Installer.class)
    @ParameterizedTest
    void failedDownloadLeavesWorkersAndAppAlone(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Files.delete(installed.archive());

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(installed.workerRequests()).isEmpty();
        assertThat(installed.runningPid()).exists();
        assertThat(installed.restartRecord()).doesNotExist();
        assertThat(installed.runnableApp()).hasContent(OLD_APP);
        assertThat(installed.leftovers()).isEmpty();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void failedSourceBuildLeavesWorkersAndAppAlone(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Path source = createPowerShellSourceRepository(temporaryDirectory);
        writeExecutable(source.resolve(installer.mavenWrapper), "#!/usr/bin/env bash\nexit 7\n");
        run(Map.of(), "git", "-C", source.toString(), "commit", "-qam", "Break the build")
                .assertSuccess();
        installed.environment().put("SYMPHONY_TRELLO_REPO_URL", source.toString());
        installed.environment().put("SYMPHONY_TRELLO_REF", "main");

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output()).contains("Source checked out", installer.mavenWrapper + " ", "7");
        assertThat(installed.workerRequests()).isEmpty();
        assertThat(installed.runningPid()).exists();
        assertThat(installed.runnableApp()).hasContent(OLD_APP);
        assertThat(installed.leftovers()).isEmpty();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void updateRestartsOnlyTheBoardThatWasRunning(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);

        // when
        ProcessResult update = installed.update();

        // then
        update.assertSuccess();
        assertThat(installed.workerRequests())
                .containsExactly("stop update=stop", "start --workflow " + installed.runningWorkflow());
        assertThat(update.output()).contains("Boards that were stopped before the update stay stopped.");
        assertThat(installed.runnableApp()).hasContent("placeholder app\n");
        assertThat(installed.workerLog()).hasContent(WORKER_LOG);
        assertThat(installed.restartRecord()).doesNotExist();
        assertThat(installed.leftovers()).isEmpty();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void retryAfterAKilledUpdateRestartsTheBoardThatWasRunning(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.environment().put("SYMPHONY_FAKE_KILL_AFTER_STOP", "1");
        ProcessResult killed = installed.update();
        installed.environment().remove("SYMPHONY_FAKE_KILL_AFTER_STOP");

        // when
        boolean evidenceLeft = Files.exists(installed.runningPid());
        ProcessResult retry = installed.update();

        // then
        assertThat(killed.exitCode()).as(killed.output()).isNotZero();
        assertThat(evidenceLeft)
                .as("the stop removed the PID record before the installer was killed")
                .isFalse();
        retry.assertSuccess();
        assertThat(retry.output()).contains("Restarting managed workers");
        assertThat(installed.workerRequests())
                .containsExactly("stop update=stop", "start --workflow " + installed.runningWorkflow());
        assertThat(installed.workerLog()).hasContent(WORKER_LOG);
        assertThat(installed.restartRecord()).doesNotExist();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void updateKilledDuringTheReplacementIsFinishedByARetry(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Files.delete(installed.runningPid());
        Files.writeString(installed.restartRecord(), installed.runningWorkflow() + "\n");
        Files.move(installed.appHome(), installed.appHome().resolveSibling(".app.symphony-previous"));

        // when
        ProcessResult retry = installed.update();

        // then
        retry.assertSuccess();
        assertThat(retry.output()).contains("Update plan", "Restored the app that an interrupted update left aside");
        assertThat(installed.runnableApp()).hasContent("placeholder app\n");
        assertThat(installed.workerRequests()).containsExactly("start --workflow " + installed.runningWorkflow());
        assertThat(installed.leftovers()).isEmpty();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void workerStartedAfterTheStopKeepsTheOldApp(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.startLateWorkerWhen("SYMPHONY_FAKE_AFTER_STOP");

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output())
                .contains(
                        "a managed worker started during this update",
                        "The previous version is still installed, and its workers were started again.");
        assertThat(installed.runnableApp()).hasContent(OLD_APP);
        assertThat(installed.workerRequests())
                .containsExactly("stop update=stop", "start --workflow " + installed.runningWorkflow());
        assertThat(installed.restartRecord()).doesNotExist();
        assertThat(installed.leftovers()).isEmpty();
    }

    @Test
    void posixWorkerStartedWhileTheOldAppGoesOfflineRestoresThatApp() throws Exception {
        // given
        InstalledApp installed = installedApp(Installer.POSIX);
        installed.startLateWorkerWhen("SYMPHONY_FAKE_AFTER_FIRST_APP_MOVE");
        writeExecutable(installed.fakeBin().resolve("mv"), """
                #!/usr/bin/env bash
                PATH="${PATH#*:}" mv "$@" || exit
                if [[ "$*" == *.app.symphony-previous && -n "${SYMPHONY_FAKE_AFTER_FIRST_APP_MOVE:-}" ]]; then
                  eval "$SYMPHONY_FAKE_AFTER_FIRST_APP_MOVE"
                fi
                """);

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output()).contains("a managed worker started during this update");
        assertThat(installed.runnableApp()).hasContent(OLD_APP);
        assertThat(installed.workerRequests())
                .containsExactly("stop update=stop", "start --workflow " + installed.runningWorkflow());
        assertThat(installed.leftovers()).isEmpty();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void failureAfterTheReplacementNamesTheStoppedBoardAndARetryStartsIt(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.environment().put("SYMPHONY_FAKE_MIGRATION_FAILURE", "1");
        ProcessResult failed = installed.update();
        List<String> requestsBeforeRetry = installed.workerRequests();
        installed.environment().remove("SYMPHONY_FAKE_MIGRATION_FAILURE");

        // when
        ProcessResult retry = installed.update();

        // then
        assertThat(failed.exitCode()).as(failed.output()).isNotZero();
        assertThat(failed.output())
                .contains(
                        "Rerunning the installer starts them again. To start them yourself, run:",
                        "start --workflow '" + installed.runningWorkflow() + "'")
                .doesNotContain(installed.stoppedWorkflow().toString());
        assertThat(requestsBeforeRetry).containsExactly("stop update=stop");
        retry.assertSuccess();
        assertThat(installed.workerRequests())
                .containsExactly("stop update=stop", "start --workflow " + installed.runningWorkflow());
        assertThat(installed.restartRecord()).doesNotExist();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void failedRestartKeepsTheBoardForTheNextRun(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.environment().put("SYMPHONY_FAKE_START_FAILURE", "1");

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output()).contains("start --workflow '" + installed.runningWorkflow() + "'");
        assertThat(installed.restartRecord())
                .hasContent(installed.runningWorkflow().toString());
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void boardsWithTheSameWorkflowFileNameAreToldApartByTheStartRecord(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Path other = installed.home().resolve("config/other/WORKFLOW.running.md");
        installed.connect(other, installed.runningWorkflow());
        Files.writeString(
                installed.home().resolve("worker-state/WORKFLOW.running.md.aaaaaaaaaaaa.workflow"), other.toString());

        // when
        ProcessResult update = installed.update();

        // then
        update.assertSuccess();
        assertThat(installed.workerRequests()).containsExactly("stop update=stop", "start --workflow " + other);
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void updateSaysWhenItCannotTellWhichBoardAWorkerRecordBelongsTo(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.connect(installed.home().resolve("config/other/WORKFLOW.running.md"), installed.runningWorkflow());

        // when
        ProcessResult update = installed.update();

        // then
        update.assertSuccess();
        assertThat(normalizedWhitespace(update.output()))
                .contains("the update cannot restart it. Start its board yourself: " + installed.runningPid());
        assertThat(installed.workerRequests()).containsExactly("stop update=stop");
    }

    private static String normalizedWhitespace(String output) {
        return output.replaceAll("\\s+", " ");
    }

    private InstalledApp installedApp(Installer installer) throws Exception {
        assumeFalse(isWindows());
        assumeTrue(commandExists("bash"));
        assumeTrue(commandExists("git"));
        List<String> launcher = installer == Installer.POSIX ? List.of("bash") : powershellCommand();
        assumeFalse(launcher.isEmpty());
        Path assets = createReleaseAssets(temporaryDirectory, NEW_VERSION, false, installer == Installer.POWERSHELL);
        Path script = installer == Installer.POSIX
                ? Path.of("install.sh").toAbsolutePath()
                : withoutWindowsAutostart(powershellInstallerDownloadingFrom(temporaryDirectory, assets));
        Path home = temporaryDirectory.resolve("interrupted-home");
        Path app = home.resolve("app");
        Path bin = Files.createDirectories(temporaryDirectory.resolve("interrupted-bin"));
        Path fakeBin = Files.createDirectories(temporaryDirectory.resolve("interrupted-tools"));
        Path log = Files.createFile(temporaryDirectory.resolve("worker-requests.log"));
        Files.createDirectories(app.resolve("target/quarkus-app"));
        Files.writeString(app.resolve("target/quarkus-app/quarkus-run.jar"), OLD_APP);
        Files.writeString(app.resolve(".symphony-trello-install"), "installer-managed archive\n");
        writeFakeTools(fakeBin);
        writeExecutable(bin.resolve("symphony-trello"), """
                #!/usr/bin/env bash
                exec java TrelloBoardSetupMain "$@"
                """);
        Files.writeString(bin.resolve("symphony-trello.ps1"), """
                & java TrelloBoardSetupMain @args
                # The first process of a container ignores a kill from inside, so it ends itself.
                if ($args[0] -eq 'stop' -and $env:SYMPHONY_FAKE_KILL_AFTER_STOP) { [Environment]::Exit(9) }
                exit $LASTEXITCODE
                """);

        Map<String, String> environment = new LinkedHashMap<>(nonWindowsPowerShellEnvironment());
        environment.put("PATH", fakeBin + File.pathSeparator + System.getenv("PATH"));
        environment.put(
                "HOME",
                Files.createDirectories(temporaryDirectory.resolve("user")).toString());
        environment.put("SYMPHONY_HOME", home.toString());
        // A state home that is not next to the config directory is stopped in place.
        environment.put(
                "SYMPHONY_TRELLO_STATE_HOME", home.resolve("worker-state").toString());
        environment.put("SYMPHONY_FAKE_LOG", log.toString());
        environment.put("SYMPHONY_FAKE_ARCHIVE_CHECKSUM", releaseArchiveChecksum(assets));
        environment.put("SYMPHONY_TRELLO_VERSION", NEW_VERSION);
        environment.put(
                "SYMPHONY_TRELLO_RELEASE_BASE_URL", assets.toUri().toString().replaceFirst("/$", ""));
        var installed =
                new InstalledApp(installer, launcher, script, assets, home, app, bin, fakeBin, log, environment);
        Files.createDirectories(home.resolve("config"));
        Files.createDirectories(home.resolve("worker-state"));
        installed.connect(installed.stoppedWorkflow(), installed.runningWorkflow());
        Files.writeString(installed.runningPid(), "999999999\n");
        Files.writeString(installed.workerLog(), WORKER_LOG);
        return installed;
    }

    /// Windows autostart needs Windows APIs, while the worker restart after it is the same everywhere.
    private static Path withoutWindowsAutostart(Path script) throws IOException {
        String function = "function Enable-WindowsAutostart {";
        String content = Files.readString(script);
        assertThat(content).containsOnlyOnce(function);
        Files.writeString(
                script,
                content.replace(function, function + " return $true }\nfunction Enable-UnusedWindowsAutostart {"));
        return script;
    }

    private static void writeFakeTools(Path fakeBin) throws IOException {
        writeExecutable(fakeBin.resolve("javac"), "#!/usr/bin/env bash\necho 'javac 25.0.1'\n");
        // Without a service manager the installer starts workers itself, which the log then shows.
        writeExecutable(fakeBin.resolve("systemctl"), "#!/usr/bin/env bash\nexit 1\n");
        writeExecutable(fakeBin.resolve("java"), """
                #!/usr/bin/env bash
                if [[ "${1:-}" == -version ]]; then
                  echo 'openjdk version "25.0.1" 2026-04-21' >&2
                  exit 0
                fi
                if [[ "${1:-}" == *Sha3File.java ]]; then
                  echo "$SYMPHONY_FAKE_ARCHIVE_CHECKSUM"
                  exit 0
                fi
                while [[ $# -gt 0 && "$1" != *TrelloBoardSetupMain ]]; do shift; done
                shift
                case "${1:-}" in
                --version) echo 'symphony-trello 1.0.0' ;;
                migrate-workflows)
                  if [[ "${2:-}" == --help ]]; then
                    echo 'Usage: symphony-trello migrate-workflows'
                  elif [[ -n "${SYMPHONY_FAKE_MIGRATION_FAILURE:-}" ]]; then
                    exit 2
                  fi
                  ;;
                stop)
                  echo "stop update=${SYMPHONY_TRELLO_INSTALLER_UPDATE:-}" >>"$SYMPHONY_FAKE_LOG"
                  rm -f "$SYMPHONY_TRELLO_STATE_HOME"/*.pid
                  eval "${SYMPHONY_FAKE_AFTER_STOP:-}"
                  # The command runs java in place of itself, so the parent is the installer.
                  [[ -z "${SYMPHONY_FAKE_KILL_AFTER_STOP:-}" ]] || kill -KILL "$PPID"
                  ;;
                start)
                  echo "$*" >>"$SYMPHONY_FAKE_LOG"
                  [[ -z "${SYMPHONY_FAKE_START_FAILURE:-}" ]] || exit 3
                  ;;
                esac
                """);
    }

    private enum Installer {
        POSIX("mvnw"),
        POWERSHELL("mvnw.cmd");

        private final String mavenWrapper;

        Installer(String mavenWrapper) {
            this.mavenWrapper = mavenWrapper;
        }
    }

    private record InstalledApp(
            Installer installer,
            List<String> launcher,
            Path script,
            Path assets,
            Path home,
            Path appHome,
            Path binDirectory,
            Path fakeBin,
            Path log,
            Map<String, String> environment) {
        ProcessResult update() throws Exception {
            List<String> command = new ArrayList<>(launcher);
            if (installer == Installer.POWERSHELL) {
                command.addAll(List.of("-NoProfile", "-File"));
            }
            command.addAll(List.of(
                    script.toString(), "--no-onboard", "--no-update-path", "--bin-dir", binDirectory.toString()));
            return run(environment, command.toArray(String[]::new));
        }

        void connect(Path firstWorkflow, Path secondWorkflow) throws IOException {
            Files.writeString(
                    home.resolve("config/connected-boards.json"), """
                    {"boards":[{"workflowPath":"%s"},{"workflowPath":"%s"}]}
                    """.formatted(firstWorkflow, secondWorkflow));
        }

        /// Starts a process that looks like a worker of this app and board, and records its PID the
        /// way `start` does, when the named hook of a fake tool runs.
        void startLateWorkerWhen(String hook) {
            environment.put(
                    hook,
                    "bash -c 'sleep 60; :' worker %s %s %s >/dev/null 2>&1 & echo $! >%s"
                            .formatted(
                                    shellQuote("-Dsymphony.trello.managed.app_home=" + appHome),
                                    shellQuote(runnableApp().toString()),
                                    shellQuote(runningWorkflow().toString()),
                                    shellQuote(runningPid().toString())));
        }

        Path archive() {
            return assets.resolve(
                    "symphony-trello-" + NEW_VERSION + (installer == Installer.POSIX ? ".tar.gz" : ".zip"));
        }

        Path runnableApp() {
            return appHome.resolve("target/quarkus-app/quarkus-run.jar");
        }

        Path runningWorkflow() {
            return home.resolve("config/WORKFLOW.running.md");
        }

        Path stoppedWorkflow() {
            return home.resolve("config/WORKFLOW.stopped.md");
        }

        Path runningPid() {
            return home.resolve("worker-state/WORKFLOW.running.md.aaaaaaaaaaaa.pid");
        }

        Path workerLog() {
            return home.resolve("worker-state/WORKFLOW.running.md.aaaaaaaaaaaa.log");
        }

        Path restartRecord() {
            return home.resolve("config").resolve(RECORD_NAME);
        }

        List<String> workerRequests() throws IOException {
            return Files.readAllLines(log);
        }

        /// Staging and set-aside directories that an update must not leave next to the app.
        List<Path> leftovers() throws IOException {
            List<Path> found = new ArrayList<>();
            try (var entries = Files.newDirectoryStream(home, ".*symphony*")) {
                entries.forEach(found::add);
            }
            return found;
        }
    }
}
