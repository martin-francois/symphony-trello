package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.CliExitCodes.SETUP_FAILURE;
import static ch.fmartin.symphony.trello.TextCharacterMatchers.RIGHT_TO_LEFT_OVERRIDE;
import static ch.fmartin.symphony.trello.testsupport.FakeTrelloServer.jsonEscaped;
import static ch.fmartin.symphony.trello.testsupport.TestRepositoryUrls.HTTPS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import ch.fmartin.symphony.trello.SingleLineText;
import ch.fmartin.symphony.trello.config.TrelloListRoleValidator;
import ch.fmartin.symphony.trello.testsupport.SetupRunResult;
import ch.fmartin.symphony.trello.testsupport.TestEnv;
import ch.fmartin.symphony.trello.workflow.WorkflowLoader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/// Users post troubleshooting reports publicly. A Trello name with special characters appears
/// escaped in messages and logs, and no part of it may stay readable in the report. The same goes
/// for list and label names, which the report code cannot know in advance.
final class EscapedTrelloNameRedactionTest extends LocalSetupFixtureSupport {
    /// The words of every board name below, so a report that keeps any part of a name fails.
    private static final String[] BOARD_NAME_WORDS = {"Falcon", "Osprey", "Heron", "Kestrel", "Merlin"};
    private static final String SPECIAL_NAME =
            "Falcon \"Osprey\" \\ Heron\nKestrel" + RIGHT_TO_LEFT_OVERRIDE + "Merlin";

    @MethodSource("messages")
    @ParameterizedTest
    void reportHidesTheBoardNameInEveryFormThatMessagesShow(MessageCase messageCase) throws Exception {
        // given
        String message = messageCase.message().apply(messageCase.boardName());
        givenConnectedBoard(messageCase.boardName());
        givenWorkerLog("WARN " + message);
        doThrow(new TrelloBoardSetupException("setup_start_failed", message))
                .when(workerManager)
                .start(any(), any(), any(), any());

        // when
        SetupRunResult result = rerunSetup();

        // then
        result.assertFailure(SETUP_FAILURE);
        String report = report();
        assertThat(report)
                .contains("setup_start_failed", "WARN " + messageCase.visiblePrefix())
                .doesNotContain(BOARD_NAME_WORDS);
        assertThat(MarkdownRendering.render(report)).doesNotContain(BOARD_NAME_WORDS);
    }

