package ch.fmartin.symphony.trello.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.fmartin.symphony.trello.telemetry.HeartbeatReporter.CheckResult;
import ch.fmartin.symphony.trello.telemetry.TelemetryStateStore.Update;
import ch.fmartin.symphony.trello.testsupport.MutableClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

final class HeartbeatReporterTest {
    private static final ObjectMapper JSON = new JsonMapper();
    private static final Duration ONE_MINUTE = Duration.ofMinutes(1);

    @TempDir
    Path tempDir;

    private Path stateDir;
    private TelemetryStateStore store;
    private final MutableClock clock = new MutableClock(TelemetryFixture.NOON);
    private final PostHogCaptureClient client = mock();
    private final List<String> output = new ArrayList<>();
    /// Tasks run only when the test says so, in FIFO order like the worker executor; this models a
    /// slow request.
    private final Deque<Runnable> queued = new ArrayDeque<>();
    private final Executor deferred = queued::add;

    @BeforeEach
    void setUp() throws IOException {
        stateDir = TelemetryFixture.installedStateDir(tempDir);
        store = new TelemetryStateStore(stateDir);
        when(client.endpoint()).thenReturn(TelemetryFixture.LOOPBACK_ENDPOINT);
        when(client.requestTimeout()).thenReturn(PostHogCaptureClient.REQUEST_TIMEOUT);
    }

    @Test
    void firstReadyWorkerRegistersPrintsTheNoticeAndStartsTheGracePeriodOnce() {
        // given
        HeartbeatReporter first = reporter(TelemetryEnvironment.none(), Runnable::run);
        HeartbeatReporter second = reporter(TelemetryEnvironment.none(), Runnable::run);

        // when
        CheckResult firstResult = first.check();
        clock.advance(ONE_MINUTE);
        CheckResult secondResult = second.check();
        TelemetryState state = store.read().stateOrInitial();

        // then
        assertThat(firstResult).isEqualTo(CheckResult.GRACE);
        assertThat(secondResult).isEqualTo(CheckResult.GRACE);
        assertThat(state.hasIdentity())
                .as("identity created at the first ready worker")
                .isTrue();
        assertThat(state.registeredOn()).isEqualTo(LocalDate.of(2026, 9, 22));
        assertThat(state.firstWorkerDeadline())
                .isEqualTo(TelemetryFixture.NOON.plus(TelemetryNotice.FIRST_REPORT_GRACE));
        assertThat(state.noticeRevision()).isEqualTo(TelemetryNotice.REVISION);
        assertThat(output)
                .singleElement()
                .asString()
                .contains("First report in 5 minutes")
                .contains("Disable: ");
        verify(client, never()).capture(anyString());
    }

    @Test
    void firstHeartbeatIsSentAfterTheGraceDeadlineAndRecordedOnce() throws IOException {
        // given
        when(client.capture(anyString())).thenReturn(CaptureOutcome.accepted(200));
        HeartbeatReporter reporter = reporter(TelemetryEnvironment.none(), Runnable::run);
        reporter.check();

        // when
        clock.advance(TelemetryNotice.FIRST_REPORT_GRACE.minusSeconds(1));
        CheckResult beforeDeadline = reporter.check();
        clock.advance(Duration.ofSeconds(1));
        CheckResult atDeadline = reporter.check();
        CheckResult again = reporter.check();
        TelemetryState state = store.read().stateOrInitial();

        // then
        assertThat(beforeDeadline).isEqualTo(CheckResult.GRACE);
        assertThat(atDeadline).isEqualTo(CheckResult.DISPATCHED);
        assertThat(again).isEqualTo(CheckResult.DONE_TODAY);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(client).capture(body.capture());
        JsonNode sent = JSON.readTree(body.getValue());
        assertThat(sent.get("distinct_id").asString())
                .isEqualTo(state.installationId().toString());
        assertThat(sent.get("timestamp").asString()).isEqualTo("2026-09-22T12:05:00Z");
        assertThat(sent.get("properties").get("app_version").asString()).isEqualTo(TelemetryFixture.INSTALLED_VERSION);
        assertThat(sent.get("properties").get("connected_board_count").asInt()).isEqualTo(3);
        assertThat(state.lastReportedDate()).isEqualTo(LocalDate.of(2026, 9, 22));
        assertThat(state.pendingReport()).isNull();
        assertThat(state.claim()).isNull();
    }

