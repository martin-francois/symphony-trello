package ch.fmartin.symphony.trello.setup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/// Setup edits of a workflow file change the lines of the edited settings and nothing else.
final class WorkflowConfigEditorCommentsTest {
    private static final String COMMENTED_WORKFLOW = """
        ---
        # Owned by the platform team.
        tracker:
          kind: trello   # the only supported tracker
          board_id: 'board-1'
          active_states: ["Todo", In Progress]

        repository:
          # keep this note
          default_url: null
          # codex_review_max_rounds: 0 turns the review off.
          codex_review_max_rounds: 3 # agreed in the retro
          codex_review_extended_max_rounds: 4
          # Reviewer model and effort.
          # codex_review_model: gpt-5.5
        server:
          port: 18080 # behind the proxy
        codex:
          command: codex app-server
          additional_writable_roots:
            # shared caches
            - /srv/cache # Maven
            - /srv/old
          turn_sandbox_policy:
            type: workspaceWrite
            # needed for package downloads
            networkAccess: true
        trello_tools:
          enabled: false
          allow_writes: false
          # Opt in to let Codex file cards.
          follow_up_cards:
            enabled: false # ask before changing
            list_name: Inbox
        # end of settings
        ---
        # Body

        ---
        port: 18080
        """;

    private static final String LIST_NAME_AND_ADDED_WRITE_SETTINGS = """
            list_name: Inbox
          allow_comments: true
          allow_url_attachments: true
          allow_checklists: true
        """;

    @TempDir
    Path tempDir;

    @FunctionalInterface
    private interface SetupEdit {
        void apply(WorkflowConfigEditor editor, Path workflow) throws IOException;
    }

    private record EditCase(String description, SetupEdit edit, String expected) {
        @Override
        public String toString() {
            return description;
        }
    }

    private static List<EditCase> setupEdits() {
        return List.of(
                new EditCase(
                        "server port",
                        (editor, workflow) -> editor.updateServerPort(workflow, 18082),
                        COMMENTED_WORKFLOW.replace("port: 18080 #", "port: 18082 #")),
                new EditCase(
                        "unchanged server port",
                        (editor, workflow) -> editor.updateServerPort(workflow, 18080),
                        COMMENTED_WORKFLOW),
                new EditCase(
                        "review off",
                        (editor, workflow) -> editor.updateCodexReviewMaxRounds(workflow, 0),
                        COMMENTED_WORKFLOW.replace("max_rounds: 3 #", "max_rounds: 0 #")),
                new EditCase(
                        "review rounds above the hard limit",
                        (editor, workflow) -> editor.updateCodexReviewMaxRounds(workflow, 6),
                        COMMENTED_WORKFLOW
                                .replace("max_rounds: 3 #", "max_rounds: 6 #")
                                .replace("extended_max_rounds: 4", "extended_max_rounds: 6")),
                new EditCase(
                        "follow-up cards on",
                        (editor, workflow) -> editor.updateFollowUpCards(workflow, true),
                        COMMENTED_WORKFLOW
                                .replace("enabled: false\n  allow_writes: false", "enabled: true\n  allow_writes: true")
                                .replace("enabled: false # ask", "enabled: true # ask")
                                .replace("    list_name: Inbox\n", LIST_NAME_AND_ADDED_WRITE_SETTINGS)),
                new EditCase(
                        "Codex access",
                        (editor, workflow) -> editor.applyCodexAccess(
                                workflow, List.of(Path.of("/srv/cache"), Path.of("/srv/new")), false),
                        COMMENTED_WORKFLOW.replace("- /srv/old", "- \"/srv/new\"")),
                new EditCase(
                        "danger full access",
                        (editor, workflow) -> editor.applyCodexAccess(workflow, List.of(), true),
                        COMMENTED_WORKFLOW
                                .replace("type: workspaceWrite", "type: \"dangerFullAccess\"")
                                .replace("    networkAccess: true\n", "")));
    }

    @MethodSource("setupEdits")
    @ParameterizedTest(name = "{0}")
    void setupEditKeepsCommentsAndEveryOtherLine(EditCase edit) throws IOException {
        // given
        Path workflow = workflow(COMMENTED_WORKFLOW);

        // when
        edit.edit().apply(new WorkflowConfigEditor(), workflow);

        // then
        assertThat(workflow).content(StandardCharsets.UTF_8).isEqualTo(edit.expected());
    }

    @MethodSource("setupEdits")
    @ParameterizedTest(name = "{0}")
    void setupEditKeepsWindowsLineEndings(EditCase edit) throws IOException {
        // given
        Path workflow = workflow(COMMENTED_WORKFLOW.replace("\n", "\r\n"));

        // when
        edit.edit().apply(new WorkflowConfigEditor(), workflow);

        // then
        assertThat(workflow)
                .content(StandardCharsets.UTF_8)
                .isEqualTo(edit.expected().replace("\n", "\r\n"));
    }

    @Test
    void regenerationKeepsGeneratedCommentsAndTheCommentsOfTheKeptToolSettings() throws IOException {
        // given
        Path workflow = workflow(COMMENTED_WORKFLOW);
        String generated = """
            ---
            tracker:
              board_id: board-1
            # Generated note above the tools.
            trello_tools:
              enabled: true
              # Generated note inside the tools.
              allowed_move_list_names: [Done]
            # Generated note above the port.
            server:
              port: 18090
            ---
            Generated prompt
            """;

        // when
        String regenerated = WorkflowConfigEditor.preserveTrelloTools(
                workflow, generated, Set.of("board-1"), ignored -> Optional.empty());

        // then
        assertThat(regenerated).isEqualTo("""
            ---
            tracker:
              board_id: board-1
            # Generated note above the tools.
            trello_tools:
              enabled: false
              allow_writes: false
              # Opt in to let Codex file cards.
              follow_up_cards:
                enabled: false # ask before changing
                list_name: Inbox
            # Generated note above the port.
            server:
              port: 18090
            ---
            Generated prompt
            """);
    }

    @Test
    void editThatCannotKeepTheOtherSettingsLeavesTheFileUntouched() throws IOException {
        // given
        String content = """
            ---
            section_name: &section server # setup cannot find the section by its name
            *section :
              port: 18080
            ---
            # Body
            """;
        Path workflow = workflow(content);

        // when
        Throwable failure = catchThrowable(() -> new WorkflowConfigEditor().updateServerPort(workflow, 18082));

        // then
        assertThat(failure)
                .isInstanceOfSatisfying(
                        TrelloBoardSetupException.class,
                        setupFailure -> assertThat(setupFailure.code()).isEqualTo("setup_workflow_invalid"))
                .hasMessageContaining("server");
        assertThat(workflow).content(StandardCharsets.UTF_8).isEqualTo(content);
    }

    private Path workflow(String content) throws IOException {
        Path workflow = tempDir.resolve("WORKFLOW.md");
        Files.writeString(workflow, content);
        return workflow;
    }
}
