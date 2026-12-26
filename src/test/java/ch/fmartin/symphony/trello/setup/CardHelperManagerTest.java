package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.InstallerScriptFixture.directoryLink;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class CardHelperManagerTest {
    private static final long REPLACEMENT_PID = 67890;

    @TempDir
    Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {"stop", "status"})
    void uninspectablePidIsStaleWhenNoHelperHoldsTheLock(String operation) throws Exception {
        // given
        ReadyFixture fixture = readyFixture();
        var output = new ByteArrayOutputStream();
        try (var out = new PrintStream(output)) {

            // when
            invoke(operation, new CardHelperManager(fixture.platform()), fixture.paths(), out);

            // then
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("Card helper is stopped.");
            verify(fixture.platform(), never()).stop(anyLong(), any(), any());
        }
    }

    @Test
    void startReplacesTheStaleRecordOfAnUninspectablePidWithoutSignallingIt() throws Exception {
        // given
        ReadyFixture fixture = readyFixture();
        byte[] stale = Files.readAllBytes(fixture.files().ready());
        when(fixture.platform().isAlive(REPLACEMENT_PID)).thenReturn(true);
        when(fixture.platform().commandArguments(REPLACEMENT_PID)).thenReturn(Optional.of(helperArguments(fixture)));
        when(fixture.platform().start(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            writeReady(fixture.files(), REPLACEMENT_PID);
            return new ManagedProcessHandle(REPLACEMENT_PID);
        });
        var output = new ByteArrayOutputStream();
        try (var out = new PrintStream(output)) {

            // when
            new CardHelperManager(fixture.platform()).start(fixture.paths(), out);

            // then
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("Started card helper.");
            assertThat(Files.readAllBytes(fixture.files().ready())).isNotEqualTo(stale);
            verify(fixture.platform(), never()).stop(anyLong(), any(), any());
        }
    }

    @Test
    void startStopsItsOwnHelperWhenAnOverlappingStartWon() throws Exception {
        // given
        ReadyFixture fixture = readyFixture();
        long winner = REPLACEMENT_PID + 1;
        Files.delete(fixture.files().ready());
        when(fixture.platform().isAlive(winner)).thenReturn(true);
        when(fixture.platform().commandArguments(winner)).thenReturn(Optional.of(helperArguments(fixture)));
        when(fixture.platform().start(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            writeReady(fixture.files(), winner);
            return new ManagedProcessHandle(REPLACEMENT_PID);
        });
        var output = new ByteArrayOutputStream();
        try (var out = new PrintStream(output)) {

            // when
            new CardHelperManager(fixture.platform()).start(fixture.paths(), out);

            // then
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("Started card helper.");
            verify(fixture.platform()).stop(eq(REPLACEMENT_PID), any(), any());
            verify(fixture.platform(), never()).stop(eq(winner), any(), any());
        }
    }

    @Test
    void startDoesNotTakeTheStaleRecordForTheReadinessOfTheNewHelper() throws Exception {
        // given
        ReadyFixture fixture = readyFixture();
        try (var lock = FileChannel.open(fixture.files().processLock(), StandardOpenOption.WRITE);
                var out = new PrintStream(OutputStream.nullOutputStream())) {
            when(fixture.platform().start(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
                // The new helper owns the lock before it publishes its own record.
                lock.lock();
                return new ManagedProcessHandle(REPLACEMENT_PID);
            });
            var manager = new CardHelperManager(fixture.platform(), Duration.ZERO);

            // when
            Throwable failure = catchThrowable(() -> manager.start(fixture.paths(), out));

            // then
            assertThat(failure).isInstanceOf(IOException.class).hasMessageContaining("cannot start card helper");
            verify(fixture.platform(), never()).stop(eq(fixture.pid()), any(), any());
        }
    }

    @Test
    void startDoesNotTakeACrashedHelpersRecordForAReplacementThatGotTheSamePid() throws Exception {
        // given
        ReadyFixture fixture = readyFixture();
        when(fixture.platform().isAlive(fixture.pid())).thenReturn(false);
        when(fixture.platform().commandArguments(fixture.pid())).thenReturn(Optional.of(helperArguments(fixture)));
        when(fixture.platform().start(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            // The replacement is alive with its final arguments before it publishes its own record.
            when(fixture.platform().isAlive(fixture.pid())).thenReturn(true);
            return new ManagedProcessHandle(fixture.pid());
        });
        var manager = new CardHelperManager(fixture.platform(), Duration.ZERO);
        try (var out = new PrintStream(OutputStream.nullOutputStream())) {

            // when
            Throwable failure = catchThrowable(() -> manager.start(fixture.paths(), out));

            // then
            assertThat(failure).isInstanceOf(IOException.class).hasMessageContaining("cannot start card helper");
        }
    }

    @CsvSource({"start,Card helper is already running.", "status,Card helper is running."})
    @ParameterizedTest
    void uninspectablePidIsTheHelperWhileTheLockIsHeld(String operation, String message) throws Exception {
        // given
        ReadyFixture fixture = readyFixture();
        var output = new ByteArrayOutputStream();
        try (var helper = FileChannel.open(fixture.files().processLock(), StandardOpenOption.WRITE);
                var ignored = helper.lock();
                var out = new PrintStream(output)) {

            // when
            invoke(operation, new CardHelperManager(fixture.platform()), fixture.paths(), out);

            // then
            assertThat(output.toString(StandardCharsets.UTF_8)).contains(message);
            verify(fixture.platform(), never()).start(any(), any(), any(), any(), any());
            verify(fixture.platform(), never()).stop(anyLong(), any(), any());
        }
    }

    @Test
    void stopReportsAHelperItCannotVerifyInsteadOfSignallingIt() throws Exception {
        // given
        ReadyFixture fixture = readyFixture();
        var output = new ByteArrayOutputStream();
        try (var helper = FileChannel.open(fixture.files().processLock(), StandardOpenOption.WRITE);
                var ignored = helper.lock();
                var out = new PrintStream(output)) {
            var manager = new CardHelperManager(fixture.platform());

            // when
            Throwable failure = catchThrowable(() -> manager.stop(fixture.paths(), out));

            // then
            assertThat(failure).isInstanceOf(IOException.class).hasMessageContaining("cannot verify card helper");
            assertThat(output.toString(StandardCharsets.UTF_8)).isEmpty();
            assertThat(fixture.files().ready()).isRegularFile();
            verify(fixture.platform(), never()).stop(anyLong(), any(), any());
        }
    }

    private static void invoke(String operation, CardHelperManager manager, LocalWorkerPaths paths, PrintStream out)
            throws IOException {
        switch (operation) {
            case "start" -> manager.start(paths, out);
            case "stop" -> manager.stop(paths, out);
            case "status" -> manager.status(paths, out);
            default ->
                throw new IllegalArgumentException("cannot invoke helper test operation: select start, stop or status");
        }
    }

    private static List<String> helperArguments(ReadyFixture fixture) {
        return List.of("-Dsymphony.trello.card_helper_root=" + fixture.files().root(), CardHelperMain.class.getName());
    }

    private static void writeReady(CardHelperFiles files, long pid) throws IOException {
        Files.write(
                files.ready(),
                CardHelperProtocol.json()
                        .writeValueAsBytes(
                                new CardHelperProtocol.Ready(CardHelperProtocol.VERSION, UUID.randomUUID(), pid)));
    }

    @Test
    void findsTheHelperThroughALinkAboveTheStateDirectory() throws Exception {
        // given
        ReadyFixture fixture = readyFixture();
        when(fixture.platform().commandArguments(fixture.pid())).thenReturn(Optional.of(helperArguments(fixture)));
        Path link = directoryLink(temporary.resolveSibling(temporary.getFileName() + "-alias"), temporary);
        var alias = new LocalWorkerPaths(
                temporary,
                fixture.paths().configDir(),
                fixture.paths().workspaceRoot(),
                link.resolve(temporary.relativize(fixture.paths().stateHome())));
        var output = new ByteArrayOutputStream();
        try (var out = new PrintStream(output)) {

            // when
            new CardHelperManager(fixture.platform()).status(alias, out);

            // then
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("Card helper is running.");
        } finally {
            Files.delete(link);
        }
    }

    @Test
    void identifiesTheHelperThroughPlatformArgumentsWithoutJdkArgumentSupport() throws Exception {
        // given
        ReadyFixture fixture = readyFixture();
        when(fixture.platform().commandArguments(fixture.pid())).thenReturn(Optional.of(helperArguments(fixture)));
        var output = new ByteArrayOutputStream();
        try (var out = new PrintStream(output)) {

            // when
            new CardHelperManager(fixture.platform()).status(fixture.paths(), out);

            // then
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("Card helper is running.");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void staleOrReusedPidDoesNotSignalAnUnrelatedProcess(boolean alive) throws Exception {
        // given
        ReadyFixture fixture = readyFixture();
        when(fixture.platform().isAlive(fixture.pid())).thenReturn(alive);
        when(fixture.platform().commandArguments(fixture.pid())).thenReturn(Optional.of(List.of("another-program")));
        var output = new ByteArrayOutputStream();
        try (var out = new PrintStream(output)) {

            // when
            new CardHelperManager(fixture.platform()).stop(fixture.paths(), out);

            // then
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("Card helper is stopped.");
            verify(fixture.platform(), never()).stop(anyLong(), any(), any());
        }
    }

    private ReadyFixture readyFixture() throws IOException {
        Path config = Files.createDirectory(temporary.resolve("config"));
        var paths =
                new LocalWorkerPaths(temporary, config, temporary.resolve("workspaces"), temporary.resolve("state"));
        var files = CardHelperFiles.from(paths);
        files.initialize(config);
        long pid = 12345;
        writeReady(files, pid);
        // Every helper that published readiness created this file; the lock on it ends with the process.
        Files.createFile(files.processLock());
        var platform = mock(ManagedProcessPlatform.class);
        when(platform.isAlive(pid)).thenReturn(true);
        when(platform.start(any(), any(), any(), any(), any())).thenReturn(new ManagedProcessHandle(REPLACEMENT_PID));
        when(platform.stop(eq(REPLACEMENT_PID), any(), any())).thenReturn(true);
        return new ReadyFixture(paths, files, platform, pid);
    }

    @Test
    void stoppedHelperDoesNotAdvertiseReadinessWhenShutdownHooksDoNotRun() throws Exception {
        // given
        ReadyFixture fixture = readyFixture();
        when(fixture.platform().commandArguments(fixture.pid())).thenReturn(Optional.of(helperArguments(fixture)));
        when(fixture.platform().stop(eq(fixture.pid()), any(), any())).thenReturn(true);
        try (var out = new PrintStream(OutputStream.nullOutputStream())) {

            // when
            new CardHelperManager(fixture.platform()).stop(fixture.paths(), out);

            // then
            assertThat(fixture.files().ready()).doesNotExist();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {ConnectedBoardManifest.FILE_NAME, "custom.json"})
    void everySpellingOfTheConfigDirectorySelectsOneHelper(String manifest) throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        var direct = helperPaths(config, manifest);
        var alias = helperPaths(directoryLink(temporary.resolve("config-alias"), config), manifest);
        var platform = startingPlatform(CardHelperFiles.from(direct));
        var manager = new CardHelperManager(platform);
        var output = new ByteArrayOutputStream();
        try (var out = new PrintStream(output)) {

            // when
            manager.start(alias, out);
            manager.start(direct, out);
            manager.status(alias, out);
            manager.stop(direct, out);

            // then
            assertThat(output.toString(StandardCharsets.UTF_8))
                    .containsSubsequence(
                            "Started card helper.",
                            "Card helper is already running.",
                            "Card helper is running.",
                            "Stopped card helper.");
            assertThat(CardHelperFiles.from(alias)).isEqualTo(CardHelperFiles.from(direct));
            verify(platform).start(any(), any(), any(), any(), any());
            verify(platform).stop(eq(REPLACEMENT_PID), any(), any());
        }
    }

    @Test
    void updateThroughAnotherSpellingRestartsEveryManifestsHelper() throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        var custom = helperPaths(config, "custom.json");
        var update =
                helperPaths(directoryLink(temporary.resolve("config-alias"), config), ConnectedBoardManifest.FILE_NAME);
        var manager = new CardHelperManager(startingPlatform(CardHelperFiles.from(custom)));
        var output = new ByteArrayOutputStream();
        try (var out = new PrintStream(output)) {
            manager.start(custom, out);

            // when
            manager.stopAll(update, out);
            manager.startAll(update, out);

            // then
            assertThat(output.toString(StandardCharsets.UTF_8))
                    .containsSubsequence("Started card helper.", "Stopped card helper.", "Started card helper.");
            assertThat(CardHelperInstallations.find(update)).containsExactly(CardHelperFiles.resolve(custom));
        }
    }

    @Test
    void retargetedConfigurationLinkSelectsTheOtherConfigurationsHelper() throws Exception {
        // given
        var first = helperPaths(Files.createDirectory(temporary.resolve("first")), ConnectedBoardManifest.FILE_NAME);
        var second = helperPaths(Files.createDirectory(temporary.resolve("second")), ConnectedBoardManifest.FILE_NAME);
        Path link = directoryLink(temporary.resolve("config-alias"), first.configDir());
        var alias = helperPaths(link, ConnectedBoardManifest.FILE_NAME);
        var firstManager = new CardHelperManager(startingPlatform(CardHelperFiles.from(first)));
        var secondPlatform = startingPlatform(CardHelperFiles.from(second));
        try (var out = new PrintStream(OutputStream.nullOutputStream())) {
            firstManager.start(alias, out);
            firstManager.start(first, out);
            firstManager.stop(alias, out);
            Files.delete(link);
            directoryLink(link, second.configDir());

            // when
            new CardHelperManager(secondPlatform).start(alias, out);

            // then
            assertThat(CardHelperFiles.from(alias)).isEqualTo(CardHelperFiles.from(second));
            assertThat(CardHelperFiles.from(first).ready()).doesNotExist();
            String config = CardHelperFiles.resolve(second).configDir().toString();
            verify(secondPlatform)
                    .start(
                            argThat(command -> command.contains(config)),
                            any(),
                            argThat(environment -> environment
                                            .get("SYMPHONY_TRELLO_CONFIG_DIR")
                                            .equals(config)
                                    && environment
                                            .get("SYMPHONY_TRELLO_MANIFEST")
                                            .startsWith(config)),
                            any(),
                            any());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {ConnectedBoardManifest.FILE_NAME, "custom.json"})
    void movedConfigurationKeepsItsOnlyHelperStoppableThroughALinkInItsPlace(String manifest) throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        var paths = helperPaths(config, manifest);
        var files = CardHelperFiles.from(paths);
        var platform = startingPlatform(files);
        var manager = new CardHelperManager(platform, Duration.ZERO);
        try (var out = new PrintStream(OutputStream.nullOutputStream())) {
            manager.start(paths, out);
            directoryLink(config, Files.move(config, temporary.resolve("moved")));

            // when
            Throwable secondStart = catchThrowable(() -> manager.start(paths, out));
            manager.stopAll(paths, out);

            // then
            assertThat(secondStart).isInstanceOf(IOException.class).hasMessageContaining("card-helper stop --all");
            verify(platform).start(any(), any(), any(), any(), any());
            assertThat(files.ready()).doesNotExist();
        }
    }

    @Test
    void removedConfigurationKeepsItsHelperStoppableThroughItsRealPath() throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        var direct = helperPaths(config, ConnectedBoardManifest.FILE_NAME);
        var alias =
                helperPaths(directoryLink(temporary.resolve("config-alias"), config), ConnectedBoardManifest.FILE_NAME);
        var files = CardHelperFiles.from(alias);
        var manager = new CardHelperManager(startingPlatform(files));
        try (var out = new PrintStream(OutputStream.nullOutputStream())) {
            manager.start(alias, out);
            Files.delete(config);

            // when
            manager.stopAll(direct, out);

            // then
            assertThat(files.ready()).doesNotExist();
        }
    }

    @EnabledOnOs({OS.LINUX, OS.MAC})
    @Test
    void linkWithoutATargetDoesNotSelectAnUnrelatedConfiguration() throws Exception {
        // given
        Path removed = Files.createDirectories(temporary.resolve("other/config"));
        Files.createSymbolicLink(temporary.resolve("hop"), Files.createDirectory(removed.resolveSibling("child")));
        Path link = Files.createSymbolicLink(temporary.resolve("alias"), Path.of("hop/../config"));
        Path unrelated = Files.createDirectory(temporary.resolve("config"));
        Files.delete(removed);

        // when
        CardHelperFiles selected = CardHelperFiles.from(helperPaths(link, ConnectedBoardManifest.FILE_NAME));

        // then
        assertThat(selected)
                .isNotEqualTo(CardHelperFiles.from(helperPaths(unrelated, ConnectedBoardManifest.FILE_NAME)));
    }

    @EnabledOnOs({OS.LINUX, OS.MAC})
    @ParameterizedTest
    @ValueSource(strings = {ConnectedBoardManifest.FILE_NAME, "custom.json", "nested/custom.json"})
    void changingLinkNeverCombinesOneConfigurationWithAnotherManifest(String manifest) throws Exception {
        // given
        Path first = Files.createDirectories(temporary.resolve("first/nested")).getParent();
        Path second =
                Files.createDirectories(temporary.resolve("second/nested")).getParent();
        Path link = Files.createSymbolicLink(temporary.resolve("config-alias"), first);
        var paths = helperPaths(link, manifest);
        var stop = new AtomicBoolean();
        List<LocalWorkerPaths> resolved = new ArrayList<>();
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<?> changes = executor.submit(() -> {
                while (!stop.get()) {
                    for (Path target : List.of(second, first)) {
                        Path next = Files.createSymbolicLink(temporary.resolve("next"), target);
                        Files.move(next, link, StandardCopyOption.ATOMIC_MOVE);
                    }
                }
                return null;
            });

            // when
            try {
                for (int attempt = 0; attempt < 20_000; attempt++) {
                    resolved.add(CardHelperFiles.resolve(paths));
                }
            } finally {
                stop.set(true);
            }
            changes.get();
        }

        // then
        assertThat(resolved)
                .allSatisfy(selection -> assertThat(selection.manifestPath())
                        .isEqualTo(selection.configDir().resolve(manifest)));
    }

    @EnabledOnOs({OS.LINUX, OS.MAC})
    @Test
    void differentManifestsOfOneConfigurationKeepSeparateHelpers() throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        var standard = helperPaths(config, ConnectedBoardManifest.FILE_NAME);
        var custom = helperPaths(config, "custom.json");
        Files.createSymbolicLink(custom.manifestPath(), Files.createFile(standard.manifestPath()));

        // when
        CardHelperFiles selected = CardHelperFiles.from(custom);

        // then
        assertThat(selected).isNotEqualTo(CardHelperFiles.from(standard));
    }

    @EnabledOnOs({OS.LINUX, OS.MAC})
    @Test
    void configurationLinkThatLeadsToItselfKeepsAnIdentity() throws Exception {
        // given
        Path link = Files.createSymbolicLink(temporary.resolve("loop"), Path.of("loop"));
        var paths = helperPaths(link, ConnectedBoardManifest.FILE_NAME);

        // when
        LocalWorkerPaths resolved = CardHelperFiles.resolve(paths);

        // then
        assertThat(resolved.configDir()).isEqualTo(temporary.toRealPath().resolve("loop"));
    }

    private LocalWorkerPaths helperPaths(Path config, String manifest) {
        return new LocalWorkerPaths(temporary, config, temporary.resolve("workspaces"), temporary.resolve("state"))
                .withManifestPath(config.resolve(manifest));
    }

    /// Starts only a helper of `files`, which then runs until it is stopped.
    private static ManagedProcessPlatform startingPlatform(CardHelperFiles files) throws IOException {
        var platform = mock(ManagedProcessPlatform.class);
        String marker = "-Dsymphony.trello.card_helper_root=" + files.root();
        when(platform.start(argThat(command -> command.contains(marker)), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    writeReady(files, REPLACEMENT_PID);
                    when(platform.isAlive(REPLACEMENT_PID)).thenReturn(true);
                    return new ManagedProcessHandle(REPLACEMENT_PID);
                });
        when(platform.commandArguments(REPLACEMENT_PID))
                .thenReturn(Optional.of(List.of(marker, CardHelperMain.class.getName())));
        when(platform.stop(eq(REPLACEMENT_PID), any(), any())).thenAnswer(invocation -> {
            Files.delete(files.ready());
            when(platform.isAlive(REPLACEMENT_PID)).thenReturn(false);
            return true;
        });
        return platform;
    }

    private record ReadyFixture(
            LocalWorkerPaths paths, CardHelperFiles files, ManagedProcessPlatform platform, long pid) {}

    @Test
    void failedReadyHandshakeStopsOnlyTheChildItStarted() throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        var paths =
                new LocalWorkerPaths(temporary, config, temporary.resolve("workspaces"), temporary.resolve("state"));
        var platform = mock(ManagedProcessPlatform.class);
        when(platform.start(any(), any(), any(), any(), any())).thenReturn(new ManagedProcessHandle(12345));
        when(platform.stop(eq(12345L), any(), any())).thenReturn(true);
        var manager = new CardHelperManager(platform, Duration.ZERO);
        try (var out = new PrintStream(OutputStream.nullOutputStream())) {

            // when
            Throwable thrown = catchThrowable(() -> manager.start(paths, out));

            // then
            assertThat(thrown).isInstanceOf(IOException.class).hasMessageContaining("cannot start card helper");
            verify(platform).stop(eq(12345L), any(), any());
        }
    }
}