    @Test
    void identityCreatedInTheSameTransactionAsTheFirstClaimIsSent() throws IOException {
        // given
        // A state whose grace period ended but that was never registered, for example when the
        // deadline was stored by a worker that could not reach the network.
        when(client.capture(anyString())).thenReturn(CaptureOutcome.accepted(200));
        store.update(state -> Update.write(
                state.withFirstWorkerDeadline(TelemetryFixture.NOON.minusSeconds(1))
                        .withNotice(TelemetryNotice.REVISION, TelemetryFixture.NOON.minusSeconds(1)),
                null));
        HeartbeatReporter reporter = reporter(TelemetryEnvironment.none(), Runnable::run);

        // when
        CheckResult result = reporter.check();
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(client).capture(body.capture());
        JsonNode sent = JSON.readTree(body.getValue());

        // then
        assertThat(result).isEqualTo(CheckResult.DISPATCHED);
        assertThat(sent.get("properties").get("registered_on").asString()).isEqualTo("2026-09-22");
        assertThat(sent.get("distinct_id").asString())
                .isEqualTo(store.read().stateOrInitial().installationId().toString());
    }

    @Test
    void restartsDuringGraceKeepTheOriginalDeadlineAndDoNotRepeatTheNotice() {
        // given
        HeartbeatReporter reporter = reporter(TelemetryEnvironment.none(), Runnable::run);
        reporter.check();
        Instant deadline = store.read().stateOrInitial().firstWorkerDeadline();

        // when
        clock.advance(Duration.ofMinutes(3));
        HeartbeatReporter restarted = reporter(TelemetryEnvironment.none(), Runnable::run);
        CheckResult result = restarted.check();

        // then
        assertThat(result).isEqualTo(CheckResult.GRACE);
        assertThat(store.read().stateOrInitial().firstWorkerDeadline()).isEqualTo(deadline);
        assertThat(output).hasSize(1);
    }

    @Test
    void oneAcceptedReportPerUtcDayAcrossMidnightAndRestarts() {
        // given
        when(client.capture(anyString())).thenReturn(CaptureOutcome.accepted(200));
        HeartbeatReporter reporter = readyReporter();

        // when
        CheckResult first = reporter.check();
        clock.advance(Duration.ofHours(6));
        CheckResult sameDayRestart =
                reporter(TelemetryEnvironment.none(), Runnable::run).check();
        clock.set(Instant.parse("2026-09-23T00:00:30Z"));
        CheckResult nextDay = reporter.check();

        // then
        assertThat(List.of(first, sameDayRestart, nextDay))
                .containsExactly(CheckResult.DISPATCHED, CheckResult.DONE_TODAY, CheckResult.DISPATCHED);
        verify(client, times(2)).capture(anyString());
        assertThat(store.read().stateOrInitial().lastReportedDate()).isEqualTo(LocalDate.of(2026, 9, 23));
    }

    @Test
    void transientFailuresRetryWithBoundedBackoffAndTheSameEventIdentity() throws IOException {
        // given
        when(client.capture(anyString()))
                .thenReturn(CaptureOutcome.transientFailure(Optional.of(503), Optional.empty(), "HTTP 503"))
                .thenReturn(CaptureOutcome.transientFailure(
                        Optional.of(429), Optional.of(Duration.ofSeconds(120)), "HTTP 429"))
                .thenReturn(CaptureOutcome.accepted(200));
        HeartbeatReporter reporter = readyReporter();

        // when
        Instant firstAttempt = clock.instant();
        reporter.check();
        TelemetryState afterFirst = store.read().stateOrInitial();
        CheckResult tooEarly = reporter.check();
        clock.advance(Duration.ofSeconds(61));
        Instant secondAttemptAt = clock.instant();
        CheckResult secondAttempt = reporter.check();
        TelemetryState afterSecond = store.read().stateOrInitial();
        clock.advance(Duration.ofSeconds(121));
        CheckResult thirdAttempt = reporter.check();
        ArgumentCaptor<String> bodies = ArgumentCaptor.forClass(String.class);
        verify(client, times(3)).capture(bodies.capture());

        // then
        assertThat(afterFirst.retry()).satisfies(retry -> {
            assertThat(retry.attempts()).isOne();
            assertThat(retry.notBefore()).isEqualTo(firstAttempt.plus(HeartbeatReporter.RETRY_BACKOFF.getFirst()));
        });
        assertThat(tooEarly).isEqualTo(CheckResult.WAITING);
        assertThat(secondAttempt).isEqualTo(CheckResult.DISPATCHED);
        assertThat(afterSecond.retry().notBefore())
                .as("Retry-After replaces the backoff step")
                .isEqualTo(secondAttemptAt.plusSeconds(120));
        assertThat(thirdAttempt).isEqualTo(CheckResult.DISPATCHED);
        List<String> sent = bodies.getAllValues();
        assertThat(sent)
                .extracting(body -> parse(body).get("uuid").asString())
                .containsOnly(parse(sent.getFirst()).get("uuid").asString());
        assertThat(sent)
                .extracting(body -> parse(body).get("timestamp").asString())
                .containsOnly("2026-09-22T12:05:00Z");
        assertThat(store.read().stateOrInitial().lastReportedDate()).isEqualTo(LocalDate.of(2026, 9, 22));
    }

