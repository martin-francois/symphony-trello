package ch.fmartin.symphony.trello.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatObject;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.fmartin.symphony.trello.TestCards;
import ch.fmartin.symphony.trello.config.ConfigResolver;
import ch.fmartin.symphony.trello.config.EffectiveConfig;
import ch.fmartin.symphony.trello.testsupport.FakeAppServerScripts;
import ch.fmartin.symphony.trello.tracker.TrelloClient;
import ch.fmartin.symphony.trello.workflow.WorkflowDefinition;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

final class CodexAppServerClientTest {
    private static final int TEST_PROTOCOL_TIMEOUT_MILLIS = 5_000;
    private static final int TEST_EXTENDED_TURN_TIMEOUT_MILLIS = 10_000;

    private final ObjectMapper json = new JsonMapper();

    @TempDir
    Path tempDir;

    @Test
    void launchesCodexWithGitDiscoveryLimitedToWorkspacesRoot() throws Exception {
        // given
        Path ceilingOutput = tempDir.resolve("ceiling.txt");
        Path appServer = writeExecutableScript(
                "ceiling-app-server.sh",
                noOpTurnScript(
                        "printf '%s' \"$GIT_CEILING_DIRECTORIES\" > " + FakeAppServerScripts.shellPath(ceilingOutput)));
        EffectiveConfig config = config(appServer);
        Path workspace = config.workspace().root().resolve("TRELLO-ceiling");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-ceiling", "Ready for Codex"),
                workspace,
                "Do a no-op turn.",
                "worker-ceiling",
                event -> {});

