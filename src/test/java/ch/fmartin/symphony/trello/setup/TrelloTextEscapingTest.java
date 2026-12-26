package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.CliExitCodes.SETUP_FAILURE;
import static ch.fmartin.symphony.trello.TextCharacterMatchers.RIGHT_TO_LEFT_OVERRIDE;
import static ch.fmartin.symphony.trello.setup.TerminalInputFixture.ESCAPE;
import static ch.fmartin.symphony.trello.testsupport.FakeTrelloServer.listsJson;
import static ch.fmartin.symphony.trello.testsupport.FakeTrelloServer.respond;
import static ch.fmartin.symphony.trello.testsupport.FakeTrelloServer.trelloList;
import static ch.fmartin.symphony.trello.testsupport.FakeTrelloServer.workspaceJson;
import static ch.fmartin.symphony.trello.testsupport.FakeTrelloServer.workspacesJson;
import static org.assertj.core.api.Assertions.assertThat;

import ch.fmartin.symphony.trello.testsupport.CliRunResult;
import ch.fmartin.symphony.trello.testsupport.SetupRunResult;
import ch.fmartin.symphony.trello.testsupport.TestEnv;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/// Setup output shows text that Trello members control. A quote must not end the shown name early,
/// and a control character must not reach the terminal.
final class TrelloTextEscapingTest extends LocalSetupFixtureSupport {
    private static final String RAW_OVERRIDE = String.valueOf(RIGHT_TO_LEFT_OVERRIDE);
    private static final String UNSAFE_NAME = "Team \"A\"" + RAW_OVERRIDE;
    private static final String QUOTED_NAME = "\"Team \\\"A\\\"\\u202E\"";
    private static final String UNSAFE_URL = "https://trello.com/b/abc123/" + RAW_OVERRIDE + "board";
    private static final String ESCAPED_URL = "https://trello.com/b/abc123/\\u202Eboard";

    @Test
    void listWorkspacesQuotesWorkspaceNames() {
        // given
        trello.givenSingleWorkspace("workspace-1", UNSAFE_NAME);

        // when
        CliRunResult result = runListWorkspaces();

        // then
        result.assertSuccess().stdoutContains("  workspace-1  " + QUOTED_NAME).stdoutDoesNotContain(RAW_OVERRIDE);
    }

    @Test
    void workspaceChoiceFailureQuotesWorkspaceNames() throws Exception {
        // given
        trello.givenWorkspaces(workspacesJson(
                workspaceJson("workspace-1", "team-a", UNSAFE_NAME, "team-a"),
                workspaceJson("workspace-2", "team-b", "Team B", "team-b")));

        // when
        CliRunResult result = runDirectSetup("new-board", "--name", "Queue");

        // then
        result.assertFailure(SETUP_FAILURE)
                .stderrContains("workspace-1 (" + QUOTED_NAME + "), workspace-2 (\"Team B\")")
                .stderrDoesNotContain(RAW_OVERRIDE, "Troubleshooting report written");
    }

    @CsvSource({"new-board,--name", "import-board,--board"})
    @ParameterizedTest
    void directSetupEscapesTheBoardUrl(String command, String boardOption) throws Exception {
        // given
        trello.givenBoard("board-1", "abc123", "Queue", UNSAFE_URL);

        // when
        CliRunResult result = runDirectSetup(command, boardOption, "abc123");

        // then
        result.assertSuccess().stdoutContains("Board URL: " + ESCAPED_URL).stdoutDoesNotContain(RAW_OVERRIDE);
    }

    @Test
    void trelloErrorDetailCannotControlTheTerminal() {
        // given
        trello.remove("/1/members/me/organizations")
                .on(
                        "/1/members/me/organizations",
                        exchange ->
                                respond(exchange, 400, "{\"message\":\"bad\t" + ESCAPE + "[2J" + RAW_OVERRIDE + "\"}"));

        // when
        CliRunResult result = runListWorkspaces();

        // then
        result.assertFailure(SETUP_FAILURE)
                .stderrContains("{\"message\":\"bad \\u001B[2J\\u202E\"}")
                .stderrDoesNotContain(ESCAPE, RAW_OVERRIDE);
    }

