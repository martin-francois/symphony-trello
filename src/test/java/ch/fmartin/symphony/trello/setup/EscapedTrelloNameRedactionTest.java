package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.CliExitCodes.SETUP_FAILURE;
import static ch.fmartin.symphony.trello.TextCharacterMatchers.RIGHT_TO_LEFT_OVERRIDE;
import static ch.fmartin.symphony.trello.testsupport.FakeTrelloServer.jsonEscaped;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import ch.fmartin.symphony.trello.SingleLineText;
import ch.fmartin.symphony.trello.testsupport.SetupRunResult;
import ch.fmartin.symphony.trello.testsupport.TestEnv;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/// Users post troubleshooting reports publicly. A Trello name with special characters appears
/// escaped in messages and logs, and no part of it may stay readable in the report.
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
        Path workflow = fixture.workflowPath();
        int port = availablePort();
        fixture.givenWorkflow(workflow, "board-1", port);
        Files.writeString(fixture.envPath(), TestEnv.trelloCredentials() + "TRELLO_API_ENDPOINT=" + endpoint() + "\n");
        new ConnectedBoardRepository(fixture.manifestPath())
                .save(new ConnectedBoardManifest(List.of(ConnectedBoardBuilder.connectedBoard(workflow)
                        .withBoardId("board-1")
                        .withBoardKey("abc123")
                        .withBoardName(boardName)
                        .withBoardUrl("https://trello.com/b/abc123/board")
                        .withEnvPath(fixture.envPath())
                        .withWorkspaceRoot(fixture.workspaceRoot())
                        .withServerPort(port)
                        .build())));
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