    @Test
    void anUnreadableResponseBodyIsRetriedWithTheSameEventAndAdvancesNothing() throws IOException {
        // given
        when(client.capture(anyString()))
                .thenReturn(
                        CaptureOutcome.transientFailure(Optional.of(200), Optional.empty(), "response body unreadable"))
                .thenReturn(CaptureOutcome.accepted(200));
        HeartbeatReporter reporter = readyReporter();

        // when
        Instant firstAttempt = clock.instant();
        reporter.check();
        TelemetryState afterFailure = store.read().stateOrInitial();
        clock.advance(Duration.ofSeconds(61));
        reporter.check();
        TelemetryState afterRetry = store.read().stateOrInitial();
        ArgumentCaptor<String> bodies = ArgumentCaptor.forClass(String.class);
        verify(client, times(2)).capture(bodies.capture());
        List<String> sent = bodies.getAllValues();

        // then
        assertThat(afterFailure.lastReported())
                .as("a body that never arrived whole proves nothing")
                .isEmpty();
        assertThat(afterFailure.pending())
                .map(pending -> pending.eventUuid().toString())
                .hasValue(parse(sent.getFirst()).get("uuid").asString());
        assertThat(afterFailure.retry()).satisfies(retry -> {
            assertThat(retry.reason()).isEqualTo("response body unreadable");
            assertThat(retry.attempts()).isOne();
            assertThat(retry.notBefore()).isEqualTo(firstAttempt.plus(HeartbeatReporter.RETRY_BACKOFF.getFirst()));
        });
        assertThat(sent)
                .extracting(body -> parse(body).get("uuid").asString())
                .containsOnly(parse(sent.getFirst()).get("uuid").asString());
        assertThat(afterRetry.lastReportedDate()).isEqualTo(LocalDate.of(2026, 9, 22));
        assertThat(afterRetry.pending()).isEmpty();
    }

    @Test
    void stalePendingReportIsReplacedByAFreshSnapshotOnTheNextDay() throws IOException {
        // given
        when(client.capture(anyString()))
                .thenReturn(CaptureOutcome.transientFailure(Optional.empty(), Optional.empty(), "connection failed"))
                .thenReturn(CaptureOutcome.transientFailure(Optional.of(503), Optional.empty(), "HTTP 503"));
        HeartbeatReporter reporter = readyReporter();
        reporter.check();
        store.update(state -> Update.write(state.withCounters(9, 0), null));

        // when
        clock.set(Instant.parse("2026-09-23T08:00:00Z"));
        CheckResult nextDay = reporter.check();
        ArgumentCaptor<String> bodies = ArgumentCaptor.forClass(String.class);
        verify(client, times(2)).capture(bodies.capture());
        JsonNode fresh = JSON.readTree(bodies.getAllValues().get(1));

        // then
        assertThat(nextDay).isEqualTo(CheckResult.DISPATCHED);
        assertThat(store.read().stateOrInitial().retry())
                .as("a fresh report starts its own backoff instead of inheriting the stale attempt count")
                .satisfies(retry -> {
                    assertThat(retry.attempts()).isOne();
                    assertThat(retry.reason()).isEqualTo("HTTP 503");
                });
        assertThat(fresh.get("timestamp").asString()).isEqualTo("2026-09-23T08:00:00Z");
        assertThat(fresh.get("properties").get("board_imports_total").asInt()).isEqualTo(9);
        assertThat(fresh.get("uuid").asString())
                .isNotEqualTo(JSON.readTree(bodies.getAllValues().getFirst())
                        .get("uuid")
                        .asString());
    }