    @Test
    void trelloErrorDetailStaysRedactedInTheTroubleshootingReport() throws Exception {
        // given
        String reflectedSecret = "reflected-secret-value";
        trello.remove("/1/members/me")
                .on("/1/members/me", exchange -> respond(exchange, 409, "{\"token\":\t\"" + reflectedSecret + "\"}"));

        // when
        SetupRunResult result = runSetup(
                "--non-interactive",
                "--endpoint",
                endpoint(),
                "--key",
                "key",
                "--token",
                "token",
                "--state-home",
                fixture.stateDir().toString());

        // then
        result.assertFailure(SETUP_FAILURE).stderrContains("Troubleshooting report written:");
        assertThat(fixture.stateDir().resolve("troubleshooting"))
                .isDirectoryContaining("glob:**.md")
                .isDirectoryNotContaining(report -> contains(report, reflectedSecret))
                .isDirectoryNotContaining(report -> !contains(report, "Trello returned HTTP 409"));
    }

    @Test
    void localSetupEscapesTheMemberNameAndBoardUrl() {
        // given
        trello.givenMember("member-1", "team", UNSAFE_NAME).givenBoard("board-1", "abc123", "Queue", UNSAFE_URL);

        // when
        SetupRunResult result = connectBoard();

        // then
        result.assertSuccess()
                .stdoutContains(
                        "  OK  Connected to Trello as " + QUOTED_NAME,
                        "Board:" + System.lineSeparator() + "  " + ESCAPED_URL)
                .stdoutDoesNotContain(RAW_OVERRIDE);
    }

    @Test
    void checkEscapesTheMemberName() {
        // given
        SetupRunResult connected = connectBoard();
        trello.givenMember("member-1", "team", UNSAFE_NAME);

        // when
        SetupRunResult result = runSetup("check", "--endpoint", endpoint());

        // then
        connected.assertSuccess();
        result.assertSuccess()
                .stdoutContains("  OK      Trello credentials for \"Queue\" as " + QUOTED_NAME)
                .stdoutDoesNotContain(RAW_OVERRIDE);
    }

    @Test
    void configureGithubEscapesTheMemberName() {
        // given
        SetupRunResult connected = connectBoard();
        prepareNextSetupRunWithGithubAuth();
        trello.givenMember("member-1", "team", UNSAFE_NAME);

        // when
        SetupRunResult result = runSetup("--non-interactive", "--endpoint", endpoint(), "configure-github");

        // then
        connected.assertSuccess();
        result.assertSuccess()
                .stdoutContains("  OK  Connected to Trello as " + QUOTED_NAME)
                .stdoutDoesNotContain(RAW_OVERRIDE);
    }

    @Test
    void connectedBoardMenuAndDisconnectEscapeTheBoardUrl() throws Exception {
        // given
        givenConnectedBoardEntry("board-1", "abc123", "Queue", UNSAFE_URL);

        // when
        SetupRunResult result = runSetupWithInput("3\n1\n", "--endpoint", endpoint());

        // then
        result.assertSuccess()
                .stdoutContains("  1. \"Queue\"     " + ESCAPED_URL, "  Trello board unchanged: " + ESCAPED_URL)
                .stdoutDoesNotContain(RAW_OVERRIDE);
    }