    private static Stream<MessageCase> messages() {
        List<String> boardNames = List.of(
                SPECIAL_NAME,
                "\\" + SPECIAL_NAME,
                "/" + SPECIAL_NAME,
                "C:\\" + SPECIAL_NAME,
                "Falcon \\\\Osprey \"Heron\"",
                "Falcon\u2003Heron",
                "Falcon \"Osprey\"\u2003Heron");
        return boardNames.stream()
                .flatMap(boardName -> Stream.of(
                        new MessageCase(
                                "quoted name",
                                boardName,
                                "Could not start Symphony for ",
                                name -> "Could not start Symphony for " + DisplayNames.quotedName(name)),
                        new MessageCase(
                                "escaped text",
                                boardName,
                                "expected ",
                                name -> "expected " + DisplayNames.escapedText(name) + " but found other"),
                        new MessageCase(
                                "Trello error text",
                                boardName,
                                "Trello returned HTTP 409: ",
                                name -> "Trello returned HTTP 409: " + SingleLineText.withoutControlCharacters(name)),
                        new MessageCase(
                                "Trello JSON error",
                                boardName,
                                "Trello returned HTTP 409: ",
                                name -> "Trello returned HTTP 409: {\"message\":\""
                                        + SingleLineText.withoutControlCharacters(jsonEscaped(name)) + "\"}")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\", "\\f", "fileserver\\clientshare", "C:\\", "/", "\""})
    void aBoardNameThatIsPartOfAPathDoesNotExposeTheRestOfThePath(String boardName) throws Exception {
        // given
        givenConnectedBoard(boardName);
        givenWorkerLog(
                "WARN cannot read \\\\fileserver\\clientshare\\project-falcon",
                "WARN cannot read \"\\\\fileserver\\clientshare\\project-falcon\" again",
                "WARN cannot copy \"\\\\fileserver\\clientshare\\file\" to \\\\fileserver\\clientshare\\project-falcon",
                "WARN cannot copy \"C:\\clientdisk\\file\" to C:\\clientdisk\\project-falcon",
                "WARN cannot read C:\\clientdisk\\project-falcon",
                "WARN cannot read /srv/clientdata/project-falcon");
        doThrow(new TrelloBoardSetupException("setup_start_failed", "synthetic failure"))
                .when(workerManager)
                .start(any(), any(), any(), any());

        // when
        SetupRunResult result = rerunSetup();

        // then
        result.assertFailure(SETUP_FAILURE);
        assertThat(report())
                .contains("WARN cannot read ", " again")
                .doesNotContain("fileserver", "client", "project-falcon");
    }

    @CsvSource(
            quoteCharacter = '|',
            value = {
                "Falcon, Falcon Osprey",
                "Falcon, Falcon \"Osprey\"",
                "Falcon \"Osprey\", Falcon \"Osprey\" Heron",
                "C:\\Falcon, C:\\Falcon\\Osprey \"Heron\"",
                "Falcon\u2003Osprey, Falcon Osprey Heron"
            })
    @ParameterizedTest
    void reportHidesABoardNameThatContainsAnotherBoardName(String shortName, String longName) throws Exception {
        // given
        givenConnectedBoards(shortName, longName);
        givenWorkerLog("WARN " + DisplayNames.quotedName(longName), "WARN found " + longName);
        doThrow(new TrelloBoardSetupException(
                        "setup_start_failed", "Could not start Symphony for " + DisplayNames.quotedName(longName)))
                .when(workerManager)
                .start(any(), any(), any(), any());

        // when
        SetupRunResult result = rerunSetup();

        // then
        result.assertFailure(SETUP_FAILURE);
        assertThat(report())
                .contains("Could not start Symphony for ", "WARN found ")
                .doesNotContain(BOARD_NAME_WORDS);
    }

    @Test
    void reportHidesAWindowsPathThatContainsABoardName() throws Exception {
        // given
        givenConnectedBoard("clientdisk");
        givenWorkerLog("WARN cannot read C:\\clientdisk\\project-falcon");
        doThrow(new TrelloBoardSetupException("setup_start_failed", "synthetic failure"))
                .when(workerManager)
                .start(any(), any(), any(), any());

        // when
        SetupRunResult result = rerunSetup();

        // then
        result.assertFailure(SETUP_FAILURE);
        assertThat(report()).contains("WARN cannot read ").doesNotContain("clientdisk", "project-falcon");
    }

    @Test
    void aBoardNameInThePodmanNoticeKeepsTheTokenOfTheWholePath() throws Exception {
        // given
        givenConnectedBoard("containers");
        givenWorkerLog(
                "WARN Emulate Docker CLI using podman. Create /etc/containers/nodocker to quiet msg.",
                "WARN cannot read /etc/containers/nodocker");
        doThrow(new TrelloBoardSetupException("setup_start_failed", "synthetic failure"))
                .when(workerManager)
                .start(any(), any(), any(), any());

        // when
        SetupRunResult result = rerunSetup();

        // then
        result.assertFailure(SETUP_FAILURE);
        assertThat(report())
                .containsPattern("Create (<path:[0-9a-f]{12}>) to quiet msg\\.\\s+WARN cannot read \\1")
                .doesNotContain("containers", "nodocker");
    }

    @MethodSource("workerMessagesWithListOrLabelNames")
    @ParameterizedTest
    void reportHidesListAndLabelNamesInWorkerMessages(String message, String visiblePart) throws Exception {
        // given
        givenConnectedBoard("Queue");
        givenWorkerLog("ERROR tick outcome=skipped reason=" + message);
        doThrow(new TrelloBoardSetupException("setup_start_failed", "synthetic failure"))
                .when(workerManager)
                .start(any(), any(), any(), any());

        // when
        SetupRunResult result = rerunSetup();

        // then
        result.assertFailure(SETUP_FAILURE);
        assertThat(report())
                .contains("ERROR tick outcome=skipped reason=" + visiblePart)
                .doesNotContain(BOARD_NAME_WORDS);
    }

    private static Stream<Arguments> workerMessagesWithListOrLabelNames() {
        return Stream.of(
                arguments(
                        overlapMessage("Falcon Osprey"),
                        "tracker list roles must use distinct Trello lists: active and terminal both use <redacted>"),
                arguments(
                        overlapMessage(SPECIAL_NAME),
                        "tracker list roles must use distinct Trello lists: active and terminal both use <redacted>"),
                // Logs of version 1.2.0 and older show the name without quotes.
                arguments(
                        "tracker list roles must use distinct Trello lists: active and blocked both use Falcon \"Osprey\" Heron",
                        "tracker list roles must use distinct Trello lists: active and blocked both use <redacted>"),
                arguments(
                        duplicateKeyMessage("agent", "max_concurrent_agents_by_state"),
                        "Workflow front matter has the key agent.max_concurrent_agents_by_state.<redacted> more than once (front matter line 4)"),
                arguments(
                        duplicateKeyMessage("tracker", "priority_labels"),
                        "Workflow front matter has the key tracker.priority_labels.<redacted> more than once (front matter line 4)"));
    }

    private static String overlapMessage(String listName) {
        return "tracker list roles must use distinct Trello lists: "
                + TrelloListRoleValidator.firstOverlap(List.of(listName), List.of(listName), null, null)
                        .orElseThrow()
                        .description();
    }

    private static String duplicateKeyMessage(String section, String setting) {
        Throwable failure = catchThrowable(() -> new WorkflowLoader()
                .parse(Path.of("WORKFLOW.md"), """
                ---
                %s:
                  %s:
                    "Falcon Osprey (Heron)": 1
                    "Falcon Osprey (Heron)": 2
                ---
                Body
                """.formatted(section, setting).getBytes(StandardCharsets.UTF_8)));
        return failure.getMessage();
    }

    @Test
    void reportHidesListNamesTypedAtTheSetupPrompt() throws Exception {
        // given
        trello.givenBoard("board-1", "abc123", "Queue", "https://trello.com/b/abc123/board")
                .givenBoardLists("Falcon Osprey", "Merlin");

        // when
        SetupRunResult result = runSetupWithInput(
                "\n\nFalcon Osprey, falcon osprey\nMerlin\n\n\n\n\n\n\n",
                "--endpoint",
                endpoint(),
                "--key",
                "key",
                "--token",
                "token",
                "--board",
                "abc123",
                "--no-github",
                "--repository-url",
                HTTPS,
                "--state-home",
                fixture.stateDir().toString());

        // then
        result.assertFailure(SETUP_FAILURE).stderrContains("Duplicate active list selector(s): \"Falcon Osprey\"");
        assertThat(report())
                .contains("Duplicate active list selector(s): \\<redacted>")
                .doesNotContainIgnoringCase(BOARD_NAME_WORDS);
    }

    @Test
    void reportOfAFailedSetupHidesBoardWorkspaceAndMemberNames() throws Exception {
        // given
        String boardName = SPECIAL_NAME.replace('\n', ' ');
        trello.givenMember("member-1", "member", SPECIAL_NAME.replace("Falcon", "Marmot"))
                .givenSingleWorkspace("workspace-1", SPECIAL_NAME.replace("Falcon", "Wombat"));
        doThrow(new IOException("synthetic failure")).when(workerManager).start(any(), any(), any(), any());

        // when
        SetupRunResult result = runSetup(
                "--non-interactive",
                "--endpoint",
                endpoint(),
                "--key",
                "key",
                "--token",
                "token",
                "--board-name",
                boardName,
                "--state-home",
                fixture.stateDir().toString());

        // then
        result.assertFailure(SETUP_FAILURE)
                .stdoutContains("Marmot", "Wombat")
                .stderrContains("Could not start Symphony for " + DisplayNames.quotedName(boardName));
        assertThat(report())
                .contains("Could not start Symphony for ")
                .doesNotContain(BOARD_NAME_WORDS)
                .doesNotContain("Marmot", "Wombat");
    }

    private SetupRunResult rerunSetup() {
        return runSetup(
                "--non-interactive",
                "--endpoint",
                endpoint(),
                "--state-home",
                fixture.stateDir().toString());
    }

    private void givenWorkerLog(String... lines) throws IOException {
        Files.createDirectories(fixture.stateDir());
        Files.write(fixture.stateDir().resolve("worker.log"), List.of(lines));
    }

    private void givenConnectedBoard(String boardName) throws IOException {
        givenConnectedBoards(boardName);
    }

    private void givenConnectedBoards(String... boardNames) throws IOException {
        Files.createDirectories(fixture.configDir());
        Files.writeString(fixture.envPath(), TestEnv.trelloCredentials() + "TRELLO_API_ENDPOINT=" + endpoint() + "\n");
        List<ConnectedBoard> boards = new ArrayList<>();
        for (String boardName : boardNames) {
            int number = boards.size() + 1;
            Path workflow = fixture.configDir().resolve("WORKFLOW.board-" + number + ".md");
            int port = availablePort();
            fixture.givenWorkflow(workflow, "board-" + number, port);
            boards.add(ConnectedBoardBuilder.connectedBoard(workflow)
                    .withBoardId("board-" + number)
                    .withBoardKey("abc12" + number)
                    .withBoardName(boardName)
                    .withBoardUrl("https://trello.com/b/abc12" + number + "/board")
                    .withEnvPath(fixture.envPath())
                    .withWorkspaceRoot(fixture.workspaceRoot())
                    .withServerPort(port)
                    .build());
        }
        new ConnectedBoardRepository(fixture.manifestPath()).save(new ConnectedBoardManifest(boards));
    }

    private String report() throws IOException {
        try (DirectoryStream<Path> reports =
                Files.newDirectoryStream(fixture.stateDir().resolve("troubleshooting"), "*.md")) {
            return Files.readString(reports.iterator().next());
        }
    }

    private record MessageCase(String form, String boardName, String visiblePrefix, UnaryOperator<String> message) {
        @Override
        public String toString() {
            return form + " of " + DisplayNames.quotedName(boardName);
        }
    }
}