    @Test
    void stalePendingReportIsReplacedEvenWhileItsBackoffIsStillRunning() {
        // given
        when(client.capture(anyString()))
                .thenReturn(CaptureOutcome.transientFailure(
                        Optional.of(429), Optional.of(PostHogCaptureClient.MAX_RETRY_AFTER), "HTTP 429"))
                .thenReturn(CaptureOutcome.accepted(200));
        HeartbeatReporter reporter = readyReporter();
        clock.set(Instant.parse("2026-09-22T23:30:00Z"));
        reporter.check();

        // when
        clock.set(Instant.parse("2026-09-23T00:05:00Z"));
        CheckResult nextDay = reporter.check();
        TelemetryState state = store.read().stateOrInitial();

        // then
        assertThat(nextDay).isEqualTo(CheckResult.DISPATCHED);
        assertThat(state.lastReportedDate()).isEqualTo(LocalDate.of(2026, 9, 23));
        assertThat(state.retry()).isNull();
    }

    @Test
    void aStoredDisableStaysDisabledAcrossRestartsAndTicksBeyondTheGracePeriod() {
        // given
        UUID id = UUID.randomUUID();
        store.update(state -> Update.write(
                state.withIdentity(id, LocalDate.of(2026, 9, 1))
                        .withCounters(4, 2)
                        .withFirstWorkerDeadline(TelemetryFixture.NOON.minusSeconds(1))
                        .withMode(TelemetryMode.DISABLED),
                null));

        // when
        List<CheckResult> results = new ArrayList<>();
        for (int restart = 0; restart < 3; restart++) {
            HeartbeatReporter worker = reporter(TelemetryEnvironment.none(), Runnable::run);
            results.add(worker.check());
            clock.advance(Duration.ofMinutes(6));
            results.add(worker.check());
        }
        TelemetryState state = store.read().stateOrInitial();

        // then
        assertThat(results).containsOnly(CheckResult.DISABLED);
        verify(client, never()).capture(anyString());
        assertThat(state.installationId())
                .as("the identity is neither replaced nor removed")
                .isEqualTo(id);
        assertThat(state.boardImportsTotal()).isEqualTo(4);
        assertThat(state.mode()).isEqualTo(TelemetryMode.DISABLED);
    }

    @Test
    void quotaLimitedResponseIsDeferredNotRecordedAsAccepted() {
        // given
        when(client.capture(anyString())).thenReturn(CaptureOutcome.quotaLimited(200));
        HeartbeatReporter reporter = readyReporter();

        // when
        CheckResult first = reporter.check();
        clock.advance(Duration.ofHours(1));
        CheckResult later = reporter.check();
        TelemetryState state = store.read().stateOrInitial();

        // then
        assertThat(first).isEqualTo(CheckResult.DISPATCHED);
        assertThat(later)
                .as("no retry storm against a quota that would drop the event again")
                .isEqualTo(CheckResult.WAITING);
        assertThat(state.lastReportedDate())
                .as("a dropped event is not an accepted report")
                .isNull();
        assertThat(state.retry().reason()).isEqualTo("accepted but quota-limited");
        assertThat(state.retry().notBefore()).isEqualTo(Instant.parse("2026-09-23T00:00:00Z"));
        verify(client).capture(anyString());
    }

    @MethodSource("modeRoundTripsAfterADailyHold")
    @ParameterizedTest(name = "{0}")
    void aModeRoundTripDoesNotLiftTheHoldUntilTheNextUtcDay(
            String scenario, CaptureOutcome outcome, TelemetryMode interim) {
        // given
        when(client.capture(anyString())).thenReturn(outcome).thenReturn(CaptureOutcome.accepted(200));
        HeartbeatReporter reporter = readyReporter();
        reporter.check();

        // when
        store.update(state -> Update.write(state.withMode(interim), null));
        store.update(state -> Update.write(state.withMode(TelemetryMode.ENABLED), null));
        clock.advance(Duration.ofHours(1));
        CheckResult sameDay = reporter.check();
        clock.set(Instant.parse("2026-09-23T00:00:30Z"));
        CheckResult nextDay = reporter.check();

        // then
        assertThat(sameDay)
                .as("%s: the hold until the next UTC day survives the preference change", scenario)
                .isEqualTo(CheckResult.WAITING);
        assertThat(nextDay)
                .as("%s: the next UTC day sends a fresh report", scenario)
                .isEqualTo(CheckResult.DISPATCHED);
        verify(client, times(2)).capture(anyString());
        assertThat(store.read().stateOrInitial().lastReportedDate()).isEqualTo(LocalDate.of(2026, 9, 23));
    }