    @Test
    void checkEscapesBoardIdentifiersOfAnUnexpectedWorker() throws Exception {
        // given
        Path workflow = givenConnectedBoardEntry(
                "board-1" + RAW_OVERRIDE, "abc123" + RAW_OVERRIDE, "Queue", "https://trello.com/b/abc123/board");
        commands.startHealthServer(workflow, "other-board" + RAW_OVERRIDE);

        // when
        SetupRunResult result = runSetup("check", "--endpoint", endpoint());

        // then
        result.assertFailure(SETUP_FAILURE)
                .stdoutContains(
                        "Expected board: board-1\\u202E or abc123\\u202E",
                        "Actual board: other-board\\u202E",
                        "expected board-1\\u202E or abc123\\u202E but found board-1");
    }

    @CsvSource(
            quoteCharacter = '|',
            value = {"404, {}", "200, |{\"workflowPath\":\"/other/WORKFLOW.md\",\"boardId\":\"other-board\"}|"})
    @ParameterizedTest
    void checkSuggestsNoRepairCommandWithoutASafeBoardSelector(int statusCode, String status) throws Exception {
        // given
        Path workflow = givenConnectedBoardEntry(
                "board-1" + RAW_OVERRIDE, "abc123" + RAW_OVERRIDE, UNSAFE_NAME, "https://trello.com/b/abc123/board");
        HttpServer otherServer = LocalSetupTestFixture.FakeCommands.createHealthServer(commands.workflowPort(workflow));
        otherServer.createContext("/api/v1/local-status", exchange -> respond(exchange, statusCode, status));
        try {
            otherServer.start();

            // when
            SetupRunResult result = runSetup("check", "--endpoint", endpoint());

            // then
            result.assertFailure(SETUP_FAILURE)
                    .stdoutContains("Suggested fix: Set server.port in the workflow file to a free port, then start"
                            + " Symphony again: symphony-trello start --env ")
                    .stdoutDoesNotContain(RAW_OVERRIDE, "repair-port");
        } finally {
            otherServer.stop(0);
        }
    }

    @CsvSource(
            quoteCharacter = '|',
            value = {
                "powershell, Team \u2018Blue\u2019, 'Team \u2018\u2018Blue\u2019\u2019'",
                "powershell, Team \u201CBlue\u201D, 'Team \u201CBlue\u201D'",
                "cmd, Team \u201CBlue\u201D, \"Team \u201CBlue\u201D\"",
                "sh, Team \u201CBlue\u201D, 'Team \u201CBlue\u201D'"
            })
    @ParameterizedTest
    void checkQuotesTheRepairSelectorForTheShell(String shell, String boardName, String argument) throws Exception {
        // given
        Path workflow = givenConnectedBoardEntry("board-1", "abc123", boardName, "https://trello.com/b/abc123/board");
        commands.startHealthServer(workflow, "other-board");
        var output = new AtomicReference<SetupRunResult>();

        // when
        SetupSystemProperties.withLookup(Map.of(ShellCommandRenderer.SHELL_PROPERTY, shell)::get, () -> {
            output.set(runSetup("check", "--endpoint", endpoint()));
            return output.get().exitCode();
        });

        // then
        output.get().assertFailure(SETUP_FAILURE).stdoutContains("setup-local repair-port --board " + argument + " ");
    }

    @Test
    void checkSuggestsARepairSelectorThatMatchesOnlyThatBoard() throws Exception {
        // given
        Path workflow = givenConnectedBoardEntry("board-1", "abc123", UNSAFE_NAME, "https://trello.com/b/abc123/board");
        var repository = new ConnectedBoardRepository(fixture.manifestPath());
        repository.save(repository
                .loadForLifecycle()
                .withBoard(
                        ConnectedBoardBuilder.connectedBoard(fixture.configDir().resolve("WORKFLOW.other.md"))
                                .withBoardId("board-2")
                                .withBoardKey("def456")
                                .withBoardName("abc123")
                                .withBoardUrl("https://trello.com/b/def456/board")
                                .withEnvPath(fixture.envPath())
                                .withWorkspaceRoot(fixture.workspaceRoot())
                                .withServerPort(availablePort())
                                .build()));
        commands.startHealthServer(workflow, "other-board");

        // when
        SetupRunResult result = runSetup("check", "--endpoint", endpoint());

        // then
        result.assertFailure(SETUP_FAILURE).stdoutContains("setup-local repair-port --board 'board-1' ");
    }

