package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.InstallerScriptFixture.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
                .containsExactly("stop", "start --workflow " + installed.runningWorkflow());
        assertThat(update.output()).contains("Boards that were stopped before the update stay stopped.");
        assertThat(installed.runnableApp()).hasContent("placeholder app\n");
        assertThat(installed.workerLog()).hasContent(WORKER_LOG);
        assertThat(installed.restartRecord()).doesNotExist();
        assertThat(installed.leftovers()).isEmpty();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void retryAfterAKilledUpdateRestartsTheBoardAndTheCardHelperThatWereRunning(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.runCardHelper();
        installed.environment().put("SYMPHONY_FAKE_KILL_AFTER_STOP", "1");
        ProcessResult killed = installed.update();
        installed.environment().remove("SYMPHONY_FAKE_KILL_AFTER_STOP");
        // The installer removes this file right after the stop, so only its own record remains.
        Files.delete(installed.runningPid());

        // when
        ProcessResult retry = installed.update();

        // then
        assertThat(killed.exitCode()).as(killed.output()).isNotZero();
        retry.assertSuccess();
        assertThat(retry.output()).contains("Restarting managed workers");
        assertThat(installed.workerRequests())
                .containsExactly(
                        "card-helper stop --all",
                        "stop",
                        "card-helper stop --all",
                        "card-helper start --all",
                        "start --workflow " + installed.runningWorkflow());
        assertThat(installed.workerLog()).hasContent(WORKER_LOG);
        assertThat(installed.restartRecord()).doesNotExist();
        assertThat(installed.lock()).doesNotExist();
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
                .containsExactly("stop", "start --workflow " + installed.runningWorkflow());
        assertThat(installed.restartRecord()).doesNotExist();
        assertThat(installed.leftovers()).isEmpty();
    }

    @Test
    void posixWorkerStartedWhileTheOldAppGoesOfflineRestoresThatApp() throws Exception {
        // given
        InstalledApp installed = installedApp(Installer.POSIX);
        installed.afterFirstAppMove(installed.lateWorker(installed.runningWorkflow(), installed.runningPid()));

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output()).contains("a managed worker started during this update");
        assertThat(installed.runnableApp()).hasContent(OLD_APP);
        assertThat(installed.workerRequests())
                .containsExactly("stop", "start --workflow " + installed.runningWorkflow());
        assertThat(installed.leftovers()).isEmpty();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void failureBeforeTheReplacementBringsTheCardHelperBack(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.runCardHelper();
        installed.startLateWorkerWhen("SYMPHONY_FAKE_AFTER_STOP");

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output())
                .contains(
                        "The previous version is still installed, and its workers were started again.",
                        "The card helper of the previous version was started again.")
                .doesNotContain("The card helper is stopped");
        assertThat(installed.runnableApp()).hasContent(OLD_APP);
        assertThat(installed.workerRequests())
                .containsExactly(
                        "card-helper stop --all",
                        "stop",
                        "start --workflow " + installed.runningWorkflow(),
                        "card-helper start --all");
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void previousCardHelperThatDoesNotComeBackKeepsNoWorkerStopped(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.runCardHelper();
        installed.startLateWorkerWhen("SYMPHONY_FAKE_AFTER_STOP");
        installed.environment().put("SYMPHONY_FAKE_START_STATUS", "3");
        installed.environment().put("SYMPHONY_FAKE_CARD_HELPER_FAILURE", "start");

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output())
                .contains(
                        "The previous version is still installed, and its workers were started again.",
                        "The card helper is stopped, so symphony-trello card commands are unavailable. To start it, run:",
                        "card-helper start --all")
                .doesNotContain("To start them yourself");
        assertThat(installed.restartRecord()).doesNotExist();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void cardHelperThatDoesNotStopEndsTheUpdateWithRunningWorkers(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.runCardHelper();
        installed.environment().put("SYMPHONY_FAKE_CARD_HELPER_FAILURE", "stop");

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output()).doesNotContain("To start them yourself", "The card helper is stopped");
        assertThat(installed.workerRequests())
                .containsExactly(
                        "card-helper stop --all",
                        "start --workflow " + installed.runningWorkflow(),
                        "card-helper start --all");
        assertThat(installed.runnableApp()).hasContent(OLD_APP);
        assertThat(installed.restartRecord()).doesNotExist();
        assertThat(installed.leftovers()).isEmpty();
    }

    /// `start` exits with 3 when the worker runs and only the card helper failed.
    @EnumSource(Installer.class)
    @ParameterizedTest
    void singleRestartedBoardWithoutACardHelperCountsAsStarted(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.environment().put("SYMPHONY_FAKE_START_STATUS", "3");

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isEqualTo(3);
        assertThat(update.output())
                .contains(
                        "Managed workers started",
                        "The managed workers were started, but the card helper was not",
                        "card-helper start")
                .doesNotContain("Installer stopped during", "To start them yourself");
        assertThat(installed.restartRecord()).doesNotExist();
        assertThat(installed.leftovers()).isEmpty();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void failureAfterTheReplacementStartsNothingBeforeARetrySucceeds(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.runCardHelper();
        Path hiddenArchive = installed.archive().resolveSibling("hidden");
        installed.environment().put("SYMPHONY_FAKE_MIGRATION_FAILURE", "1");
        ProcessResult failed = installed.update();
        installed.environment().remove("SYMPHONY_FAKE_MIGRATION_FAILURE");
        Files.move(installed.archive(), hiddenArchive);
        ProcessResult failedRetry = installed.update();
        List<String> requestsBeforeSuccess = installed.workerRequests();
        Files.move(hiddenArchive, installed.archive());

        // when
        ProcessResult retry = installed.update();

        // then
        assertThat(List.of(failed, failedRetry)).allSatisfy(update -> {
            assertThat(update.exitCode()).as(update.output()).isNotZero();
            assertThat(update.output())
                    .contains(
                            "Rerunning the installer starts them again. To start them yourself, run:",
                            "start --workflow '" + installed.runningWorkflow() + "'",
                            "card-helper start --all")
                    .doesNotContain(installed.stoppedWorkflow().toString());
        });
        assertThat(requestsBeforeSuccess).containsExactly("card-helper stop --all", "stop");
        retry.assertSuccess();
        assertThat(installed.workerRequests())
                .endsWith("card-helper start --all", "start --workflow " + installed.runningWorkflow());
        assertThat(installed.restartRecord()).doesNotExist();
    }

    /// systemd runs ExecStop of an active service before it starts the service again.
    @Test
    void failedRestartOfAnActiveServiceKeepsTheBoardForTheNextRun() throws Exception {
        // given
        InstalledApp installed = installedApp(Installer.POSIX);
        // The installer uses the service only when no board was stopped before the update.
        Files.writeString(installed.home().resolve("worker-state/WORKFLOW.stopped.md.bbbbbbbbbbbb.pid"), "999999999\n");
        installed.environment().put("SYMPHONY_FAKE_START_STATUS", "1");
        writeExecutable(installed.fakeBin().resolve("systemctl"), """
                #!/usr/bin/env bash
                [[ "$2" == restart ]] || exit 0
                eval "$(sed -n 's/^ExecStop=//p' "$HOME/.config/systemd/user/$3")"
                exit 1
                """);

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(installed.workerRequests()).containsExactly("stop", "stop update=stop", "start --all");
        assertThat(update.output())
                .contains(
                        "start --workflow '" + installed.runningWorkflow() + "'",
                        "start --workflow '" + installed.stoppedWorkflow() + "'");
        assertThat(Files.readAllLines(installed.restartRecord()))
                .containsExactlyInAnyOrder(
                        installed.runningWorkflow().toString(),
                        installed.stoppedWorkflow().toString());
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void staleWorkerRecordOfAnotherConfigurationStartsNoStoppedBoard(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.recordWorker(
                temporaryDirectory.resolve("other-config/WORKFLOW.stopped.md"), StartRecordFormat.WORKFLOW_AND_ENV);

        // when
        ProcessResult update = installed.update();

        // then
        update.assertSuccess();
        assertThat(installed.workerRequests())
                .containsExactly("stop", "start --workflow " + installed.runningWorkflow());
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void secondInstallerForTheSameAppRefusesWhileTheFirstRuns(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Path secondOutput = temporaryDirectory.resolve("second-installer.log");
        installed
                .environment()
                .put(
                        "SYMPHONY_FAKE_DURING_DOWNLOAD",
                        "unset SYMPHONY_FAKE_DURING_DOWNLOAD; %s >%s 2>&1; echo \"exit=$?\" >>%2$s"
                                .formatted(
                                        shellCommand(installed.updateCommand(
                                                installer == Installer.POSIX ? "bash" : "pwsh")),
                                        shellQuote(secondOutput.toString())));

        // when
        ProcessResult first = installed.update();

        // then
        first.assertSuccess();
        assertThat(normalizedWhitespace(Files.readString(secondOutput)))
                .contains("another installer is already updating this app")
                .doesNotContain("exit=0", "To start them yourself");
        assertThat(installed.workerRequests())
                .containsExactly("stop", "start --workflow " + installed.runningWorkflow());
        assertThat(installed.leftovers()).isEmpty();
    }

    /// The PID of a killed installer can belong to another process by the time of the rerun.
    @Test
    void lockOfAnEndedInstallerWhosePidIsInUseAgainDoesNotBlock() throws Exception {
        // given
        InstalledApp installed = installedApp(Installer.POSIX);
        Files.createSymbolicLink(
                installed.lock(), Path.of(ProcessHandle.current().pid() + "-1"));

        // when
        ProcessResult update = installed.update();

        // then
        update.assertSuccess();
        assertThat(installed.leftovers()).isEmpty();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void checkoutDirectoryThatTheInstallerDidNotCreateIsKept(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Path foreign = installed.appHome().resolve("target/quarkus-app.symphony-previous");
        Path file = Files.writeString(Files.createDirectories(foreign).resolve("notes.txt"), "keep\n");

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output()).contains("move or rename it, then rerun the installer: " + foreign);
        assertThat(file).hasContent("keep\n");
        assertThat(installed.workerRequests()).isEmpty();
        assertThat(installed.runnableApp()).hasContent(OLD_APP);
    }

    @CsvSource({"POSIX, false", "POSIX, true", "POWERSHELL, false", "POWERSHELL, true"})
    @ParameterizedTest
    void unusableRestartRecordPathIsRefusedBeforeWorkersStop(Installer installer, boolean link) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        if (link) {
            Files.createSymbolicLink(installed.restartRecord(), temporaryDirectory.resolve("elsewhere.txt"));
        } else {
            Files.createDirectory(installed.restartRecord());
        }

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output()).contains("cannot record which boards to start again");
        assertThat(installed.workerRequests()).isEmpty();
        assertThat(installed.runningPid()).exists();
        assertThat(installed.runnableApp()).hasContent(OLD_APP);
    }

    /// `launchctl` returns before launchd has run the command, so it cannot tell whether a worker started.
    @CsvSource({"0, false", "1, true"})
    @ParameterizedTest
    void posixUpdateOnMacOsWaitsForTheResultOfEveryStart(int startStatus, boolean owed) throws Exception {
        // given
        InstalledApp installed = installedApp(Installer.POSIX);
        installed.recordWorker(installed.stoppedWorkflow(), StartRecordFormat.WORKFLOW_ONLY);
        installed.environment().put("SYMPHONY_TRELLO_TEST_OS", "Darwin");
        installed.environment().put("SYMPHONY_FAKE_START_STATUS", String.valueOf(startStatus));
        writeExecutable(installed.fakeBin().resolve("launchctl"), """
                #!/usr/bin/env bash
                exit 0
                """);

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isEqualTo(startStatus);
        assertThat(update.output()).contains("macOS LaunchAgent enabled");
        assertThat(installed.workerRequests()).endsWith("start --all");
        assertThat(Files.exists(installed.restartRecord())).isEqualTo(owed);
        assertThat(temporaryDirectory.resolve("user/Library/LaunchAgents/ch.fmartin.symphony-trello.plist"))
                .content()
                .contains("<string>start</string>", "<string>--all</string>")
                // Without this key, launchd ends the workers and the card helper with the start command.
                .containsIgnoringWhitespaces("<key>AbandonProcessGroup</key><true/>");
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void failedRestartKeepsTheBoardForTheNextRun(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.environment().put("SYMPHONY_FAKE_START_STATUS", "1");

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
        Files.delete(installed.runningPid());
        installed.recordWorker(other, StartRecordFormat.WORKFLOW_AND_ENV);

        // when
        ProcessResult update = installed.update();

        // then
        update.assertSuccess();
        assertThat(installed.workerRequests()).containsExactly("stop", "start --workflow " + other);
    }

    @CsvSource({
        "POSIX, WORKFLOW_ONLY",
        "POSIX, WORKFLOW_AND_ENV",
        "POWERSHELL, WORKFLOW_ONLY",
        "POWERSHELL, WORKFLOW_AND_ENV"
    })
    @ParameterizedTest
    void workerThatEndedOnItsOwnIsRestartedForEveryStartRecordFormat(Installer installer, StartRecordFormat format)
            throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Files.delete(installed.runningPid());
        Path pidFile = installed.recordWorker(installed.runningWorkflow(), format);

        // when
        ProcessResult update = installed.update();

        // then
        update.assertSuccess();
        assertThat(installed.workerRequests())
                .containsExactly("stop", "start --workflow " + installed.runningWorkflow());
        assertThat(pidFile).doesNotExist();
    }

    /// A live process cannot be inspected from PowerShell outside Windows, so
    /// `InstallerScriptLifecycleTest` covers `install.ps1`.
    @EnumSource(StartRecordFormat.class)
    @ParameterizedTest
    void posixRunningWorkerIsStoppedAndRestartedForEveryStartRecordFormat(StartRecordFormat format) throws Exception {
        // given
        InstalledApp installed = installedApp(Installer.POSIX);
        Files.delete(installed.runningPid());
        Path pidFile = installed.recordWorker(installed.runningWorkflow(), format);
        run(installed.environment(), "bash", "-c", installed.lateWorker(installed.runningWorkflow(), pidFile))
                .assertSuccess();
        long worker = Long.parseLong(Files.readString(pidFile).strip());
        // Like the CLI, which returns only after the worker has ended.
        installed
                .environment()
                .put(
                        "SYMPHONY_FAKE_AFTER_STOP",
                        "kill -KILL %1$d; while [[ -n \"$(tr -d '\\0' 2>/dev/null </proc/%1$d/cmdline)\" ]]; do sleep 0.05; done"
                                .formatted(worker));

        // when
        ProcessResult update = installed.update();

        // then
        update.assertSuccess();
        assertThat(processStopsWithin(worker, 10)).as("the worker has stopped").isTrue();
        assertThat(installed.workerRequests())
                .containsExactly("stop", "start --workflow " + installed.runningWorkflow());
        assertThat(pidFile).doesNotExist();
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
        assertThat(installed.workerRequests()).containsExactly("stop");
    }

    /// The lock and the set-aside app get their names from the prefix.
    @CsvSource({"POSIX, app/", "POSIX, app//.", "POSIX, config/../app", "POWERSHELL, app/", "POWERSHELL, app//."})
    @ParameterizedTest
    void otherSpellingOfThePrefixFinishesTheSameInterruptedUpdate(Installer installer, String spelling)
            throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Files.move(installed.appHome(), installed.appHome().resolveSibling(".app.symphony-previous"));

        // when
        ProcessResult retry = installed.update("--prefix", installed.home() + "/" + spelling);

        // then
        retry.assertSuccess();
        assertThat(retry.output()).contains("Restored the app that an interrupted update left aside");
        assertThat(installed.runnableApp()).hasContent("placeholder app\n");
        assertThat(installed.leftovers()).isEmpty();
    }

    @Test
    void posixInterruptedUpdateIsNotFinishedInASiblingPrefix() throws Exception {
        // given
        InstalledApp installed = installedApp(Installer.POSIX);
        Path apps = Files.createDirectory(temporaryDirectory.resolve("apps"));
        Path app = Files.move(installed.appHome(), apps.resolve("first"));
        installed.afterFirstAppMove("kill -KILL \"$PPID\"");
        ProcessResult killed = installed.update("--prefix", app + "/");
        Files.delete(installed.fakeBin().resolve("mv"));

        // when
        ProcessResult sibling = installed.update("--prefix", apps.resolve("second") + "/");
        ProcessResult retry = installed.update("--prefix", app + "/");

        // then
        assertThat(killed.exitCode()).as(killed.output()).isNotZero();
        sibling.assertSuccess();
        assertThat(sibling.output()).doesNotContain("Restored the app");
        retry.assertSuccess();
        assertThat(retry.output()).contains("Restored the app that an interrupted update left aside");
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void directoryCreatedLateAtTheSetAsidePathIsKept(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Path late = installed.home().resolve(".app.symphony-previous");
        installed.environment().put("SYMPHONY_FAKE_DURING_DOWNLOAD", createNotes(late));

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(normalizedWhitespace(update.output()))
                .contains("move or rename it, then rerun the installer: " + late);
        assertThat(late).isDirectoryContaining("glob:**/notes.txt");
        assertThat(installed.runnableApp()).hasContent(OLD_APP);
        assertThat(installed.workerRequests())
                .containsExactly("stop", "start --workflow " + installed.runningWorkflow());
        assertThat(installed.restartRecord()).doesNotExist();
    }

    @Test
    void posixDirectoryCreatedLateAtTheAppPathKeepsThePreviousApp() throws Exception {
        // given
        InstalledApp installed = installedApp(Installer.POSIX);
        installed.afterFirstAppMove(createNotes(installed.appHome()));

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output()).contains("cannot put the previous app back");
        assertThat(installed.appHome()).isDirectoryContaining("glob:**/notes.txt");
        assertThat(installed.home().resolve(".app.symphony-previous/target/quarkus-app/quarkus-run.jar"))
                .hasContent(OLD_APP);

        // when
        Files.delete(installed.fakeBin().resolve("mv"));
        ProcessResult next = installed.update();

        // then
        installed.assertRefusedWithBothApps(next);
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void directoryInPlaceOfAnInterruptedUpdateKeepsThePreviousAppUntilItIsMovedAway(Installer installer)
            throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Files.move(installed.appHome(), installed.appHome().resolveSibling(".app.symphony-previous"));
        Files.writeString(Files.createDirectory(installed.appHome()).resolve("notes.txt"), "keep\n");

        // when
        ProcessResult blocked = installed.update();

        // then
        installed.assertRefusedWithBothApps(blocked);

        // when
        Files.move(installed.appHome(), installed.appHome().resolveSibling("notes"));
        ProcessResult next = installed.update();

        // then
        next.assertSuccess();
        assertThat(next.output()).contains("Restored the app that an interrupted update left aside");
        assertThat(installed.runnableApp()).hasContent("placeholder app\n");
        assertThat(installed.leftovers()).isEmpty();
    }

    @CsvSource({"POSIX, true", "POSIX, false", "POWERSHELL, true", "POWERSHELL, false"})
    @ParameterizedTest
    void directoryThatAppearsAtTheAppPathDuringTheDownloadIsLeftAlone(Installer installer, boolean freshInstall)
            throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Path movedApp = temporaryDirectory.resolve("moved-app");
        String replaceApp = "mv %s %s && %s"
                .formatted(
                        shellQuote(installed.appHome().toString()),
                        shellQuote(movedApp.toString()),
                        createNotes(installed.appHome()));
        if (freshInstall) {
            Files.move(installed.appHome(), movedApp);
            Files.delete(installed.runningPid());
        }
        installed
                .environment()
                .put("SYMPHONY_FAKE_DURING_DOWNLOAD", freshInstall ? createNotes(installed.appHome()) : replaceApp);

        // when
        ProcessResult install = installed.update();

        // then
        assertThat(install.exitCode()).as(install.output()).isNotZero();
        assertThat(normalizedWhitespace(install.output()))
                .contains("move or rename it, then rerun the installer: " + installed.appHome());
        assertThat(installed.appHome().toFile().list()).containsExactly("notes.txt");
        assertThat(installed.workerRequests()).isEmpty();
        assertThat(installed.leftovers()).isEmpty();
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void checkoutThatAppearsAtTheAppPathDuringTheBuildIsLeftAlone(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Files.move(installed.appHome(), temporaryDirectory.resolve("moved-app"));
        Files.delete(installed.runningPid());
        Path source = createPowerShellSourceRepository(temporaryDirectory);
        Path wrapper = source.resolve(installer.mavenWrapper);
        Files.writeString(
                wrapper,
                "\n%s && mkdir %s\n"
                        .formatted(
                                createNotes(installed.appHome()),
                                shellQuote(installed.appHome().resolve(".git").toString())),
                StandardOpenOption.APPEND);
        run(Map.of(), "git", "-C", source.toString(), "commit", "-qam", "Create a checkout")
                .assertSuccess();
        installed.environment().put("SYMPHONY_TRELLO_REPO_URL", source.toString());
        installed.environment().put("SYMPHONY_TRELLO_REF", "main");

        // when
        ProcessResult install = installed.update();

        // then
        assertThat(install.exitCode()).as(install.output()).isNotZero();
        assertThat(normalizedWhitespace(install.output()))
                .contains("move or rename it, then rerun the installer: " + installed.appHome());
        assertThat(installed.appHome().toFile().list()).containsExactlyInAnyOrder(".git", "notes.txt");
        assertThat(installed.leftovers()).isEmpty();
    }

    /// A deletion can remove the mark of the installer first and then stop at a file that is in use.
    @EnumSource(Installer.class)
    @ParameterizedTest
    void unfinishedCleanupFailsNeitherThisUpdateNorTheNextOne(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.stopDeletionsOfReplacedAppsHalfway();

        // when
        ProcessResult update = installed.update();
        ProcessResult next = installed.update();

        // then
        update.assertSuccess();
        assertThat(update.output()).contains("Could not remove the replaced app");
        next.assertSuccess();
        assertThat(installed.runnableApp()).hasContent("placeholder app\n");
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void workerStartedWhileTheCardHelperStopsKeepsRunning(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed.runCardHelper();
        Path latePid = installed.home().resolve("worker-state/WORKFLOW.stopped.md.bbbbbbbbbbbb.pid");
        installed.startLateWorkerWhen("SYMPHONY_FAKE_AFTER_CARD_HELPER_STOP", installed.stoppedWorkflow(), latePid);

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output()).contains("a managed worker started during this update");
        assertThat(latePid).exists();
        assertThat(installed.workerRequests())
                .containsExactly(
                        "card-helper stop --all",
                        "stop",
                        "start --workflow " + installed.runningWorkflow(),
                        "card-helper start --all");
        assertThat(installed.runnableApp()).hasContent(OLD_APP);
    }

    /// Version 1.2.0 has no card helper, but a newer version can have left the directory of one.
    @EnumSource(Installer.class)
    @ParameterizedTest
    void previousVersionWithoutACardHelperIsUpdated(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Files.createDirectories(installed.home().resolve("worker-state/card-helper"));
        installed.useCommandWithoutCardHelper();

        // when
        ProcessResult update = installed.update();

        // then
        update.assertSuccess();
        assertThat(installed.workerRequests())
                .containsExactly("stop", "card-helper start --all", "start --workflow " + installed.runningWorkflow());
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void boardsOfASelectedManifestAreRestarted(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Path manifest = temporaryDirectory.resolve("selected-boards.json");
        Files.move(installed.home().resolve("config/connected-boards.json"), manifest);
        installed.environment().put("SYMPHONY_TRELLO_MANIFEST", manifest.toString());

        // when
        ProcessResult update = installed.update();

        // then
        update.assertSuccess();
        assertThat(installed.workerRequests())
                .containsExactly("stop", "start --workflow " + installed.runningWorkflow());
    }

    @Test
    void posixFailedRewriteOfTheRestartRecordKeepsTheOldOne() throws Exception {
        // given
        assumeTrue(Files.exists(Path.of("/dev/full")));
        InstalledApp installed = installedApp(Installer.POSIX);
        String owed = "/another/manifest/WORKFLOW.owed.md";
        Files.writeString(installed.restartRecord(), owed + "\n");
        installed.fillTheDiskAfterTheFirstStart();

        // when
        ProcessResult update = installed.update();

        // then
        assertThat(update.exitCode()).as(update.output()).isNotZero();
        assertThat(update.output()).contains("cannot update the list of boards to start again");
        assertThat(installed.restartRecord()).isRegularFile().hasContent(installed.runningWorkflow() + "\n" + owed);

        // when
        Files.delete(installed.fakeBin().resolve("mktemp"));
        ProcessResult retry = installed.update();

        // then
        retry.assertSuccess();
        assertThat(installed.restartRecord()).hasContent(owed);
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void updateWithAnotherManifestKeepsTheBoardsThatAnInterruptedOneOwes(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Path owed = installed.home().resolve("config/WORKFLOW.owed.md");
        Path manifest = Files.writeString(
                temporaryDirectory.resolve("selected-boards.json"),
                "{\"boards\":[{\"workflowPath\":\"%s\"}]}".formatted(owed));
        Path pidFile = installed.recordWorker(owed, StartRecordFormat.WORKFLOW_ONLY);
        installed.environment().put("SYMPHONY_TRELLO_MANIFEST", manifest.toString());
        installed.environment().put("SYMPHONY_FAKE_KILL_AFTER_STOP", "1");
        ProcessResult killed = installed.update();
        installed.environment().remove("SYMPHONY_FAKE_KILL_AFTER_STOP");
        Files.delete(pidFile);

        // when
        installed.environment().remove("SYMPHONY_TRELLO_MANIFEST");
        ProcessResult other = installed.update();

        // then
        assertThat(killed.exitCode()).as(killed.output()).isNotZero();
        other.assertSuccess();
        assertThat(installed.restartRecord()).hasContent(owed.toString());

        // when
        installed.environment().put("SYMPHONY_TRELLO_MANIFEST", manifest.toString());
        ProcessResult retry = installed.update();

        // then
        retry.assertSuccess();
        assertThat(installed.workerRequests())
                .containsExactly("stop", "stop", "start --workflow " + installed.runningWorkflow(), "start --all");
        assertThat(installed.restartRecord()).doesNotExist();
    }

    /// The first start after an update from 1.x moves a board to a managed copy of its workflow.
    @CsvSource({"POSIX, false", "POSIX, true", "POWERSHELL, false", "POWERSHELL, true"})
    @ParameterizedTest
    void boardThatMovedToAManagedCopyBeforeItsStartFailedIsRestarted(Installer installer, boolean allBoardsRan)
            throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        Path external = temporaryDirectory.resolve("WORKFLOW.external.md");
        Path managed = installed.home().resolve("config/WORKFLOW.queue.md");
        Path manifest = installed.home().resolve("config/connected-boards.json");
        Files.delete(installed.runningPid());
        installed.recordWorker(external, StartRecordFormat.WORKFLOW_ONLY);
        String boards = allBoardsRan
                ? "{\"boards\":[{\"workflowPath\":\"%s\"}]}"
                : "{\"boards\":[{\"workflowPath\":\"%s\"},{\"workflowPath\":\"" + installed.stoppedWorkflow() + "\"}]}";
        Files.writeString(manifest, boards.formatted(external));
        installed
                .environment()
                .put(
                        "SYMPHONY_FAKE_DURING_START",
                        "echo %s >>%s; echo %s >%s; exit 1"
                                .formatted(
                                        shellQuote(managed.toString()),
                                        shellQuote(installed.restartRecord().toString()),
                                        shellQuote(boards.formatted(managed)),
                                        shellQuote(manifest.toString())));
        ProcessResult failed = installed.update();
        installed.environment().remove("SYMPHONY_FAKE_DURING_START");
        Files.writeString(installed.log(), "");

        // when
        ProcessResult retry = installed.update();

        // then
        assertThat(failed.exitCode()).as(failed.output()).isNotZero();
        retry.assertSuccess();
        assertThat(installed.workerRequests())
                .containsExactly(allBoardsRan ? "start --all" : "start --workflow " + managed);
    }

    @EnumSource(Installer.class)
    @ParameterizedTest
    void boardThatIsDisconnectedDuringTheUpdateLeavesTheRecord(Installer installer) throws Exception {
        // given
        InstalledApp installed = installedApp(installer);
        installed
                .environment()
                .put(
                        "SYMPHONY_FAKE_AFTER_STOP",
                        "echo '{\"boards\":[]}' >"
                                + shellQuote(installed
                                        .home()
                                        .resolve("config/connected-boards.json")
                                        .toString()));

        // when
        ProcessResult update = installed.update();

        // then
        update.assertSuccess();
        assertThat(installed.workerRequests()).containsExactly("stop");
        assertThat(installed.restartRecord()).doesNotExist();
    }

    /// Mounts need privileges, so a prepared mount table stands in for the one of the kernel.
    @CsvSource({"app/user data, true", "app, true", "app-other, false"})
    @ParameterizedTest
    void posixUpdateRefusesOnlyAMountBelowTheApp(String mount, boolean refused) throws Exception {
        // given
        InstalledApp installed = installedApp(Installer.POSIX);
        Path mounts = Files.writeString(
                temporaryDirectory.resolve("mountinfo"),
                "22 1 0:21 / / rw - ext4 /dev/sda1 rw\n36 22 0:50 / %s rw - tmpfs tmpfs rw\n"
                        .formatted(installed.home().resolve(mount).toString().replace(" ", "\\040")));
        Path script = Files.writeString(
                temporaryDirectory.resolve("install-with-mounts.sh"),
                Files.readString(installed.script()).replace("/proc/self/mountinfo", shellQuote(mounts.toString())));

        // when
        ProcessResult update = installed.withScript(script).update();

        // then
        assertThat(update.exitCode() != 0).as(update.output()).isEqualTo(refused);
        assertThat(update.output()
                        .contains("unmount this path, then rerun the installer: "
                                + installed.home().resolve(mount)))
                .as(update.output())
                .isEqualTo(refused);
        assertThat(installed.runnableApp()).hasContent(refused ? OLD_APP : "placeholder app\n");
    }

    private static String createNotes(Path directory) {
        return "mkdir -p %1$s && echo keep >%1$s/notes.txt".formatted(shellQuote(directory.toString()));
    }

    private static String shellCommand(List<String> command) {
        return String.join(
                " ", command.stream().map(InstallerScriptFixture::shellQuote).toList());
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
                java TrelloBoardSetupMain "$@"
                status=$?
                if [[ "$1" == stop && -n "${SYMPHONY_FAKE_KILL_AFTER_STOP:-}" ]]; then
                  # The installer stops workers in a subshell, and its own PID is in the lock.
                  installer="$(readlink "$SYMPHONY_HOME/.app.symphony-lock")"
                  kill -KILL "${installer%%-*}" "$PPID"
                fi
                exit "$status"
                """);
        Files.writeString(bin.resolve("symphony-trello.ps1"), """
                & java TrelloBoardSetupMain @args
                # This file runs in the process of the installer, so it can end it.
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
                  eval "${SYMPHONY_FAKE_DURING_DOWNLOAD:-}"
                  echo "$SYMPHONY_FAKE_ARCHIVE_CHECKSUM"
                  exit 0
                fi
                while [[ $# -gt 0 && "$1" != *TrelloBoardSetupMain ]]; do shift; done
                shift
                requests_home="${SYMPHONY_TRELLO_STATE_HOME:-}-card-requests/installation-replies"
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
                  request=stop config="$SYMPHONY_HOME/config" state="$SYMPHONY_TRELLO_STATE_HOME"
                  shift
                  while [[ $# -gt 0 ]]; do
                    case "$1" in
                    --config-dir) config="$2" ;;
                    --state-home) state="$2" ;;
                    esac
                    shift 2
                  done
                  request+="${SYMPHONY_TRELLO_INSTALLER_UPDATE:+ update=$SYMPHONY_TRELLO_INSTALLER_UPDATE}"
                  request+="${SYMPHONY_TRELLO_MANIFEST:+ manifest=$SYMPHONY_TRELLO_MANIFEST}"
                  echo "$request" >>"$SYMPHONY_FAKE_LOG"
                  rm -f "$state"/*.pid
                  # Like the CLI, which settles the boards that someone stops by hand.
                  [[ "${SYMPHONY_TRELLO_INSTALLER_UPDATE:-}" == stop ]] || rm -f "$config/update-restart-workflows.txt"
                  eval "${SYMPHONY_FAKE_AFTER_STOP:-}"
                  ;;
                start)
                  echo "$*" >>"$SYMPHONY_FAKE_LOG"
                  eval "${SYMPHONY_FAKE_DURING_START:-}"
                  exit "${SYMPHONY_FAKE_START_STATUS:-0}"
                  ;;
                card-helper)
                  if [[ "$2" == --help ]]; then
                    echo 'Usage: symphony-trello card-helper [-h] [COMMAND]'
                    exit 0
                  fi
                  echo "$1 $2 $3" >>"$SYMPHONY_FAKE_LOG"
                  [[ "${SYMPHONY_FAKE_CARD_HELPER_FAILURE:-}" != "$2" ]] || exit 1
                  if [[ "$2" == stop ]]; then
                    from=ready to=stopped
                  else
                    from=stopped to=ready
                  fi
                  [[ ! -f "$requests_home/$from.json" ]] || mv "$requests_home/$from.json" "$requests_home/$to.json"
                  [[ "$2" != stop ]] || eval "${SYMPHONY_FAKE_AFTER_CARD_HELPER_STOP:-}"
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

    /// The start records that `start` left next to a PID file, by version of the command.
    private enum StartRecordFormat {
        WORKFLOW_ONLY,
        WORKFLOW_AND_ENV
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
        ProcessResult update(String... options) throws Exception {
            List<String> command = updateCommand(launcher.toArray(String[]::new));
            command.addAll(List.of(options));
            return run(environment, command.toArray(String[]::new));
        }

        List<String> updateCommand(String... interpreter) {
            List<String> command = new ArrayList<>(List.of(interpreter));
            if (installer == Installer.POWERSHELL) {
                command.addAll(List.of("-NoProfile", "-File"));
            }
            command.addAll(List.of(
                    script.toString(), "--no-onboard", "--no-update-path", "--bin-dir", binDirectory.toString()));
            return command;
        }

        void connect(Path firstWorkflow, Path secondWorkflow) throws IOException {
            Files.writeString(
                    home.resolve("config/connected-boards.json"), """
                    {"boards":[{"workflowPath":"%s"},{"workflowPath":"%s"}]}
                    """.formatted(firstWorkflow, secondWorkflow));
        }

        /// Records a worker that has ended, with the names and the start record of the command itself.
        Path recordWorker(Path workflow, StartRecordFormat format) throws IOException {
            var store = new ManagedProcessStore(home.resolve("worker-state"));
            store.recordStartAttempt(workflow, home.resolve("config/.env"));
            ManagedProcessStore.ManagedProcessFiles files = store.files(workflow);
            if (format == StartRecordFormat.WORKFLOW_ONLY) {
                Files.writeString(files.workflowPathFile(), workflow.toString());
            }
            return Files.writeString(files.pidFile(), "999999999\n");
        }

        void assertRefusedWithBothApps(ProcessResult update) {
            Path previous = appHome.resolveSibling(".app.symphony-previous");
            assertThat(update.exitCode()).as(update.output()).isNotZero();
            assertThat(normalizedWhitespace(update.output()))
                    .contains(
                            "this path is not an app of this installer: " + appHome,
                            "The previous app is kept at: " + previous);
            assertThat(appHome.toFile().list()).containsExactly("notes.txt");
            assertThat(previous.resolve("target/quarkus-app/quarkus-run.jar")).hasContent(OLD_APP);
        }

        /// Leaves the registration and the readiness record of a running card helper.
        void runCardHelper() throws IOException {
            Files.createDirectories(home.resolve("worker-state/card-helper/installation"));
            Path replies = Files.createDirectories(home.resolve("worker-state-card-requests/installation-replies"));
            // The PowerShell container sees only its own processes, and the first one is the installer.
            long pid = installer == Installer.POSIX ? ProcessHandle.current().pid() : 1;
            Files.writeString(replies.resolve("ready.json"), "{\"pid\":%d}".formatted(pid));
        }

        void startLateWorkerWhen(String hook) {
            startLateWorkerWhen(hook, runningWorkflow(), runningPid());
        }

        void startLateWorkerWhen(String hook, Path workflow, Path pidFile) {
            environment.put(hook, lateWorker(workflow, pidFile));
        }

        /// Starts a process that looks like a worker of this app and board, and records its PID the
        /// way `start` does.
        String lateWorker(Path workflow, Path pidFile) {
            return "bash -c 'sleep 60; :' worker %s %s %s >/dev/null 2>&1 & echo $! >%s"
                    .formatted(
                            shellQuote("-Dsymphony.trello.managed.app_home=" + appHome),
                            shellQuote(runnableApp().toString()),
                            shellQuote(workflow.toString()),
                            shellQuote(pidFile.toString()));
        }

        /// Runs a command right after `install.sh` renamed the installed app.
        void afterFirstAppMove(String command) throws IOException {
            environment.put("SYMPHONY_FAKE_AFTER_FIRST_APP_MOVE", command);
            writeExecutable(fakeBin.resolve("mv"), """
                    #!/usr/bin/env bash
                    PATH="${PATH#*:}" mv "$@" || exit
                    [[ "$*" != *symphony-previous ]] || eval "$SYMPHONY_FAKE_AFTER_FIRST_APP_MOVE"
                    """);
        }

        /// Every write to a new restart record fails once a worker started, like on a full disk.
        void fillTheDiskAfterTheFirstStart() throws IOException {
            writeExecutable(fakeBin.resolve("mktemp"), """
                    #!/usr/bin/env bash
                    export PATH="${PATH#*:}"
                    if [[ "$*" == *update-restart-workflows* ]] && grep -q '^start' "$SYMPHONY_FAKE_LOG"; then
                      record="$(mktemp -u "$@")"
                      ln -s /dev/full "$record"
                      echo "$record"
                      exit
                    fi
                    exec mktemp "$@"
                    """);
        }

        void stopDeletionsOfReplacedAppsHalfway() throws IOException {
            writeExecutable(fakeBin.resolve("rm"), """
                    #!/usr/bin/env bash
                    export PATH="${PATH#*:}"
                    if [[ "$*" == *symphony-previous* || "$*" == *symphony-removed* ]]; then
                      find "${@: -1}" -maxdepth 2 -name .symphony-trello-install -delete
                      echo 'rm: a file is in use' >&2
                      exit 1
                    fi
                    exec rm "$@"
                    """);
            if (installer == Installer.POWERSHELL) {
                Files.writeString(script, withPowerShellPrelude(Files.readString(script), """
                        function Remove-Item {
                          [CmdletBinding()] param([string[]]$LiteralPath, [switch]$Recurse, [switch]$Force)
                          if ($Recurse -and "$LiteralPath" -match 'symphony-(previous|removed)') {
                            Get-ChildItem -LiteralPath $LiteralPath -Recurse -Depth 1 -Force -Filter .symphony-trello-install |
                              Microsoft.PowerShell.Management\\Remove-Item -Force
                            throw 'a file is in use'
                          }
                          Microsoft.PowerShell.Management\\Remove-Item @PSBoundParameters
                        }
                        """));
            }
        }

        /// Replaces the installed command with one that treats `card-helper` like version 1.2.0.
        void useCommandWithoutCardHelper() throws IOException {
            writeExecutable(binDirectory.resolve("symphony-trello"), """
                    #!/usr/bin/env bash
                    if [[ "$1 $2" == 'card-helper --help' ]]; then
                      echo 'Usage: symphony-trello [-hV] [COMMAND]'
                    elif [[ "$1" == card-helper ]]; then
                      echo "Unknown option: '--all'" >&2
                      exit 2
                    else
                      exec java TrelloBoardSetupMain "$@"
                    fi
                    """);
            Files.writeString(binDirectory.resolve("symphony-trello.ps1"), """
                    & bash (Join-Path $PSScriptRoot symphony-trello) @args
                    exit $LASTEXITCODE
                    """);
        }

        InstalledApp withScript(Path other) {
            return new InstalledApp(
                    installer, launcher, other, assets, home, appHome, binDirectory, fakeBin, log, environment);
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

        Path lock() {
            return home.resolve(".app.symphony-lock");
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