    static List<Arguments> modeRoundTripsAfterADailyHold() {
        CaptureOutcome quotaLimited = CaptureOutcome.quotaLimited(200);
        CaptureOutcome permanent = CaptureOutcome.permanentFailure(401, "project token rejected");
        return List.of(
                Arguments.of("quota-limited, disable, enable", quotaLimited, TelemetryMode.DISABLED),
                Arguments.of("quota-limited, debug, enable", quotaLimited, TelemetryMode.DEBUG),
                Arguments.of("permanent failure, disable, enable", permanent, TelemetryMode.DISABLED));
    }

    @Test
    void firstWorkerPrintsTheNoticeWithTheRealDeadlineEvenAfterSetupDisclosure() {
        // given
        UUID id = UUID.randomUUID();
        store.update(state -> Update.write(
                state.withIdentity(id, LocalDate.of(2026, 9, 20))
                        .withNotice(TelemetryNotice.REVISION, TelemetryFixture.NOON.minusSeconds(600))
                        .withCounters(1, 0),
                null));
        HeartbeatReporter first = reporter(TelemetryEnvironment.none(), Runnable::run);
        HeartbeatReporter second = reporter(TelemetryEnvironment.none(), Runnable::run);

        // when
        CheckResult firstResult = first.check();
        clock.advance(Duration.ofMinutes(2));
        CheckResult secondResult = second.check();
        TelemetryState state = store.read().stateOrInitial();

        // then
        assertThat(List.of(firstResult, secondResult)).containsOnly(CheckResult.GRACE);
        assertThat(output).singleElement().asString().contains("First report in 5 minutes");
        assertThat(state.installationId())
                .as("setup identity and counters are kept")
                .isEqualTo(id);
        assertThat(state.boardImportsTotal()).isOne();
        assertThat(state.firstWorkerDeadline())
                .isEqualTo(TelemetryFixture.NOON.plus(TelemetryNotice.FIRST_REPORT_GRACE));
    }

    @Test
    void aClockThatMovesBackwardsDoesNotProduceASecondReportForACoveredDay() {
        // given
        // The report for the 23rd was accepted shortly after midnight.
        when(client.capture(anyString())).thenReturn(CaptureOutcome.accepted(200));
        HeartbeatReporter reporter = readyReporter();
        clock.set(Instant.parse("2026-09-23T00:30:00Z"));
        reporter.check();

        // when
        // The clock is corrected backwards into the 22nd, after the grace deadline.
        clock.set(Instant.parse("2026-09-22T23:50:00Z"));
        CheckResult yesterdayAgain = reporter.check();

        // then
        assertThat(yesterdayAgain).isEqualTo(CheckResult.DONE_TODAY);
        assertThat(store.read().stateOrInitial().lastReportedDate()).isEqualTo(LocalDate.of(2026, 9, 23));
        verify(client).capture(anyString());
    }

    @Test
    void anInFlightDeliveryBlocksFurtherClaimsUntilItFinishes() {
        // given
        HeartbeatReporter reporter = reporterReady(TelemetryEnvironment.none(), deferred);
        when(client.capture(anyString())).thenAnswer(invocation -> {
            // The request has already started. Advancing the clock must not queue another behind it.
            clock.advance(HeartbeatReporter.CLAIM_LIFETIME.plusSeconds(1));
            assertThat(reporter.check())
                    .as("no second attempt is queued while capture is running")
                    .isEqualTo(CheckResult.WAITING);
            return CaptureOutcome.accepted(200);
        });

        // when
        CheckResult claimed = reporter.check();
        queued.forEach(Runnable::run);
        CheckResult afterwards = reporter.check();

        // then
        assertThat(claimed).isEqualTo(CheckResult.DISPATCHED);
        assertThat(queued).hasSize(1);
        assertThat(afterwards).isEqualTo(CheckResult.DONE_TODAY);
        verify(client).capture(anyString());
    }