    @Test
    void localImportQuotesTheBoardIdThatTrelloReturned() {
        // given
        String boardId = "board-1" + RAW_OVERRIDE;
        trello.givenBoard(boardId, "abc123", "Queue", "https://trello.com/b/abc123/board")
                .on("/1/boards/" + boardId, exchange -> respond(exchange, 404, "gone"))
                .on(
                        "/1/boards/" + boardId + "/lists",
                        exchange -> respond(
                                exchange,
                                listsJson(
                                        trelloList("list-1", "Ready for Codex", 1), trelloList("list-2", "Done", 2))));

        // when
        SetupRunResult result = runLocalSetup("--board", "abc123");

        // then
        result.assertFailure(SETUP_FAILURE)
                .stderrContains("Trello could not resolve --board \"board-1\\u202E\".")
                .stderrDoesNotContain(RAW_OVERRIDE);
    }

    @Test
    void localSetupQuotesTheWorkspaceIdThatTrelloReturned() {
        // given
        trello.givenSingleWorkspace("workspace-1" + RAW_OVERRIDE, "Team")
                .remove("/1/boards/")
                .on("/1/boards/", exchange -> respond(exchange, 401, "unauthorized"));

        // when
        SetupRunResult result = runLocalSetup("--board-name", "Queue");

        // then
        result.assertFailure(SETUP_FAILURE)
                .stderrContains("Trello rejected the workspace id \"workspace-1\\u202E\" for this token.")
                .stderrDoesNotContain(RAW_OVERRIDE);
    }

    private SetupRunResult runLocalSetup(String boardOption, String board) {
        return runSetup(
                "--non-interactive",
                "--no-github",
                "--endpoint",
                endpoint(),
                "--key",
                "key",
                "--token",
                "token",
                boardOption,
                board);
    }

    private static boolean contains(Path file, String text) {
        try {
            return Files.readString(file).contains(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private SetupRunResult connectBoard() {
        return connectLocalBoardWithoutGithub(fixture.workflowPath(), fixture.envPath(), "Queue");
    }

    private Path givenConnectedBoardEntry(String boardId, String boardKey, String boardName, String boardUrl)
            throws Exception {
        Path workflow = fixture.workflowPath();
        int port = availablePort();
        fixture.givenWorkflow(workflow, "board-1", port);
        Files.writeString(fixture.envPath(), TestEnv.trelloCredentials());
        new ConnectedBoardRepository(fixture.manifestPath())
                .save(new ConnectedBoardManifest(List.of(ConnectedBoardBuilder.connectedBoard(workflow)
                        .withBoardId(boardId)
                        .withBoardKey(boardKey)
                        .withBoardName(boardName)
                        .withBoardUrl(boardUrl)
                        .withEnvPath(fixture.envPath())
                        .withWorkspaceRoot(fixture.workspaceRoot())
                        .withServerPort(port)
                        .build())));
        return workflow;
    }

    private CliRunResult runListWorkspaces() {
        return runMain(
                "list-workspaces",
                "--config-dir",
                fixture.configDir().toString(),
                "--endpoint",
                endpoint(),
                "--key",
                "key",
                "--token",
                "token");
    }

    private CliRunResult runDirectSetup(String command, String boardOption, String board) throws IOException {
        Files.createDirectories(fixture.configDir());
        return runMain(
                command,
                boardOption,
                board,
                "--workflow",
                fixture.workflowPath().toString(),
                "--manifest",
                fixture.manifestPath().toString(),
                "--env",
                fixture.envPath().toString(),
                "--endpoint",
                endpoint(),
                "--key",
                "key",
                "--token",
                "token");
    }
}