        // then
        assertThat(result).isEqualTo(AgentRunResult.ok());
        assertThat(ceilingOutput)
                .content(StandardCharsets.UTF_8)
                .isEqualTo(
                        config.workspace().root().toAbsolutePath().normalize().toString());
    }

    @Test
    void launchesCodexInANonLoginShellSoProfileFilesCannotReinjectRemovedCredentials() throws Exception {
        // given
        Path shellOutput = tempDir.resolve("shell.txt");
        Path appServer = writeExecutableScript("shell-app-server.sh", noOpTurnScript(""));
        // The probe runs in the shell Symphony launches; the script's own shebang shell would not
        // reveal how that parent was started.
        EffectiveConfig config = config(Map.of(
                "command",
                "if shopt -q login_shell; then printf login; else printf non-login; fi > "
                        + FakeAppServerScripts.shellPath(shellOutput) + "; exec "
                        + FakeAppServerScripts.command(appServer),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS));
        Path workspace = config.workspace().root().resolve("TRELLO-shell");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-shell", "Ready for Codex"),
                workspace,
                "Do a no-op turn.",
                "worker-shell",
                event -> {});

        // then
        assertThat(result).isEqualTo(AgentRunResult.ok());
        assertThat(shellOutput).content(StandardCharsets.UTF_8).isEqualTo("non-login");
    }

    @CsvSource({"workspace-write, 5000, 60000", "workspace-write, 90000, 90000", "danger-full-access, 5000, 5000"})
    @ParameterizedTest
    void sandboxedThreadStartHasTimeForTheFileChecksOfCodex(String sandbox, int readTimeout, int expected) {
        // given
        EffectiveConfig config = config(Map.of("thread_sandbox", sandbox, "read_timeout_ms", readTimeout));

        // when
        Duration timeout = CodexAppServerClient.threadStartTimeout(config.codex());

        // then
        assertThat(timeout).isEqualTo(Duration.ofMillis(expected));
    }

    /// A fake app server that runs one probe command, then completes a single turn.
    private static String noOpTurnScript(String probe) {
        return """
                #!/usr/bin/env bash
                __PROBE__
                while IFS= read -r line; do
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo '{"id":1,"result":{"userAgent":"no-op-test"}}' ;;
                    *\\"method\\":\\"thread/start\\"*) echo '{"id":2,"result":{"thread":{"id":"thread-no-op"}}}' ;;
                    *\\"method\\":\\"turn/start\\"*)
                      echo '{"id":3,"result":{"turn":{"id":"turn-no-op"}}}'
                      echo '{"method":"turn/completed","params":{"threadId":"thread-no-op","turn":{"id":"turn-no-op","error":null}}}'
                      ;;
                  esac
                done
                """.replace("__PROBE__", probe);
    }

    @CsvSource({"stdout, ''", "stderr, '>&2'"})
    @ParameterizedTest(name = "updates on {0}")
    void keepsATurnRunningPastTheTurnTimeoutWhileTheAppServerKeepsStreaming(String stream, String redirect)
            throws Exception {
        // given
        int silenceLimitMillis = 2_500;
        Path appServer =
                writeExecutableScript("streaming-app-server-" + stream + ".sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo '{"id":1,"result":{"userAgent":"streaming-test"}}' ;;
                    *\\"method\\":\\"thread/start\\"*) echo '{"id":2,"result":{"thread":{"id":"thread-streaming"}}}' ;;
                    *\\"method\\":\\"turn/start\\"*)
                      echo '{"id":3,"result":{"turn":{"id":"turn-streaming"}}}'
                      # Eight updates half a second apart: four seconds in total, longer than the
                      # turn timeout, with every gap far shorter than it.
                      for _ in 1 2 3 4 5 6 7 8; do
                        sleep 0.5
                        echo '{"method":"item/agentMessage/delta","params":{"threadId":"thread-streaming","turnId":"turn-streaming","delta":"."}}' __REDIRECT__
                      done
                      echo '{"method":"turn/completed","params":{"threadId":"thread-streaming","turn":{"id":"turn-streaming","error":null}}}'
                      ;;
                  esac
                done
                """.replace("__REDIRECT__", redirect));
        EffectiveConfig config = config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                silenceLimitMillis));
        Path workspace = config.workspace().root().resolve("TRELLO-streaming");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-streaming", "Ready for Codex"),
                workspace,
                "Stream updates for longer than the turn timeout.",
                "worker-streaming",
                event -> {});

        // then
        assertThat(result).isEqualTo(AgentRunResult.ok());
    }

    @Test
    void failsATurnWithTurnTimeoutAfterTheAppServerStaysSilent() throws Exception {
        // given
        int silenceLimitMillis = 300;
        Path appServer = writeExecutableScript("silent-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo '{"id":1,"result":{"userAgent":"silent-test"}}' ;;
                    *\\"method\\":\\"thread/start\\"*) echo '{"id":2,"result":{"thread":{"id":"thread-silent"}}}' ;;
                    *\\"method\\":\\"turn/start\\"*) echo '{"id":3,"result":{"turn":{"id":"turn-silent"}}}' ;;
                  esac
                done
                """);
        EffectiveConfig config = config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                silenceLimitMillis));
        Path workspace = config.workspace().root().resolve("TRELLO-silent");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-silent", "Ready for Codex"),
                workspace,
                "Stay silent after the turn starts.",
                "worker-silent",
                event -> {});

        // then
        assertThat(result)
                .isEqualTo(AgentRunResult.fail("turn_timeout: no app-server output for " + silenceLimitMillis + " ms"));
    }

    @Test
    void failsATurnWithTheRequestAndTheLimitWhenTheAppServerDoesNotAnswer() throws Exception {
        // given
        int readTimeoutMillis = 300;
        Path appServer = writeExecutableScript("unanswering-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  :
                done
                """);
        EffectiveConfig config = config(
                Map.of("command", FakeAppServerScripts.command(appServer), "read_timeout_ms", readTimeoutMillis));
        Path workspace = config.workspace().root().resolve("TRELLO-unanswered");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-unanswered", "Ready for Codex"),
                workspace,
                "Wait for an answer to initialize.",
                "worker-unanswered",
                event -> {});

        // then
        assertThat(result)
                .isEqualTo(AgentRunResult.fail(
                        "response_timeout: no answer to initialize within " + readTimeoutMillis + " ms"));
    }

    @Test
    void handlesTurnCompletedArrivingBeforeAwaiterIsRegistered() throws Exception {
        // given
        Path appServer = writeExecutableScript("fast-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo '{"id":1,"result":{"userAgent":"fast-test"}}' ;;
                    *\\"method\\":\\"thread/start\\"*) echo '{"id":2,"result":{"thread":{"id":"thread-fast"}}}' ;;
                    *\\"method\\":\\"turn/start\\"*)
                      echo '{"id":3,"result":{"turn":{"id":"turn-fast"}}}'
                      echo '{"method":"turn/completed","params":{"threadId":"thread-fast","turn":{"id":"turn-fast","error":null}}}'
                      ;;
                  esac
                done
                """);
        EffectiveConfig config = config(appServer);
        Path workspace = config.workspace().root().resolve("TRELLO-fast");
        Files.createDirectories(workspace);
        Instant eventTime = Instant.parse("2026-05-11T12:34:56Z");
        var client = new CodexAppServerClient(
                json,
                new TrelloHandoffToolHandler(json, new TrelloClient(json)),
                Clock.fixed(eventTime, ZoneOffset.UTC));
        List<AgentEvent> events = new ArrayList<>();

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-fast", "Ready for Codex"),
                workspace,
                "Do a fast no-op turn.",
                "worker-fast",
                events::add);

        // then
        assertThat(result).isEqualTo(AgentRunResult.ok());
        assertThat(events).allSatisfy(event -> assertThat(event.timestamp()).isEqualTo(eventTime));
    }

    @Test
    void keepsQueuedTurnCompletionWhenAppServerExitsBeforeAwaiterIsRegistered() throws Exception {
        // given
        Path appServer = writeExecutableScript("completed-then-exit-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  [[ "$line" =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"userAgent\\":\\"completed-exit-test\\"}}" ;;
                    *\\"method\\":\\"thread/start\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"thread\\":{\\"id\\":\\"thread-completed-exit\\"}}}" ;;
                    *\\"method\\":\\"turn/start\\"*)
                      echo "{\\"id\\":$id,\\"result\\":{\\"turn\\":{\\"id\\":\\"turn-completed-exit\\"}}}"
                      echo "{\\"method\\":\\"turn/completed\\",\\"params\\":{\\"threadId\\":\\"thread-completed-exit\\",\\"turn\\":{\\"id\\":\\"turn-completed-exit\\",\\"error\\":null}}}"
                      exit 0
                      ;;
                  esac
                done
                """);
        EffectiveConfig config = config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                TEST_EXTENDED_TURN_TIMEOUT_MILLIS));
        Path workspace = config.workspace().root().resolve("TRELLO-completed-exit");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-completed-exit", "Ready for Codex"),
                workspace,
                "Do a completed exit no-op turn.",
                "worker-completed-exit",
                event -> {});

        // then
        assertThat(result).isEqualTo(AgentRunResult.ok());
    }

    @Test
    void preservesAppServerErrorResponseMessage() throws Exception {
        // given
        Path appServer = writeExecutableScript("error-response-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  [[ "$line" =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*)
                      echo "{\\"id\\":$id,\\"error\\":{\\"code\\":-32000,\\"message\\":\\"bad initialize\\"}}"
                      exit 0
                      ;;
                  esac
                done
                """);
        EffectiveConfig config = config(appServer);
        Path workspace = config.workspace().root().resolve("TRELLO-error-response");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-error-response", "Ready for Codex"),
                workspace,
                "Do an error-response turn.",
                "worker-error-response",
                event -> {});

        // then
        assertThat(result)
                .isEqualTo(
                        AgentRunResult.fail("codex_protocol_error: {\"code\":-32000,\"message\":\"bad initialize\"}"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sendsProtectedProfileWithWritableRootsAndNetworkPolicy(boolean networkAccess) throws Exception {
        // given
        Path capture = tempDir.resolve("turn-start.jsonl");
        Path appServer = writeExecutableScript("capturing-app-server.sh", """
                #!/usr/bin/env bash
                capture="$1"
                while IFS= read -r line; do
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*)
                      printf '%s\\n' "$line" > "$capture"
                      echo '{"id":1,"result":{"userAgent":"capture-test"}}' ;;
                    *\\"method\\":\\"thread/start\\"*)
                      printf '%s\\n' "$line" >> "$capture"
                      echo '{"id":2,"result":{"thread":{"id":"thread-capture"}}}' ;;
                    *\\"method\\":\\"turn/start\\"*)
                      printf '%s\\n' "$line" >> "$capture"
                      echo '{"id":3,"result":{"turn":{"id":"turn-capture"}}}'
                      echo '{"method":"turn/completed","params":{"threadId":"thread-capture","turn":{"id":"turn-capture","error":null}}}'
                      ;;
                  esac
                done
                """);
        Path extraRoot = tempDir.resolve("allowed-project");
        EffectiveConfig config = config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer, capture),
                "turn_sandbox_policy",
                Map.of("type", "workspaceWrite", "networkAccess", networkAccess),
                "additional_writable_roots",
                List.of(extraRoot.toString()),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS));
        Path workspace = config.workspace().root().resolve("TRELLO-capture");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-capture", "Ready for Codex"),
                workspace,
                "Do a capture no-op turn.",
                "worker-capture",
                event -> {});

        // then
        assertThat(result).isEqualTo(AgentRunResult.ok());
        List<JsonNode> requests = capturedRequests(capture);
        assertThat(requests).hasSize(3);
        assertThat(requests.getFirst()
                        .at("/params/capabilities/experimentalApi")
                        .asBoolean())
                .as("named permission profiles require experimental API capability without Trello tools")
                .isTrue();
        JsonNode thread = requests.get(1).path("params");
        String profileId = thread.path("permissions").asString();
        JsonNode profile = thread.path("config").path("permissions").path(profileId);
        assertThat(profile.path("extends").asString()).isEqualTo(":workspace");
        assertThat(profile.path("workspace_roots").path(extraRoot.toString()).asBoolean())
                .as("additional writable root is in the protected profile")
                .isTrue();
        assertThat(profile.path("network").path("enabled").asBoolean()).isEqualTo(networkAccess);
        assertThat(profile.path("filesystem")
                        .path(config.workflowPath().toString())
                        .asString())
                .isEqualTo("deny");
        assertThat(thread.has("sandbox"))
                .as("thread omits legacy sandbox overrides")
                .isFalse();
        JsonNode turn = requests.getLast().path("params");
        assertThat(turn.path("permissions").asString()).isEqualTo(profileId);
        assertThat(turn.has("sandboxPolicy"))
                .as("turn omits legacy sandbox overrides")
                .isFalse();
    }

    @Test
    void sendsConfiguredModelAndReasoningEffortToCodexAppServer() throws Exception {
        // given
        Path capture = tempDir.resolve("model-requests.jsonl");
        Path appServer = writeExecutableScript("model-capturing-app-server.sh", """
                #!/usr/bin/env bash
                capture="$1"
                : > "$capture"
                while IFS= read -r line; do
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo '{"id":1,"result":{"userAgent":"model-test"}}' ;;
                    *\\"method\\":\\"thread/start\\"*)
                      printf '%s\\n' "$line" >> "$capture"
                      echo '{"id":2,"result":{"thread":{"id":"thread-model"}}}'
                      ;;
                    *\\"method\\":\\"turn/start\\"*)
                      printf '%s\\n' "$line" >> "$capture"
                      echo '{"id":3,"result":{"turn":{"id":"turn-model"}}}'
                      echo '{"method":"turn/completed","params":{"threadId":"thread-model","turn":{"id":"turn-model","error":null}}}'
                      ;;
                  esac
                done
                """);
        EffectiveConfig config = config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer, capture),
                "model",
                "gpt-5.5",
                "reasoning_effort",
                "xhigh",
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS));
        Path workspace = config.workspace().root().resolve("TRELLO-model");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-model", "Ready for Codex"),
                workspace,
                "Do a model capture no-op turn.",
                "worker-model",
                event -> {});

        // then
        assertThat(result).isEqualTo(AgentRunResult.ok());
        List<JsonNode> requests = capturedRequests(capture);
        assertThat(requests)
                .extracting(request -> request.path("method").asString())
                .containsExactly("thread/start", "turn/start");
        assertThat(requests.getFirst().path("params").path("model").asString()).isEqualTo("gpt-5.5");
        assertThat(requests.get(1).path("params").path("model").asString()).isEqualTo("gpt-5.5");
        assertThat(requests.get(1).path("params").path("effort").asString()).isEqualTo("xhigh");
    }

    @Test
    void omitsModelAndReasoningEffortWhenWorkflowDoesNotConfigureThem() throws Exception {
        // given
        Path capture = tempDir.resolve("default-model-requests.jsonl");
        Path appServer = writeExecutableScript("default-model-capturing-app-server.sh", """
                #!/usr/bin/env bash
                capture="$1"
                : > "$capture"
                while IFS= read -r line; do
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo '{"id":1,"result":{"userAgent":"default-model-test"}}' ;;
                    *\\"method\\":\\"thread/start\\"*)
                      printf '%s\\n' "$line" >> "$capture"
                      echo '{"id":2,"result":{"thread":{"id":"thread-default-model"}}}'
                      ;;
                    *\\"method\\":\\"turn/start\\"*)
                      printf '%s\\n' "$line" >> "$capture"
                      echo '{"id":3,"result":{"turn":{"id":"turn-default-model"}}}'
                      echo '{"method":"turn/completed","params":{"threadId":"thread-default-model","turn":{"id":"turn-default-model","error":null}}}'
                      ;;
                  esac
                done
                """);
        EffectiveConfig config = config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer, capture),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS));
        Path workspace = config.workspace().root().resolve("TRELLO-default-model");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-default-model", "Ready for Codex"),
                workspace,
                "Do a default model capture no-op turn.",
                "worker-default-model",
                event -> {});

        // then
        assertThat(result).isEqualTo(AgentRunResult.ok());
        List<JsonNode> requests = capturedRequests(capture);
        assertThat(requests)
                .extracting(request -> request.path("method").asString())
                .containsExactly("thread/start", "turn/start");
        assertThat(requests)
                .satisfiesExactly(
                        request -> assertThat(request.path("params"))
                                .as("thread/start params")
                                .isInstanceOfSatisfying(
                                        ObjectNode.class,
                                        params -> assertThat(params.path("model"))
                                                .as("thread/start omitted model")
                                                .isEqualTo(json.missingNode())),
                        request -> assertThat(request.path("params"))
                                .as("turn/start params")
                                .isInstanceOfSatisfying(
                                        ObjectNode.class,
                                        params -> assertThatObject(params)
                                                .as("turn/start omitted [model, effort]")
                                                .extracting(node -> node.path("model"), node -> node.path("effort"))
                                                .containsExactly(json.missingNode(), json.missingNode())));
    }

    @Test
    void continuesMultipleTurnsOnOneThreadWhenControllerRequestsIt() throws Exception {
        // given
        Path capture = tempDir.resolve("turns.jsonl");
        Path appServer = writeExecutableScript("multi-turn-app-server.sh", """
                #!/usr/bin/env bash
                capture="$1"
                turn_count=0
                while IFS= read -r line; do
                  [[ "$line" =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"userAgent\\":\\"multi-turn-test\\"}}" ;;
                    *\\"method\\":\\"thread/start\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"thread\\":{\\"id\\":\\"thread-shared\\"}}}" ;;
                    *\\"method\\":\\"turn/start\\"*)
                      turn_count=$((turn_count + 1))
                      printf '%s\\n' "$line" >> "$capture"
                      echo "{\\"id\\":$id,\\"result\\":{\\"turn\\":{\\"id\\":\\"turn-$turn_count\\"}}}"
                      echo "{\\"method\\":\\"turn/completed\\",\\"params\\":{\\"threadId\\":\\"thread-shared\\",\\"turn\\":{\\"id\\":\\"turn-$turn_count\\",\\"error\\":null}}}"
                      ;;
                  esac
                done
                """);
        EffectiveConfig config = config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer, capture),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS));
        Path workspace = config.workspace().root().resolve("TRELLO-multi-turn");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runSession(
                config,
                TestCards.card("card-1", "TRELLO-multi-turn", "Ready for Codex"),
                workspace,
                "first turn",
                "worker-multi-turn",
                event -> {},
                completedTurns -> completedTurns == 1
                        ? CodexAppServerClient.TurnDecision.continueWith("second turn")
                        : CodexAppServerClient.TurnDecision.stop());

        // then
        assertThat(result).isEqualTo(AgentRunResult.ok());
        List<JsonNode> turns = Files.readAllLines(capture).stream()
                .map(line -> {
                    try {
                        return json.readTree(line);
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                })
                .toList();
        assertThat(turns).hasSize(2);
        assertThat(turns)
                .extracting(turn -> turn.path("params").path("threadId").asString())
                .containsExactly("thread-shared", "thread-shared");
        assertThat(turns)
                .extracting(turn -> turn.at("/params/input/0/text").asString())
                .containsExactly("first turn", "second turn");
    }

    @Test
    void failsPromptlyWhenAppServerExitsBeforeTurnCompletion() throws Exception {
        // given
        Path appServer = writeExecutableScript("exiting-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  [[ "$line" =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"userAgent\\":\\"exit-test\\"}}" ;;
                    *\\"method\\":\\"thread/start\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"thread\\":{\\"id\\":\\"thread-exit\\"}}}" ;;
                    *\\"method\\":\\"turn/start\\"*)
                      echo "{\\"id\\":$id,\\"result\\":{\\"turn\\":{\\"id\\":\\"turn-exit\\"}}}"
                      exit 0
                      ;;
                  esac
                done
                """);
        EffectiveConfig config = config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                TEST_EXTENDED_TURN_TIMEOUT_MILLIS));
        Path workspace = config.workspace().root().resolve("TRELLO-exit");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-exit", "Ready for Codex"),
                workspace,
                "Do an exit no-op turn.",
                "worker-exit",
                event -> {});

        // then
        assertThat(result)
                .isEqualTo(AgentRunResult.fail(
                        "process_exit: codex app-server stdout closed before active turn completed"));
    }

    @Test
    void failsPromptlyWhenAppServerExitsBeforeRequestResponse() throws Exception {
        // given
        Path appServer = writeExecutableScript("exiting-before-request-response-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  [[ "$line" =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"userAgent\\":\\"exit-before-response-test\\"}}" ;;
                    *\\"method\\":\\"thread/start\\"*) exit 0 ;;
                  esac
                done
                """);
        EffectiveConfig config = config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                TEST_EXTENDED_TURN_TIMEOUT_MILLIS));
        Path workspace = config.workspace().root().resolve("TRELLO-exit-request");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-exit-request", "Ready for Codex"),
                workspace,
                "Do an exit before response turn.",
                "worker-exit-request",
                event -> {});

        // then
        assertThat(result)
                .isEqualTo(AgentRunResult.fail(
                        "process_exit: codex app-server stdout closed before active turn completed"));
    }

    @Test
    void failsTurnWhenAppServerEmitsTurnFailureNotification() throws Exception {
        // given
        Path appServer = writeExecutableScript("failed-turn-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  [[ "$line" =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"userAgent\\":\\"failed-turn-test\\"}}" ;;
                    *\\"method\\":\\"thread/start\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"thread\\":{\\"id\\":\\"thread-failed\\"}}}" ;;
                    *\\"method\\":\\"turn/start\\"*)
                      echo "{\\"id\\":$id,\\"result\\":{\\"turn\\":{\\"id\\":\\"turn-failed\\"}}}"
                      echo "{\\"method\\":\\"turn/failed\\",\\"params\\":{\\"threadId\\":\\"thread-failed\\",\\"turn\\":{\\"id\\":\\"turn-failed\\"},\\"message\\":\\"tool failed\\"}}"
                      ;;
                  esac
                done
                """);
        EffectiveConfig config = config(appServer);
        Path workspace = config.workspace().root().resolve("TRELLO-failed");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-failed", "Ready for Codex"),
                workspace,
                "Do a failed turn.",
                "worker-failed",
                event -> {});

        // then
        assertThat(result).isEqualTo(AgentRunResult.fail("turn_failed: tool failed"));
    }

    @Test
    void preservesGenericTurnFailureFormattingForNestedBadRequest() throws Exception {
        // given
        Path appServer = writeExecutableScript("nested-bad-request-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo '{"id":1,"result":{"userAgent":"bad-request-test"}}' ;;
                    *\\"method\\":\\"thread/start\\"*) echo '{"id":2,"result":{"thread":{"id":"thread-bad-request"}}}' ;;
                    *\\"method\\":\\"turn/start\\"*)
                      echo '{"id":3,"result":{"turn":{"id":"turn-bad-request"}}}'
                      echo '{"method":"turn/failed","params":{"threadId":"thread-bad-request","turn":{"id":"turn-bad-request","error":{"message":"unknown model","codexErrorInfo":"badRequest"}}}}'
                      ;;
                  esac
                done
                """);

        // when
        AgentRunResult result = runFailureTurn(
                appServer, Clock.fixed(Instant.parse("2026-07-10T12:00:00Z"), ZoneOffset.UTC), "nested-bad-request");

        // then
        assertThat(result)
                .isEqualTo(
                        AgentRunResult.fail(
                                "turn_failed: {\"threadId\":\"thread-bad-request\",\"turn\":{\"id\":\"turn-bad-request\",\"error\":{\"message\":\"unknown model\",\"codexErrorInfo\":\"badRequest\"}}}"));
    }

    @Test
    void failsTurnWhenAppServerEmitsTerminalErrorNotification() throws Exception {
        // given
        Path appServer = writeExecutableScript("terminal-error-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  [[ "$line" =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"userAgent\\":\\"terminal-error-test\\"}}" ;;
                    *\\"method\\":\\"thread/start\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"thread\\":{\\"id\\":\\"thread-error\\"}}}" ;;
                    *\\"method\\":\\"turn/start\\"*)
                      echo "{\\"id\\":$id,\\"result\\":{\\"turn\\":{\\"id\\":\\"turn-error\\"}}}"
                      echo "{\\"method\\":\\"error\\",\\"params\\":{\\"threadId\\":\\"thread-error\\",\\"turnId\\":\\"turn-error\\",\\"willRetry\\":false,\\"error\\":{\\"message\\":\\"model request failed\\",\\"codexErrorInfo\\":\\"badRequest\\"}}}"
                      ;;
                  esac
                done
                """);
        EffectiveConfig config = config(appServer);
        Path workspace = config.workspace().root().resolve("TRELLO-error");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-error", "Ready for Codex"),
                workspace,
                "Do a terminal error turn.",
                "worker-error",
                event -> {});

        // then
        assertThat(result).isEqualTo(AgentRunResult.fail("turn_failed: model request failed"));
    }

    @Test
    void classifiesCompletedUsageLimitAndUsesLatestExhaustedWindowResetWithoutLeakingDetails() throws Exception {
        // given
        Instant now = Instant.parse("2026-07-10T12:00:00Z");
        Instant primaryReset = now.plusSeconds(60);
        Instant secondaryReset = now.plusSeconds(120);
        Path appServer = writeUsageFixtureScript("completed-usage-limit-app-server.sh", """
                echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":{"usedPercent":100,"resetsAt":__PRIMARY_RESET__},"secondary":{"usedPercent":101,"resetsAt":__SECONDARY_RESET__}}}}'
                echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","items":[],"status":"failed","error":{"message":"Usage is unavailable.","additionalDetails":"private account payload","codexErrorInfo":"usageLimitExceeded"}}}}'
                """.replace(
                        "__PRIMARY_RESET__", Long.toString(primaryReset.getEpochSecond()))
                .replace("__SECONDARY_RESET__", Long.toString(secondaryReset.getEpochSecond())));

        // when
        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        AgentRunResult result =
                runFailureTurn(appServer, Clock.fixed(now, ZoneOffset.UTC), "completed-usage", events::add);

        // then
        assertThat(result.failureCategory()).isEqualTo(AgentRunResult.FailureCategory.CODEX_USAGE_LIMIT);
        assertThat(result.reason()).isEqualTo("turn_failed: Usage is unavailable.");
        assertThat(result.reason()).doesNotContain("private account payload", "additionalDetails", "rateLimits");
        assertThat(result.retryNotBefore()).hasValue(secondaryReset);
        assertThat(events.stream()
                        .filter(event -> event.event().equals("turn/completed"))
                        .map(AgentEvent::message))
                .containsExactly("Usage is unavailable.")
                .allSatisfy(message -> assertThat(message)
                        .doesNotContain("private account payload", "additionalDetails", "codexErrorInfo"));
    }

    @Test
    void rejectedRateLimitEventCannotSupplyAUsageRetryDeadline() throws Exception {
        // given
        Instant now = Instant.parse("2026-07-10T12:00:00Z");
        Instant rejectedReset = now.plusSeconds(120);
        Path appServer = writeUsageFixtureScript("rejected-rate-limit-app-server.sh", """
                echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":{"usedPercent":100,"resetsAt":__RESET__}}}}'
                echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","status":"failed","error":{"message":"Usage is unavailable.","codexErrorInfo":"usageLimitExceeded"}}}}'
                """.replace(
                        "__RESET__", Long.toString(rejectedReset.getEpochSecond())));
        List<AgentEvent> acceptedEvents = new CopyOnWriteArrayList<>();
        AgentEventListener listener = new AgentEventListener() {
            @Override
            public void onEvent(AgentEvent event) {
                acceptedEvents.add(event);
            }

            @Override
            public boolean onEventAndReportAccepted(AgentEvent event) {
                if (event.event().equals("account/rateLimits/updated")) {
                    return false;
                }
                onEvent(event);
                return true;
            }
        };

        // when
        AgentRunResult result =
                runFailureTurn(appServer, Clock.fixed(now, ZoneOffset.UTC), "rejected-rate-limit", listener);

        // then
        assertThat(result.failureCategory()).isEqualTo(AgentRunResult.FailureCategory.CODEX_USAGE_LIMIT);
        assertThat(result.retryNotBefore()).isEmpty();
        assertThat(acceptedEvents).noneMatch(event -> event.event().equals("account/rateLimits/updated"));
    }

    @Test
    void preservesSchemaValidFarFutureUsageResetThatExceedsMillisecondDurationRange() throws Exception {
        // given
        Instant now = Instant.parse("2026-07-10T12:00:00Z");
        Instant farFutureReset = Instant.ofEpochSecond(Instant.MAX.getEpochSecond() - 1);
        Path appServer = writeUsageFixtureScript("far-future-usage-limit-app-server.sh", """
                echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":{"usedPercent":100,"resetsAt":__RESET__},"secondary":null}}}'
                echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","items":[],"status":"failed","error":{"message":"Usage is unavailable.","codexErrorInfo":"usageLimitExceeded"}}}}'
                """.replace(
                        "__RESET__", Long.toString(farFutureReset.getEpochSecond())));

        // when
        AgentRunResult result = runFailureTurn(appServer, Clock.fixed(now, ZoneOffset.UTC), "far-future-usage");

        // then
        assertThat(result.failureCategory()).isEqualTo(AgentRunResult.FailureCategory.CODEX_USAGE_LIMIT);
        assertThat(result.retryNotBefore()).hasValue(farFutureReset);
    }

    @Test
    void mergesSparseRollingRateLimitWindowsWithoutClearingUnavailableValues() throws Exception {
        // given
        Instant now = Instant.parse("2026-07-10T12:00:00Z");
        Instant laterPrimaryReset = now.plusSeconds(120);
        Instant earlierSecondaryReset = now.plusSeconds(60);
        List<JsonNode> publishedRateLimits = new ArrayList<>();
        Path appServer = writeUsageFixtureScript("sparse-rate-limit-updates-app-server.sh", """
                echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":{"usedPercent":100,"resetsAt":__PRIMARY_RESET__}}}}'
                echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":null,"secondary":{"usedPercent":100,"resetsAt":__SECONDARY_RESET__}}}}'
                echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":{"usedPercent":100,"resetsAt":null}}}}'
                echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","items":[],"status":"failed","error":{"message":"Usage is unavailable.","codexErrorInfo":"usageLimitExceeded"}}}}'
                """.replace(
                        "__PRIMARY_RESET__", Long.toString(laterPrimaryReset.getEpochSecond()))
                .replace("__SECONDARY_RESET__", Long.toString(earlierSecondaryReset.getEpochSecond())));

        // when
        AgentRunResult result =
                runFailureTurn(appServer, Clock.fixed(now, ZoneOffset.UTC), "sparse-rate-limits", event -> {
                    if ("account/rateLimits/updated".equals(event.event())) {
                        publishedRateLimits.add(event.payload());
                    }
                });

        // then
        assertThat(result.failureCategory()).isEqualTo(AgentRunResult.FailureCategory.CODEX_USAGE_LIMIT);
        assertThat(result.retryNotBefore()).hasValue(laterPrimaryReset);
        assertThat(publishedRateLimits).hasSize(3);
        assertThat(publishedRateLimits.get(1).path("primary").path("resetsAt").asLong())
                .isEqualTo(laterPrimaryReset.getEpochSecond());
        assertThat(publishedRateLimits.get(2).path("secondary").path("resetsAt").asLong())
                .isEqualTo(earlierSecondaryReset.getEpochSecond());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"rateLimits\":null", "", "\"rateLimits\":\"malformed\"", "\"rateLimits\":[]"})
    void malformedRateLimitUpdatesRetainCanonicalSnapshot(String malformedRateLimits) throws Exception {
        // given
        Instant now = Instant.parse("2026-07-10T12:00:00Z");
        Instant reset = now.plusSeconds(120);
        String notifications = """
                echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":{"usedPercent":100,"resetsAt":__RESET__},"planType":"team"}}}'
                echo '{"method":"account/rateLimits/updated","params":{__MALFORMED_RATE_LIMITS__}}'
                """.replace("__RESET__", Long.toString(reset.getEpochSecond()))
                .replace("__MALFORMED_RATE_LIMITS__", malformedRateLimits);
        Path appServer = writeRateLimitNotificationScript(
                "malformed-after-valid-" + Integer.toUnsignedString(malformedRateLimits.hashCode()) + ".sh",
                notifications);
        List<JsonNode> publishedRateLimits = new ArrayList<>();

        // when
        AgentRunResult result = runFailureTurn(
                appServer,
                Clock.fixed(now, ZoneOffset.UTC),
                "malformed-after-valid-" + Integer.toUnsignedString(malformedRateLimits.hashCode()),
                event -> {
                    if ("account/rateLimits/updated".equals(event.event())) {
                        publishedRateLimits.add(event.payload());
                    }
                });

        // then
        assertThat(result).isEqualTo(AgentRunResult.ok());
        assertThat(publishedRateLimits).hasSize(2);
        JsonNode canonical = publishedRateLimits.getFirst();
        assertThat(canonical.path("primary").path("resetsAt").asLong()).isEqualTo(reset.getEpochSecond());
        assertThat(canonical.path("planType").asString()).isEqualTo("team");
        assertThat(publishedRateLimits.get(1)).isEqualTo(canonical);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"rateLimits\":null", "", "\"rateLimits\":\"malformed\"", "\"rateLimits\":[]"})
    void malformedFirstRateLimitUpdatePublishesAbsentCanonicalState(String malformedRateLimits) throws Exception {
        // given
        Instant now = Instant.parse("2026-07-10T12:00:00Z");
        String notifications = """
                echo '{"method":"account/rateLimits/updated","params":{__MALFORMED_RATE_LIMITS__}}'
                """.replace("__MALFORMED_RATE_LIMITS__", malformedRateLimits);
        Path appServer = writeRateLimitNotificationScript(
                "malformed-first-" + Integer.toUnsignedString(malformedRateLimits.hashCode()) + ".sh", notifications);
        List<JsonNode> publishedRateLimits = new ArrayList<>();

        // when
        AgentRunResult result = runFailureTurn(
                appServer,
                Clock.fixed(now, ZoneOffset.UTC),
                "malformed-first-" + Integer.toUnsignedString(malformedRateLimits.hashCode()),
                event -> {
                    if ("account/rateLimits/updated".equals(event.event())) {
                        publishedRateLimits.add(event.payload());
                    }
                });

        // then
        assertThat(result).isEqualTo(AgentRunResult.ok());
        assertThat(publishedRateLimits).containsExactly(json.nullNode());
    }

    @Test
    void sharesSparseRateLimitsAndMetadataAcrossSequentialAppServerSessions() throws Exception {
        // given
        Instant now = Instant.parse("2026-07-10T12:00:00Z");
        Instant laterPrimaryReset = now.plusSeconds(120);
        Instant earlierSecondaryReset = now.plusSeconds(60);
        String firstSession = "sequential-rate-limit-first";
        List<JsonNode> publishedRateLimits = new ArrayList<>();
        Path appServer = writeUsageFixtureScript(
                "sequential-shared-rate-limit-app-server.sh",
                sessionRoleByWorkspace(firstSession, "first", "second"),
                """
                if [ "$session" = first ]; then
                  echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":{"usedPercent":100,"resetsAt":__PRIMARY_RESET__},"credits":{"balance":"7","hasCredits":true,"unlimited":false},"planType":"team","limitId":"limit-a","limitName":"Initial limit","individualLimit":{"limit":"100","remainingPercent":25,"resetsAt":__PRIMARY_RESET__,"used":"75"},"rateLimitReachedType":"rate_limit_reached","futureMetadata":{"opaque":"preserve-me"}}}}'
                  echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","items":[],"status":"completed","error":null}}}'
                else
                  echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":null,"secondary":{"usedPercent":100,"resetsAt":__SECONDARY_RESET__},"credits":null,"limitId":null,"limitName":"Updated limit","individualLimit":null,"rateLimitReachedType":null,"futureMetadata":null,"futureAdded":"available"}}}'
                  echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","items":[],"status":"failed","error":{"message":"Usage is unavailable.","codexErrorInfo":"usageLimitExceeded"}}}}'
                fi
                """.replace("__PRIMARY_RESET__", Long.toString(laterPrimaryReset.getEpochSecond()))
                        .replace("__SECONDARY_RESET__", Long.toString(earlierSecondaryReset.getEpochSecond())));
        EffectiveConfig config = config(appServer);
        var client = new CodexAppServerClient(
                json, new TrelloHandoffToolHandler(json, new TrelloClient(json)), Clock.fixed(now, ZoneOffset.UTC));
        AgentEventListener listener = event -> {
            if ("account/rateLimits/updated".equals(event.event())) {
                publishedRateLimits.add(event.payload());
            }
        };

        // when
        AgentRunResult first = runTurn(client, config, firstSession, listener);
        AgentRunResult second = runTurn(client, config, "sequential-rate-limit-second", listener);

        // then
        assertThat(first).isEqualTo(AgentRunResult.ok());
        assertThat(second.failureCategory()).isEqualTo(AgentRunResult.FailureCategory.CODEX_USAGE_LIMIT);
        assertThat(second.retryNotBefore()).hasValue(laterPrimaryReset);
        assertThat(publishedRateLimits).hasSize(2);
        JsonNode merged = publishedRateLimits.get(1);
        assertThat(merged.path("primary").path("resetsAt").asLong()).isEqualTo(laterPrimaryReset.getEpochSecond());
        assertThat(merged.path("secondary").path("resetsAt").asLong())
                .isEqualTo(earlierSecondaryReset.getEpochSecond());
        assertThat(merged.path("credits").path("balance").asString()).isEqualTo("7");
        assertThat(merged.path("planType").asString()).isEqualTo("team");
        assertThat(merged.path("limitId").asString()).isEqualTo("limit-a");
        assertThat(merged.path("limitName").asString()).isEqualTo("Updated limit");
        assertThat(merged.path("individualLimit").path("used").asString()).isEqualTo("75");
        assertThat(merged.path("rateLimitReachedType").asString()).isEqualTo("rate_limit_reached");
        assertThat(merged.path("futureMetadata").path("opaque").asString()).isEqualTo("preserve-me");
        assertThat(merged.path("futureAdded").asString()).isEqualTo("available");
    }

    @Test
    void isolatesRateLimitSnapshotsForDifferentConfiguredCodexCommands() throws Exception {
        // given
        Instant now = Instant.parse("2026-07-10T12:00:00Z");
        Instant firstAccountReset = now.plusSeconds(120);
        Instant secondAccountReset = now.plusSeconds(60);
        Path firstAppServer = writeUsageFixtureScript("first-account-rate-limit-app-server.sh", """
                echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":{"usedPercent":100,"resetsAt":__FIRST_RESET__},"planType":"first-account"}}}'
                echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","items":[],"status":"completed","error":null}}}'
                """.replace(
                        "__FIRST_RESET__", Long.toString(firstAccountReset.getEpochSecond())));
        Path secondAppServer = writeUsageFixtureScript("second-account-rate-limit-app-server.sh", """
                echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"secondary":{"usedPercent":100,"resetsAt":__SECOND_RESET__}}}}'
                echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","items":[],"status":"failed","error":{"message":"Usage is unavailable.","codexErrorInfo":"usageLimitExceeded"}}}}'
                """.replace(
                        "__SECOND_RESET__", Long.toString(secondAccountReset.getEpochSecond())));
        EffectiveConfig firstConfig = config(firstAppServer);
        EffectiveConfig secondConfig = config(secondAppServer);
        List<JsonNode> publishedRateLimits = new ArrayList<>();
        var client = new CodexAppServerClient(
                json, new TrelloHandoffToolHandler(json, new TrelloClient(json)), Clock.fixed(now, ZoneOffset.UTC));
        AgentEventListener listener = event -> {
            if ("account/rateLimits/updated".equals(event.event())) {
                publishedRateLimits.add(event.payload());
            }
        };

        // when
        AgentRunResult first = runTurn(client, firstConfig, "first-rate-limit-account", listener);
        AgentRunResult second = runTurn(client, secondConfig, "second-rate-limit-account", listener);

        // then
        assertThat(first).isEqualTo(AgentRunResult.ok());
        assertThat(second.failureCategory()).isEqualTo(AgentRunResult.FailureCategory.CODEX_USAGE_LIMIT);
        assertThat(second.retryNotBefore()).hasValue(secondAccountReset);
        assertThat(publishedRateLimits)
                .hasSize(2)
                .element(1)
                .isInstanceOfSatisfying(
                        ObjectNode.class,
                        snapshot -> assertThatObject(snapshot)
                                .as("second rate-limit snapshot omitted [primary, planType]")
                                .extracting(node -> node.path("primary"), node -> node.path("planType"))
                                .containsExactly(json.missingNode(), json.missingNode()));
    }

    @Test
    void atomicallySharesConcurrentSparseRateLimitsWithUsageDeadline() throws Exception {
        // given
        Instant now = Instant.parse("2026-07-10T12:00:00Z");
        Instant laterPrimaryReset = now.plusSeconds(120);
        Instant earlierSecondaryReset = now.plusSeconds(60);
        String firstSession = "concurrent-rate-limit-first";
        Path primaryReady = tempDir.resolve("concurrent-primary-ready");
        Path secondaryReady = tempDir.resolve("concurrent-secondary-ready");
        Path primaryObserved = tempDir.resolve("concurrent-primary-observed");
        Path secondaryObserved = tempDir.resolve("concurrent-secondary-observed");
        List<JsonNode> publishedRateLimits = new CopyOnWriteArrayList<>();
        Path appServer = writeUsageFixtureScript(
                "concurrent-shared-rate-limit-app-server.sh",
                sessionRoleByWorkspace(firstSession, "primary", "secondary"),
                """
                if [ "$session" = primary ]; then
                  touch __PRIMARY_READY__
                else
                  touch __SECONDARY_READY__
                fi
                while [ ! -f __PRIMARY_READY__ ] || [ ! -f __SECONDARY_READY__ ]; do sleep 0.01; done
                if [ "$session" = primary ]; then
                  echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":{"usedPercent":100,"resetsAt":__PRIMARY_RESET__}}}}'
                else
                  echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"secondary":{"usedPercent":100,"resetsAt":__SECONDARY_RESET__}}}}'
                fi
                while [ ! -f __PRIMARY_OBSERVED__ ] || [ ! -f __SECONDARY_OBSERVED__ ]; do sleep 0.01; done
                if [ "$session" = primary ]; then
                  echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","items":[],"status":"completed","error":null}}}'
                else
                  echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","items":[],"status":"failed","error":{"message":"Usage is unavailable.","codexErrorInfo":"usageLimitExceeded"}}}}'
                fi
                """.replace("__PRIMARY_READY__", FakeAppServerScripts.shellPath(primaryReady))
                        .replace("__SECONDARY_READY__", FakeAppServerScripts.shellPath(secondaryReady))
                        .replace("__PRIMARY_OBSERVED__", FakeAppServerScripts.shellPath(primaryObserved))
                        .replace("__SECONDARY_OBSERVED__", FakeAppServerScripts.shellPath(secondaryObserved))
                        .replace("__PRIMARY_RESET__", Long.toString(laterPrimaryReset.getEpochSecond()))
                        .replace("__SECONDARY_RESET__", Long.toString(earlierSecondaryReset.getEpochSecond())));
        EffectiveConfig config = config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS));
        var client = new CodexAppServerClient(
                json, new TrelloHandoffToolHandler(json, new TrelloClient(json)), Clock.fixed(now, ZoneOffset.UTC));
        AgentEventListener listener = event -> {
            if (!"account/rateLimits/updated".equals(event.event())) {
                return;
            }
            publishedRateLimits.add(event.payload());
            if (event.payload().path("primary").isObject()) {
                markObserved(primaryObserved);
            }
            if (event.payload().path("secondary").isObject()) {
                markObserved(secondaryObserved);
            }
        };
        Path firstWorkspace = workspace(firstSession);
        Path secondWorkspace = workspace("concurrent-rate-limit-second");

        // when
        List<AgentRunResult> results;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> client.runTurn(
                    config,
                    TestCards.card("card-1", "TRELLO-" + firstSession, "Ready for Codex"),
                    firstWorkspace,
                    "Run the concurrent fixture.",
                    "worker-" + firstSession,
                    listener));
            var second = executor.submit(() -> client.runTurn(
                    config,
                    TestCards.card("card-2", "TRELLO-concurrent-rate-limit-second", "Ready for Codex"),
                    secondWorkspace,
                    "Run the concurrent fixture.",
                    "worker-concurrent-rate-limit-second",
                    listener));
            results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        }

        // then
        assertThat(results).contains(AgentRunResult.ok());
        AgentRunResult usageLimit = results.stream()
                .filter(result -> result.failureCategory() == AgentRunResult.FailureCategory.CODEX_USAGE_LIMIT)
                .findFirst()
                .orElseThrow();
        assertThat(usageLimit.retryNotBefore()).hasValue(laterPrimaryReset);
        assertThat(publishedRateLimits).hasSize(2);
        JsonNode latestPublished = publishedRateLimits.getLast();
        assertThat(latestPublished.path("primary").path("resetsAt").asLong())
                .isEqualTo(laterPrimaryReset.getEpochSecond());
        assertThat(latestPublished.path("secondary").path("resetsAt").asLong())
                .isEqualTo(earlierSecondaryReset.getEpochSecond());
    }

    @ParameterizedTest(name = "accepted={0}")
    @ValueSource(booleans = {true, false})
    void usageDeadlineWaitsForAnInFlightRateLimitUpdateDecision(boolean accepted) throws Exception {
        // given
        Instant now = Instant.parse("2026-07-10T12:00:00Z");
        Instant reset = now.plusSeconds(120);
        String rateLimitSession = "inflight-rate-limit-update";
        String usageSession = "inflight-usage-limit";
        Path acceptanceEntered = tempDir.resolve("inflight-rate-limit-acceptance-entered");
        Path appServer = writeUsageFixtureScript(
                "inflight-accepted-rate-limit-app-server.sh",
                sessionRoleByWorkspace(rateLimitSession, "rate-limit", "usage"),
                """
                if [ "$session" = rate-limit ]; then
                  echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":{"usedPercent":100,"resetsAt":__RESET__}}}}'
                  echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","status":"completed","error":null}}}'
                else
                  while [ ! -f __ACCEPTANCE_ENTERED__ ]; do sleep 0.01; done
                  echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","status":"failed","error":{"message":"Usage is unavailable.","codexErrorInfo":"usageLimitExceeded"}}}}'
                fi
                """.replace("__ACCEPTANCE_ENTERED__", FakeAppServerScripts.shellPath(acceptanceEntered))
                        .replace("__RESET__", Long.toString(reset.getEpochSecond())));
        EffectiveConfig config = config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS));
        var client = new CodexAppServerClient(
                json, new TrelloHandoffToolHandler(json, new TrelloClient(json)), Clock.fixed(now, ZoneOffset.UTC));
        var releaseAcceptance = new CountDownLatch(1);
        var usageFailurePublished = new CountDownLatch(1);
        AgentEventListener listener = new AgentEventListener() {
            @Override
            public void onEvent(AgentEvent event) {
                if (isTypedUsageFailure(event)) {
                    usageFailurePublished.countDown();
                }
            }

            @Override
            public boolean onEventAndReportAccepted(AgentEvent event) {
                if (event.event().equals("account/rateLimits/updated")) {
                    markObserved(acceptanceEntered);
                    try {
                        assertThat(releaseAcceptance.await(5, TimeUnit.SECONDS))
                                .as("the test releases in-flight rate-limit acceptance within 5 seconds")
                                .isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
                onEvent(event);
                return accepted;
            }
        };

        // when
        AgentRunResult rateLimitRun;
        AgentRunResult usageRun;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<AgentRunResult> rateLimitFuture =
                    executor.submit(() -> runTurn(client, config, rateLimitSession, listener));
            Future<AgentRunResult> usageFuture = executor.submit(() -> runTurn(client, config, usageSession, listener));
            try {
                assertThat(usageFailurePublished.await(5, TimeUnit.SECONDS))
                        .as("the usage-limit event is published within 5 seconds")
                        .isTrue();
                assertThatThrownBy(() -> usageFuture.get(500, TimeUnit.MILLISECONDS))
                        .as("the usage-limit run remains incomplete while event acceptance is in flight")
                        .isInstanceOf(TimeoutException.class);
            } finally {
                releaseAcceptance.countDown();
            }
            rateLimitRun = rateLimitFuture.get(10, TimeUnit.SECONDS);
            usageRun = usageFuture.get(10, TimeUnit.SECONDS);
        }

        // then
        assertThat(rateLimitRun).isEqualTo(AgentRunResult.ok());
        assertThat(usageRun.failureCategory()).isEqualTo(AgentRunResult.FailureCategory.CODEX_USAGE_LIMIT);
        if (accepted) {
            assertThat(usageRun.retryNotBefore()).hasValue(reset);
        } else {
            assertThat(usageRun.retryNotBefore()).isEmpty();
        }
    }

    @Test
    void classifiesTerminalUsageLimitWithoutInventingResetFromMessageOrMalformedWindows() throws Exception {
        // given
        Instant now = Instant.parse("2026-07-10T12:00:00Z");
        Path appServer = writeUsageFixtureScript(
                "terminal-usage-limit-app-server.sh", """
                echo '{"method":"account/rateLimits/updated","params":{"rateLimits":{"primary":{"usedPercent":100,"resetsAt":__OVERSIZED_RESET__},"secondary":{"usedPercent":2147483648,"resetsAt":4102444800}}}}'
                echo '{"method":"error","params":{"threadId":"thread-usage","turnId":"turn-usage","willRetry":false,"error":{"message":"Try again tomorrow at a localized time.","additionalDetails":"private provider payload","codexErrorInfo":"usageLimitExceeded"}}}'
                """.replace("__OVERSIZED_RESET__", "9".repeat(24)));

        // when
        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        AgentRunResult result =
                runFailureTurn(appServer, Clock.fixed(now, ZoneOffset.UTC), "terminal-usage", events::add);

        // then
        assertThat(result.failureCategory()).isEqualTo(AgentRunResult.FailureCategory.CODEX_USAGE_LIMIT);
        assertThat(result.reason()).isEqualTo("turn_failed: Try again tomorrow at a localized time.");
        assertThat(result.reason()).doesNotContain("private provider payload", "additionalDetails");
        assertThat(result.retryNotBefore()).isEmpty();
        assertThat(events.stream()
                        .filter(event -> event.event().equals("error"))
                        .map(AgentEvent::message))
                .containsExactly("Try again tomorrow at a localized time.")
                .allSatisfy(message -> assertThat(message)
                        .doesNotContain("private provider payload", "additionalDetails", "codexErrorInfo"));
    }

    @Test
    void keepsMessageOnlyUsageWordingGeneric() throws Exception {
        // given
        Path appServer = writeUsageFixtureScript("message-only-usage-app-server.sh", """
                echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","items":[],"status":"failed","error":{"message":"You have hit your usage limit."}}}}'
                """);

        // when
        AgentRunResult result = runFailureTurn(
                appServer, Clock.fixed(Instant.parse("2026-07-10T12:00:00Z"), ZoneOffset.UTC), "message-only-usage");

        // then
        assertThat(result).isEqualTo(AgentRunResult.fail("turn_failed: You have hit your usage limit."));
    }

    @Test
    void failsTurnWhenAppServerEmitsTurnCancellationNotification() throws Exception {
        // given
        Path appServer = writeExecutableScript("cancelled-turn-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  [[ "$line" =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"userAgent\\":\\"cancelled-turn-test\\"}}" ;;
                    *\\"method\\":\\"thread/start\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"thread\\":{\\"id\\":\\"thread-cancelled\\"}}}" ;;
                    *\\"method\\":\\"turn/start\\"*)
                      echo "{\\"id\\":$id,\\"result\\":{\\"turn\\":{\\"id\\":\\"turn-cancelled\\"}}}"
                      echo "{\\"method\\":\\"turn/cancelled\\",\\"params\\":{\\"threadId\\":\\"thread-cancelled\\",\\"turnId\\":\\"turn-cancelled\\",\\"message\\":\\"operator cancelled\\"}}"
                      ;;
                  esac
                done
                """);
        EffectiveConfig config = config(appServer);
        Path workspace = config.workspace().root().resolve("TRELLO-cancelled");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-cancelled", "Ready for Codex"),
                workspace,
                "Do a cancelled turn.",
                "worker-cancelled",
                event -> {});

        // then
        assertThat(result).isEqualTo(AgentRunResult.fail("turn_cancelled: operator cancelled"));
    }

    @Test
    void failsTurnWhenAppServerCompletesTurnAsInterrupted() throws Exception {
        // given
        Path appServer = writeExecutableScript("interrupted-turn-app-server.sh", """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  [[ "$line" =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"userAgent\\":\\"interrupted-turn-test\\"}}" ;;
                    *\\"method\\":\\"thread/start\\"*) echo "{\\"id\\":$id,\\"result\\":{\\"thread\\":{\\"id\\":\\"thread-interrupted\\"}}}" ;;
                    *\\"method\\":\\"turn/start\\"*)
                      echo "{\\"id\\":$id,\\"result\\":{\\"turn\\":{\\"id\\":\\"turn-interrupted\\"}}}"
                      echo "{\\"method\\":\\"turn/completed\\",\\"params\\":{\\"threadId\\":\\"thread-interrupted\\",\\"turn\\":{\\"id\\":\\"turn-interrupted\\",\\"items\\":[],\\"status\\":\\"interrupted\\",\\"error\\":null}}}"
                      ;;
                  esac
                done
                """);
        EffectiveConfig config = config(appServer);
        Path workspace = config.workspace().root().resolve("TRELLO-interrupted");
        Files.createDirectories(workspace);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)));

        // when
        AgentRunResult result = client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-interrupted", "Ready for Codex"),
                workspace,
                "Do an interrupted turn.",
                "worker-interrupted",
                event -> {});

        // then
        assertThat(result).isEqualTo(AgentRunResult.fail("turn_interrupted: turn status interrupted"));
    }

    private EffectiveConfig config(Path appServer) {
        return config(Map.of(
                "command",
                FakeAppServerScripts.command(appServer),
                "read_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS,
                "turn_timeout_ms",
                TEST_PROTOCOL_TIMEOUT_MILLIS));
    }

    private AgentRunResult runFailureTurn(Path appServer, Clock clock, String identifier) throws Exception {
        return runFailureTurn(appServer, clock, identifier, event -> {});
    }

    private AgentRunResult runFailureTurn(Path appServer, Clock clock, String identifier, AgentEventListener listener)
            throws Exception {
        EffectiveConfig config = config(appServer);
        var client = new CodexAppServerClient(json, new TrelloHandoffToolHandler(json, new TrelloClient(json)), clock);
        return runTurn(client, config, identifier, listener);
    }

    private AgentRunResult runTurn(
            CodexAppServerClient client, EffectiveConfig config, String identifier, AgentEventListener listener)
            throws Exception {
        return client.runTurn(
                config,
                TestCards.card("card-1", "TRELLO-" + identifier, "Ready for Codex"),
                workspace(identifier),
                "Run the failure fixture.",
                "worker-" + identifier,
                listener);
    }

    private Path workspace(String identifier) throws IOException {
        Path workspace = tempDir.resolve("workspaces").resolve("TRELLO-" + identifier);
        Files.createDirectories(workspace);
        return workspace;
    }

    private void markObserved(Path marker) {
        try {
            Files.writeString(marker, "observed");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean isTypedUsageFailure(AgentEvent event) {
        return event.event().equals("turn/completed")
                && event.payload() != null
                && event.payload().at("/turn/error/codexErrorInfo").asString().equals("usageLimitExceeded");
    }

    /// Shell setup that sets `session` from the fixture process's working directory: `role` for the workspace of
    /// `workspaceIdentifier`, `otherRole` for any other. The test picks each session's workspace, so concurrent
    /// sessions cannot both claim one role. A `mkdir` lock cannot promise that, because some `mkdir` builds report
    /// success when `mkdir(2)` fails but another process has created the directory by then.
    private String sessionRoleByWorkspace(String workspaceIdentifier, String role, String otherRole)
            throws IOException {
        return """
                if [ "${PWD##*/}" = '__ROLE_WORKSPACE__' ]; then
                  session=__MATCHING_ROLE__
                else
                  session=__OTHER_ROLE__
                fi
                """.replace(
                        "__ROLE_WORKSPACE__",
                        workspace(workspaceIdentifier).getFileName().toString())
                .replace("__MATCHING_ROLE__", role)
                .replace("__OTHER_ROLE__", otherRole);
    }

    private Path writeRateLimitNotificationScript(String fileName, String notifications) throws Exception {
        return writeUsageFixtureScript(fileName, """
                __RATE_LIMIT_NOTIFICATIONS__
                echo '{"method":"turn/completed","params":{"threadId":"thread-usage","turn":{"id":"turn-usage","items":[],"status":"completed","error":null}}}'
                """.replace("__RATE_LIMIT_NOTIFICATIONS__", notifications));
    }

    private Path writeUsageFixtureScript(String fileName, String turnResponses) throws Exception {
        return writeUsageFixtureScript(fileName, "", turnResponses);
    }

    private Path writeUsageFixtureScript(String fileName, String setup, String turnResponses) throws Exception {
        return writeExecutableScript(
                fileName, """
                #!/usr/bin/env bash
                __SETUP__
                while IFS= read -r line; do
                  case "$line" in
                    *\\"method\\":\\"initialize\\"*) echo '{"id":1,"result":{"userAgent":"usage-test"}}' ;;
                    *\\"method\\":\\"thread/start\\"*) echo '{"id":2,"result":{"thread":{"id":"thread-usage"}}}' ;;
                    *\\"method\\":\\"turn/start\\"*)
                      echo '{"id":3,"result":{"turn":{"id":"turn-usage"}}}'
                      __TURN_RESPONSES__
                      ;;
                  esac
                done
                """.replace("__SETUP__", setup).replace("__TURN_RESPONSES__", turnResponses));
    }

    private Path writeExecutableScript(String fileName, String content) throws Exception {
        Path script = Files.createDirectories(tempDir.resolve("shell paths with spaces and 'quotes'"))
                .resolve(fileName);
        Files.writeString(script, FakeAppServerScripts.acknowledgePermissions(content));
        script.toFile().setExecutable(true);
        return script;
    }

    private List<JsonNode> capturedRequests(Path capture) throws Exception {
        return Files.readAllLines(capture).stream().map(this::readJsonLine).toList();
    }

    private JsonNode readJsonLine(String line) {
        try {
            return json.readTree(line);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private EffectiveConfig config(Map<String, Object> codexConfig) {
        return new ConfigResolver()
                .resolve(new WorkflowDefinition(
                        tempDir.resolve("WORKFLOW.md"),
                        Map.of(
                                "tracker",
                                Map.of("kind", "trello", "api_key", "key", "api_token", "token", "board_id", "board"),
                                "workspace",
                                Map.of("root", tempDir.resolve("workspaces").toString()),
                                "codex",
                                codexConfig),
                        ""));
    }
}