    @Test
    void aStaleAttemptCannotRecordOverANewerClaimOfTheSameEvent() {
        // given
        // The takeover sends first and succeeds; the stale attempt runs afterwards and fails.
        when(client.capture(anyString()))
                .thenReturn(CaptureOutcome.accepted(200))
                .thenReturn(CaptureOutcome.transientFailure(Optional.of(503), Optional.empty(), "HTTP 503"));
        HeartbeatReporter stalled = reporterReady(TelemetryEnvironment.none(), deferred);
        HeartbeatReporter other = reporter(TelemetryEnvironment.none(), Runnable::run);
        stalled.check();
        Runnable staleAttempt = queued.pollFirst();

        // when
        // The first claim expires, another worker takes over and succeeds, then the stale attempt
        // finally completes with its old failure.
        clock.advance(HeartbeatReporter.CLAIM_LIFETIME.plusSeconds(1));
        CheckResult takeover = other.check();
        staleAttempt.run();
        TelemetryState state = store.read().stateOrInitial();

        // then
        assertThat(takeover).isEqualTo(CheckResult.DISPATCHED);
        assertThat(state.lastReportedDate()).as("the newer success stands").isEqualTo(LocalDate.of(2026, 9, 22));
        assertThat(state.retry())
                .as("the stale failure does not schedule a retry")
                .isNull();
    }

    @Test
    void permanentFailureDefersToTheNextUtcDayWithoutRetrying() {
        // given
        when(client.capture(anyString())).thenReturn(CaptureOutcome.permanentFailure(401, "project token rejected"));
        HeartbeatReporter reporter = readyReporter();

        // when
        CheckResult first = reporter.check();
        clock.advance(Duration.ofHours(2));
        CheckResult later = reporter.check();
        TelemetryState state = store.read().stateOrInitial();

        // then
        assertThat(first).isEqualTo(CheckResult.DISPATCHED);
        assertThat(later).isEqualTo(CheckResult.WAITING);
        assertThat(state.pendingReport()).isNull();
        assertThat(state.retry().notBefore()).isEqualTo(Instant.parse("2026-09-23T00:00:00Z"));
        verify(client).capture(anyString());
    }

    @Test
    void otherWorkersWaitWhileAClaimIsActiveAndTakeOverWhenItExpires() {
        // given
        when(client.capture(anyString())).thenReturn(CaptureOutcome.accepted(200));
        HeartbeatReporter slow = reporterReady(TelemetryEnvironment.none(), deferred);
        HeartbeatReporter other = reporter(TelemetryEnvironment.none(), Runnable::run);

        // when
        CheckResult claimed = slow.check();
        CheckResult blocked = other.check();
        clock.advance(HeartbeatReporter.CLAIM_LIFETIME.plusSeconds(1));
        CheckResult takenOver = other.check();
        queued.forEach(Runnable::run);
        TelemetryState state = store.read().stateOrInitial();

        // then
        assertThat(claimed).isEqualTo(CheckResult.DISPATCHED);
        assertThat(blocked).isEqualTo(CheckResult.WAITING);
        assertThat(takenOver).isEqualTo(CheckResult.DISPATCHED);
        verify(client).capture(anyString());
        assertThat(state.lastReportedDate()).isEqualTo(LocalDate.of(2026, 9, 22));
    }

    @Test
    void disableDuringAnInFlightRequestFencesTheLateCompletion() {
        // given
        when(client.capture(anyString())).thenReturn(CaptureOutcome.accepted(200));
        HeartbeatReporter reporter = reporterReady(TelemetryEnvironment.none(), deferred);
        reporter.check();

        // when
        store.update(state -> Update.write(state.withMode(TelemetryMode.DISABLED), null));
        queued.forEach(Runnable::run);
        TelemetryState state = store.read().stateOrInitial();

        // then
        verify(client, never()).capture(anyString());
        assertThat(state.mode()).isEqualTo(TelemetryMode.DISABLED);
        assertThat(state.lastReportedDate()).isNull();
        assertThat(state.pendingReport()).isNull();
    }

