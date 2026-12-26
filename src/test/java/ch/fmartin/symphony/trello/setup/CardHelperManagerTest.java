package ch.fmartin.symphony.trello.setup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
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
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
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
