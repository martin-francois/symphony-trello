package ch.fmartin.symphony.trello.setup;

import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import ch.fmartin.symphony.trello.testsupport.BoundedWait;
import ch.fmartin.symphony.trello.testsupport.MutableClock;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class CardHelperClientTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @TempDir
    Path temporary;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void receivesCardOutputWithoutReadingConfigOrRequiringHostPidVisibility(boolean hiddenHostPid) throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("trusted-config"));
        var files = new CardHelperFiles(temporary.resolve("state/card-helper/installation"));
        var client = new CardHelperClient(Map.of(), TIMEOUT);
        try (var server = new CardHelperServer(config, files, (request, out) -> {
                    assertThat(request.configDir()).hasValue(config);
                    out.print("card result\n");
                    return 0;
                });
                var executor = Executors.newSingleThreadExecutor();
                var output = new ByteArrayOutputStream();
                var out = new PrintStream(output, false, StandardCharsets.UTF_8)) {
            if (hiddenHostPid) {
                var json = CardHelperProtocol.json();
                var ready = json.readValue(Files.readAllBytes(files.ready()), CardHelperProtocol.Ready.class);
                Files.write(
                        files.ready(),
                        json.writeValueAsBytes(
                                new CardHelperProtocol.Ready(ready.version(), ready.generation(), Long.MAX_VALUE)));
            }
            var serving = executor.submit(() -> {
                server.serve();
                return null;
            });

            // when
            int result;
            try (server) {
                result = client.run(request(), files, out);
            }
            serving.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            // then
            assertThat(result).isZero();
            assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("card result\n");
        }
    }

    /// A sandbox denies the config directory. Here nobody can look at the link that selects it.
    @CsvSource({"true,true", "false,false"})
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @ParameterizedTest
    void restrictedClientFindsTheHelperOfALinkThroughItsProfile(boolean usesProfile, boolean reached) throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("trusted-config"));
        Path denied = Files.createDirectory(temporary.resolve("denied"));
        Path link = Files.createSymbolicLink(denied.resolve("config-alias"), config);
        var paths = new LocalWorkerPaths(
                temporary.resolve("app"), link, temporary.resolve("workspaces"), temporary.resolve("state"));
        Map<String, String> environment = new HashMap<>(Map.of(
                "SYMPHONY_TRELLO_CONFIG_DIR", link.toString(),
                "SYMPHONY_TRELLO_STATE_HOME", paths.stateHome().toString()));
        if (usesProfile) {
            environment.putAll(profileEnvironment(CardHelperProfile.render(paths, paths.workspaceRoot(), Map.of())));
        }
        var client = new CardHelperClient(environment, TIMEOUT);
        try (var server = new CardHelperServer(config, CardHelperFiles.from(paths), (request, out) -> 0);
                var executor = Executors.newSingleThreadExecutor();
                var out = new PrintStream(OutputStream.nullOutputStream())) {
            var serving = executor.submit(() -> {
                server.serve();
                return null;
            });
            Files.setPosixFilePermissions(denied, Set.of());

            // when
            Throwable failure;
            try (server) {
                failure = catchThrowable(() -> client.run(request(), out));
            } finally {
                Files.setPosixFilePermissions(denied, PosixFilePermissions.fromString("rwx------"));
            }
            serving.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            // then
            assertThat(failure == null)
                    .as("client result without a failure: %s", failure)
                    .isEqualTo(reached);
        }
    }

    private static Map<String, String> profileEnvironment(String profile) {
        String table = "[shell_environment_policy.set]\n";
        return profile.substring(profile.indexOf(table) + table.length())
                .lines()
                .map(line -> line.split(" = ", 2))
                .collect(toImmutableMap(
                        variable -> variable[0],
                        variable -> CardHelperProtocol.json().readValue(variable[1], String.class)));
    }

    @Test
    void unavailableHelperDoesNotFallBackToDirectCredentialUse() throws Exception {
        // given
        var files = new CardHelperFiles(temporary.resolve("missing-helper"));
        var client = new CardHelperClient(Map.of(), TIMEOUT);
        try (var output = new ByteArrayOutputStream();
                var out = new PrintStream(output, false, StandardCharsets.UTF_8)) {

            // when
            Throwable thrown = catchThrowable(() -> client.run(request(), files, out));

            // then
            assertThat(thrown).isInstanceOf(TrelloBoardSetupException.class).hasMessageContaining("trusted terminal");
            assertThat(files.root()).doesNotExist();
            assertThat(output.toString(StandardCharsets.UTF_8)).isEmpty();
        }
    }

    @Test
    void staleHeartbeatFailsFastAsUnavailableWithoutPublishingARequest() throws Exception {
        // given
        var clock = new MutableClock(Instant.parse("2026-10-31T12:00:00Z"));
        CardHelperFiles files = crashedHelper(clock);
        clock.advance(CardHelperProtocol.HEARTBEAT_STALE_AFTER.plusMillis(1));
        var client = new CardHelperClient(Map.of(), TIMEOUT, clock, Duration.ofMillis(10));
        try (var output = new ByteArrayOutputStream();
                var out = new PrintStream(output, false, StandardCharsets.UTF_8)) {

            // when
            Throwable thrown = catchThrowable(() -> client.run(request(), files, out));

            // then
            assertThat(thrown)
                    .isInstanceOfSatisfying(
                            TrelloBoardSetupException.class,
                            failure -> assertThat(failure.code()).isEqualTo(CardHelperProtocol.UNAVAILABLE_CODE));
            assertThat(files.requests()).isEmptyDirectory();
        }
    }

    @Test
    void helperDeathWhileWaitingStopsTheWaitAndWithdrawsTheUnclaimedRequest() throws Exception {
        // given
        var clock = new MutableClock(Instant.parse("2026-10-31T12:00:00Z"));
        CardHelperFiles files = crashedHelper(clock);
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<Throwable> running = publishedRun(executor, files, clock);

            // when
            clock.advance(CardHelperProtocol.HEARTBEAT_STALE_AFTER.plusMillis(1));
            Throwable thrown = running.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            // then
            assertThat(thrown)
                    .isInstanceOfSatisfying(
                            TrelloBoardSetupException.class,
                            failure -> assertThat(failure.code()).isEqualTo(CardHelperProtocol.UNAVAILABLE_CODE));
            assertThat(files.requests()).isEmptyDirectory();
        }
    }

    @Test
    void expiredWaitWithdrawsTheRequestThatALiveHelperNeverClaimed() throws Exception {
        // given
        var clock = new MutableClock(Instant.parse("2026-10-31T12:00:00Z"));
        CardHelperFiles files = crashedHelper(clock);
        var client = new CardHelperClient(Map.of(), Duration.ofMillis(100), clock, Duration.ofMillis(10));

        // when
        Throwable thrown = failureOf(client, files);

        // then
        assertThat(thrown)
                .isInstanceOfSatisfying(
                        TrelloBoardSetupException.class,
                        failure -> assertThat(failure.code()).isEqualTo(CardHelperProtocol.UNAVAILABLE_CODE));
        assertThat(files.requests()).isEmptyDirectory();
    }

    @Test
    void claimedRequestWithoutReplyKeepsTheUncertainOutcomeWhenTheHelperDies() throws Exception {
        // given
        var clock = new MutableClock(Instant.parse("2026-10-31T12:00:00Z"));
        CardHelperFiles files = crashedHelper(clock);
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<Throwable> running = publishedRun(executor, files, clock);
            Path request = publishedRequest(files);
            var submission = CardHelperProtocol.json()
                    .readValue(Files.readAllBytes(request), CardHelperProtocol.Submission.class);
            // The helper claims a request by moving it out of the queue.
            Files.move(request, files.submission(CardHelperFiles.requestId(request)));

            // when
            clock.advance(CardHelperProtocol.HEARTBEAT_STALE_AFTER.plusMillis(1));
            Throwable thrown = running.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            // then
            assertThat(submission.expiresAtEpochMillis())
                    .isEqualTo(
                            Instant.parse("2026-10-31T12:00:00Z").plus(TIMEOUT).toEpochMilli());
            assertThat(thrown)
                    .isInstanceOfSatisfying(
                            TrelloBoardSetupException.class,
                            failure -> assertThat(failure.code()).isEqualTo(CardHelperProtocol.OUTCOME_UNKNOWN_CODE));
        }
    }

    @Test
    void ioFailureAfterPublicationIsAnUncertainOutcome() throws Exception {
        // given
        var clock = new MutableClock(Instant.parse("2026-10-31T12:00:00Z"));
        CardHelperFiles files = crashedHelper(clock);
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<Throwable> running = publishedRun(executor, files, clock);
            Path request = publishedRequest(files);
            // A non-empty directory under the request's name makes the withdrawal's delete fail.
            Files.delete(request);
            Files.createFile(Files.createDirectory(request).resolve("occupied"));

            // when
            clock.advance(CardHelperProtocol.HEARTBEAT_STALE_AFTER.plusMillis(1));
            Throwable thrown = running.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            // then
            assertThat(thrown)
                    .isInstanceOfSatisfying(
                            TrelloBoardSetupException.class,
                            failure -> assertThat(failure.code()).isEqualTo(CardHelperProtocol.OUTCOME_UNKNOWN_CODE))
                    .hasCauseInstanceOf(IOException.class);
        }
    }

    @CsvSource({"true, " + CardHelperProtocol.OUTCOME_UNKNOWN_CODE, "false, " + CardHelperProtocol.UNAVAILABLE_CODE})
    @ParameterizedTest(name = "claimed: {0}")
    void interruptAfterPublicationIsUncertainOnlyWhenTheHelperClaimedTheRequest(boolean claimed, String expectedCode)
            throws Exception {
        // given
        var clock = new MutableClock(Instant.parse("2026-10-31T12:00:00Z"));
        CardHelperFiles files = crashedHelper(clock);
        var client = new CardHelperClient(Map.of(), TIMEOUT, clock, TIMEOUT);
        var interruptRestored = new AtomicBoolean();
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<Throwable> running = executor.submit(() -> {
                Throwable failure = failureOf(client, files);
                interruptRestored.set(Thread.currentThread().isInterrupted());
                return failure;
            });
            awaitPublishedRequest(files);
            if (claimed) {
                Path request = publishedRequest(files);
                Files.move(request, files.submission(CardHelperFiles.requestId(request)));
            }

            // when
            executor.shutdownNow();
            Throwable thrown = running.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            // then
            assertThat(thrown)
                    .isInstanceOfSatisfying(
                            TrelloBoardSetupException.class,
                            failure -> assertThat(failure.code()).isEqualTo(expectedCode))
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(files.requests()).isEmptyDirectory();
            assertThat(interruptRestored)
                    .as("the client keeps the interrupt visible to its caller")
                    .isTrue();
        }
    }

    /// Starts a client request in the background and returns once the request is in the queue.
    private static Future<Throwable> publishedRun(ExecutorService executor, CardHelperFiles files, MutableClock clock)
            throws Exception {
        var client = new CardHelperClient(Map.of(), TIMEOUT, clock, Duration.ofMillis(10));
        Future<Throwable> running = executor.submit(() -> failureOf(client, files));
        awaitPublishedRequest(files);
        return running;
    }

    /// The client stages its request in the queue directory under another name before it publishes it.
    private static void awaitPublishedRequest(CardHelperFiles files) throws Exception {
        BoundedWait.until(
                TIMEOUT,
                () -> files.requests().toFile().list((directory, name) -> name.endsWith(".request")).length > 0,
                "the client publishes its request");
    }

    private static Throwable failureOf(CardHelperClient client, CardHelperFiles files) {
        try (var out = new PrintStream(OutputStream.nullOutputStream(), false, StandardCharsets.UTF_8)) {
            return catchThrowable(() -> client.run(request(), files, out));
        }
    }

    private static Path publishedRequest(CardHelperFiles files) {
        return files.requests().resolve(files.requests().toFile().list()[0]);
    }

    /// A helper killed without cleanup leaves its readiness record with its last heartbeat.
    private CardHelperFiles crashedHelper(MutableClock clock) throws Exception {
        Path config = Files.createDirectory(temporary.resolve("trusted-config"));
        var files = new CardHelperFiles(temporary.resolve("state/card-helper/installation"));
        files.initialize(config);
        Files.write(
                files.ready(),
                CardHelperProtocol.json()
                        .writeValueAsBytes(
                                new CardHelperProtocol.Ready(CardHelperProtocol.VERSION, UUID.randomUUID(), 12345)));
        files.recordHeartbeat(clock.millis());
        return files;
    }

    private static CardCommandRequest request() {
        return new CardCommandRequest(
                Optional.of("board-1"),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                true,
                new CardCommandRequest.ListCards(Optional.empty()));
    }
}