    @Test
    void preferenceChangesDuringCaptureKeepTheDailyDispatchFence() {
        // given
        when(client.capture(anyString())).thenAnswer(invocation -> {
            store.update(state -> Update.write(state.withMode(TelemetryMode.DISABLED), null));
            return CaptureOutcome.accepted(200);
        });
        HeartbeatReporter first = reporterReady(TelemetryEnvironment.none(), Runnable::run);

        // when
        first.check();
        store.update(state -> Update.write(state.withMode(TelemetryMode.ENABLED), null));
        HeartbeatReporter restarted = reporter(TelemetryEnvironment.none(), Runnable::run);
        CheckResult sameDay = restarted.check();
        clock.advance(Duration.ofDays(1));
        CheckResult nextDay = restarted.check();

        // then
        assertThat(sameDay).isEqualTo(CheckResult.DONE_TODAY);
        assertThat(nextDay).isEqualTo(CheckResult.DISPATCHED);
        verify(client, times(2)).capture(anyString());
        assertThat(store.read().stateOrInitial().pendingReport()).isNull();
    }

    @Test
    void aLateSuccessAfterANewerPreferenceCannotRewriteState() {
        // given
        var capturedBody = new AtomicReference<String>();
        // The gate holds the capture callbacks in FIFO order until the test releases them.
        var gate = new ArrayDeque<Runnable>();
        when(client.capture(anyString())).thenAnswer(invocation -> {
            capturedBody.set(invocation.getArgument(0));
            // The preference changes while the request is on the wire.
            store.update(state -> Update.write(state.withMode(TelemetryMode.DEBUG), null));
            return CaptureOutcome.accepted(200);
        });
        HeartbeatReporter reporter = reporterReady(TelemetryEnvironment.none(), gate::add);
        reporter.check();

        // when
        gate.forEach(Runnable::run);
        TelemetryState state = store.read().stateOrInitial();

        // then
        assertThat(capturedBody.get()).as("the request was already dispatched").isNotNull();
        assertThat(state.mode()).isEqualTo(TelemetryMode.DEBUG);
        assertThat(state.lastReportedDate())
                .as("a fenced completion records nothing")
                .isNull();
        assertThat(state.claim()).isNull();
    }

    @Test
    void debugWorkersPrintAPreviewImmediatelyAndOnlyOnMeaningfulChange() {
        // given
        HeartbeatReporter reporter = reporter(new TelemetryEnvironment(false, true, false), Runnable::run);

        // when
        CheckResult first = reporter.check();
        clock.advance(ONE_MINUTE);
        CheckResult unchanged = reporter.check();
        store.update(state -> Update.write(state.withCounters(0, 1), null));
        CheckResult changed = reporter.check();

        // then
        assertThat(List.of(first, unchanged, changed)).containsOnly(CheckResult.DEBUG);
        assertThat(output).hasSize(2);
        assertThat(output.getFirst()).contains("not sent").contains("\"board_creations_total\" : 0");
        assertThat(output.getLast()).contains("\"board_creations_total\" : 1");
        verify(client, never()).capture(anyString());
        assertThat(store.read().stateOrInitial().hasIdentity())
                .as("debug creates no identity")
                .isFalse();
    }

    @Test
    void debugWorkersPrintANewPreviewWhenTheReportingPeriodChanges() {
        // given
        var credential = new TelemetryCredential(UUID.randomUUID(), "k1", "0".repeat(64));
        TelemetryOwnership original = TelemetryOwnership.issued(credential);
        TelemetryState originalState = TelemetryState.initial()
                .withIdentity(credential.installationId(), LocalDate.of(2026, 9, 22))
                .withOwnership(original);
        store.update(ignored -> Update.write(originalState, null));
        HeartbeatReporter reporter = reporter(new TelemetryEnvironment(false, true, false), Runnable::run);
        reporter.check();

        // when
        TelemetryOwnership resumed = original.withErasure(new TelemetryOwnership.Erasure(
                        UUID.randomUUID(), clock.instant(), clock.instant(), TelemetryOwnership.Phase.COMPLETE))
                .resume();
        store.update(state -> Update.write(state.withOwnership(resumed), null));
        CheckResult changed = reporter.check();
        clock.advance(ONE_MINUTE);
        CheckResult unchanged = reporter.check();

        // then
        assertThat(List.of(changed, unchanged)).containsOnly(CheckResult.DEBUG);
        assertThat(output)
                .satisfiesExactly(
                        first -> assertThat(first).contains(original.analyticsId()),
                        second -> assertThat(second).contains(resumed.analyticsId()));
        verify(client, never()).capture(anyString());
    }

    @Test
    void logModePrintsTheExactRequestAndASafeOutcome() {
        // given
        when(client.capture(anyString())).thenReturn(CaptureOutcome.accepted(200));
        HeartbeatReporter reporter = reporterReady(new TelemetryEnvironment(false, false, true), Runnable::run);

        // when
        reporter.check();
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(client).capture(body.capture());

        // then
        assertThat(output)
                .anySatisfy(line -> assertThat(line)
                        .contains("telemetry request POST " + TelemetryFixture.LOOPBACK_ENDPOINT)
                        .contains("User-Agent")
                        .contains(body.getValue()));
        assertThat(output).anySatisfy(line -> assertThat(line).contains("telemetry response accepted status=200"));
    }

    @Test
    void environmentDisableAndMissingTokenAndDevelopmentRunsNeverRegister() throws IOException {
        // given
        Path developmentDir = Files.createDirectories(tempDir.resolve("dev"));
        HeartbeatReporter disabled = reporter(new TelemetryEnvironment(true, false, false), Runnable::run);
        var unconfigured = new HeartbeatReporter(
                TelemetryFixture.installation(
                        stateDir, TelemetryEnvironment.none(), TelemetryFixture.unconfiguredDistribution()),
                TelemetryFixture.snapshots(TelemetryFixture.installation(stateDir)),
                client,
                clock,
                Runnable::run,
                () -> 0,
                output::add);
        var development = new HeartbeatReporter(
                TelemetryFixture.installation(developmentDir),
                TelemetryFixture.snapshots(TelemetryFixture.installation(developmentDir)),
                client,
                clock,
                Runnable::run,
                () -> 0,
                output::add);

        // when
        List<CheckResult> results = List.of(disabled.check(), unconfigured.check(), development.check());

        // then
        assertThat(results)
                .containsExactly(CheckResult.DISABLED, CheckResult.NOT_CONFIGURED, CheckResult.NOT_INSTALLED);
        assertThat(store.read()).isInstanceOf(TelemetryStateStore.StateRead.Absent.class);
        assertThat(Files.exists(developmentDir.resolve(TelemetryStateStore.STATE_FILE)))
                .as("a development run writes no telemetry state")
                .isFalse();
        verify(client, never()).capture(anyString());
    }

    @Test
    void corruptStateSuppressesReportingWithoutRegeneratingIt() throws IOException {
        // given
        Files.writeString(store.stateFile(), "not json");
        HeartbeatReporter reporter = reporter(TelemetryEnvironment.none(), Runnable::run);

        // when
        CheckResult first = reporter.check();
        CheckResult second = reporter.check();

        // then
        assertThat(List.of(first, second)).containsOnly(CheckResult.UNREADABLE);
        assertThat(store.stateFile()).content(StandardCharsets.UTF_8).isEqualTo("not json");
        assertThat(output).singleElement().asString().contains("reporting is off");
        verify(client, never()).capture(anyString());
    }

    private HeartbeatReporter readyReporter() {
        return reporterReady(TelemetryEnvironment.none(), Runnable::run);
    }

    /// A reporter whose grace period already elapsed, so the next check is due immediately.
    private HeartbeatReporter reporterReady(TelemetryEnvironment environment, Executor executor) {
        HeartbeatReporter reporter = reporter(environment, executor);
        reporter.check();
        output.clear();
        clock.advance(TelemetryNotice.FIRST_REPORT_GRACE);
        return reporter;
    }

    private HeartbeatReporter reporter(TelemetryEnvironment environment, Executor executor) {
        TelemetryInstallation installation = TelemetryFixture.installation(stateDir, environment);
        return new HeartbeatReporter(
                installation, TelemetryFixture.snapshots(installation), client, clock, executor, () -> 0, output::add);
    }

    private static JsonNode parse(String body) {
        try {
            return JSON.readTree(body);
        } catch (JacksonException exception) {
            throw new IllegalStateException("captured body is not JSON: " + body, exception);
        }
    }
}
