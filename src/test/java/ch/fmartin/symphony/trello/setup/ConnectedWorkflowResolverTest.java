package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.TextCharacterMatchers.RIGHT_TO_LEFT_OVERRIDE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ch.fmartin.symphony.trello.config.ConfigResolver;
import ch.fmartin.symphony.trello.process.ProcessEnvironment;
import ch.fmartin.symphony.trello.workflow.WorkflowDefinition;
import ch.fmartin.symphony.trello.workflow.WorkflowLoader;
import ch.fmartin.symphony.trello.workspace.HookRunner;
import ch.fmartin.symphony.trello.workspace.WorkspaceManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class ConnectedWorkflowResolverTest {
    @TempDir
    Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {ConnectedBoardManifest.FILE_NAME, "custom-boards.json"})
    void runtimeRequiresRegistrationAndProtectsInstallationSources(String manifestName) throws Exception {
        // given
        Path configDir = Files.createDirectory(temporary.resolve("config"));
        Path source = temporary.resolve("source.md");
        Path managed = configDir.resolve("WORKFLOW.queue.md");
        Path dotenv = temporary.resolve("credentials.env");
        var board = new ConnectedBoard(
                "board-1",
                "board-1",
                "Queue",
                "https://trello.com/b/board-1",
                managed,
                dotenv,
                temporary.resolve("workspaces"),
                8080,
                false,
                List.of(),
                false,
                source);
        Path manifest = configDir.resolve(manifestName);
        var repository = new ConnectedBoardRepository(manifest);
        repository.save(new ConnectedBoardManifest(List.of(board)));
        var resolver = new ConnectedWorkflowResolver(Map.of(
                "SYMPHONY_TRELLO_CONFIG_DIR", configDir.toString(), "SYMPHONY_TRELLO_MANIFEST", manifest.toString()));
        var definition = definition(managed);
        var configResolver = new ConfigResolver(name -> Optional.empty());

        // when
        var config = resolver.resolveRuntime(definition, configResolver);
        repository.save(new ConnectedBoardManifest(List.of()));

        // then
        assertThat(config.credentialSources().files())
                .contains(
                        configDir,
                        managed,
                        source,
                        dotenv,
                        temporary.resolve("state"),
                        temporary.resolve("state-card-requests"));
        assertThatThrownBy(() -> resolver.resolveRuntime(definition, configResolver))
                .isInstanceOf(TrelloBoardSetupException.class)
                .hasMessageContaining("start --workflow PATH");
    }

    @Test
    void runtimeProtectsEveryConnectedBoardsCredentialSources() throws Exception {
        // given
        Path configDir = Files.createDirectory(temporary.resolve("config"));
        Path otherSecret = Files.writeString(temporary.resolve("other-key"), "synthetic-other-key");
        Path otherEnv = Files.writeString(temporary.resolve("other.env"), "OTHER_TOKEN=synthetic-other-token\n");
        Path otherSource = temporary.resolve("other-source.md");
        Path otherManaged = Files.writeString(configDir.resolve("WORKFLOW.other.md"), """
                ---
                tracker:
                  kind: trello
                  board_id: board-2
                  api_key: file:%s
                  api_token: $OTHER_TOKEN
                ---
                Other
                """.formatted(otherSecret));
        Path managed = configDir.resolve("WORKFLOW.queue.md");
        new ConnectedBoardRepository(configDir.resolve(ConnectedBoardManifest.FILE_NAME))
                .save(new ConnectedBoardManifest(List.of(
                        board("board-1", managed, temporary.resolve("credentials.env"), null),
                        board("board-2", otherManaged, otherEnv, otherSource))));
        var resolver = new ConnectedWorkflowResolver(Map.of("SYMPHONY_TRELLO_CONFIG_DIR", configDir.toString()));
        var builder = new ProcessBuilder();
        builder.environment().put("OTHER_TOKEN", "synthetic-other-token");

        // when
        var config = resolver.resolveRuntime(definition(managed), new ConfigResolver(name -> Optional.empty()));
        ProcessEnvironment.removeSecrets(builder, config);

        // then
        assertThat(config.credentialSources().files()).contains(otherEnv, otherSecret, otherSource, otherManaged);
        assertThat(config.credentialSources().environmentVariables()).contains("OTHER_TOKEN");
        assertThat(builder.environment()).doesNotContainKey("OTHER_TOKEN");
    }

    @Test
    void unresolvableConnectedBoardFailsTheWorkerClosed() throws Exception {
        // given
        Path configDir = Files.createDirectory(temporary.resolve("config"));
        Path managed = configDir.resolve("WORKFLOW.queue.md");
        new ConnectedBoardRepository(configDir.resolve(ConnectedBoardManifest.FILE_NAME))
                .save(new ConnectedBoardManifest(List.of(
                        board("board-1", managed, temporary.resolve("credentials.env"), null),
                        board(
                                "board-2" + RIGHT_TO_LEFT_OVERRIDE,
                                configDir.resolve("WORKFLOW.missing.md"),
                                temporary.resolve("other.env"),
                                null))));
        var resolver = new ConnectedWorkflowResolver(Map.of("SYMPHONY_TRELLO_CONFIG_DIR", configDir.toString()));

        // when
        Throwable thrown = catchThrowable(
                () -> resolver.resolveRuntime(definition(managed), new ConfigResolver(name -> Optional.empty())));

        // then
        assertThat(thrown)
                .isInstanceOfSatisfying(
                        TrelloBoardSetupException.class,
                        failure -> assertThat(failure.code()).isEqualTo("setup_workflow_invalid"))
                .hasMessageContaining(
                        "(board-2\\u202E, ",
                        configDir.resolve("WORKFLOW.missing.md").toString(),
                        "disconnect");
    }

    @Test
    void sessionProtectionCoversBoardsConnectedAfterTheWorkerLoaded() throws Exception {
        // given
        Path configDir = Files.createDirectory(temporary.resolve("config"));
        Path managed = configDir.resolve("WORKFLOW.queue.md");
        var repository = new ConnectedBoardRepository(configDir.resolve(ConnectedBoardManifest.FILE_NAME));
        ConnectedBoard first = board("board-1", managed, temporary.resolve("credentials.env"), null);
        repository.save(new ConnectedBoardManifest(List.of(first)));
        var resolver = new ConnectedWorkflowResolver(Map.of("SYMPHONY_TRELLO_CONFIG_DIR", configDir.toString()));
        var loaded = resolver.resolveRuntime(definition(managed), new ConfigResolver(name -> Optional.empty()));
        Path otherEnv = Files.writeString(temporary.resolve("other.env"), "OTHER_TOKEN=synthetic-other-token\n");
        Path otherManaged = Files.writeString(configDir.resolve("WORKFLOW.other.md"), """
                ---
                tracker:
                  kind: trello
                  board_id: board-2
                  api_key: synthetic-other-key
                  api_token: $OTHER_TOKEN
                ---
                Other
                """);
        repository.save(new ConnectedBoardManifest(List.of(first, board("board-2", otherManaged, otherEnv, null))));

        // when
        var session = resolver.protectSession(loaded);

        // then
        assertThat(loaded.credentialSources().files()).doesNotContain(otherEnv);
        assertThat(session.credentialSources().files()).contains(otherEnv, otherManaged);
        assertThat(session.credentialSources().environmentVariables()).contains("OTHER_TOKEN");
    }

    @Test
    void sessionDropsVariablesThatCopyAnotherBoardsCredentialsWithoutKeepingTheValues() throws Exception {
        // given
        Path configDir = Files.createDirectory(temporary.resolve("config"));
        Path managed = configDir.resolve("WORKFLOW.queue.md");
        Path otherManaged = Files.writeString(configDir.resolve("WORKFLOW.other.md"), """
                ---
                tracker:
                  kind: trello
                  board_id: board-2
                  api_key: synthetic-other-key
                  api_token: $OTHER_TOKEN
                ---
                Other
                """);
        Path otherEnv = Files.writeString(temporary.resolve("other.env"), "OTHER_TOKEN=synthetic-other-token\n");
        new ConnectedBoardRepository(configDir.resolve(ConnectedBoardManifest.FILE_NAME))
                .save(new ConnectedBoardManifest(List.of(
                        board("board-1", managed, temporary.resolve("credentials.env"), null),
                        board("board-2", otherManaged, otherEnv, null))));
        Map<String, String> workerEnvironment = Map.of(
                "SYMPHONY_TRELLO_CONFIG_DIR",
                configDir.toString(),
                "OTHER_BOARD_TOKEN_COPY",
                "synthetic-other-token",
                "OTHER_BOARD_URL",
                "https://example.invalid/?key=synthetic-other-key",
                "EDITOR",
                "vi");
        var resolver = new ConnectedWorkflowResolver(workerEnvironment);
        var loaded = resolver.resolveRuntime(definition(managed), new ConfigResolver(name -> Optional.empty()));
        var child = new ProcessBuilder();
        child.environment().clear();
        child.environment().putAll(workerEnvironment);

        // when
        var session = resolver.protectSession(loaded);
        ProcessEnvironment.removeSecrets(child, session);

        // then
        assertThat(child.environment()).containsOnlyKeys("SYMPHONY_TRELLO_CONFIG_DIR", "EDITOR");
        assertThat(session.toString()).doesNotContain("synthetic-other");
    }

    @Test
    void sessionDropsVariablesThatCopyTheWorkersOwnRotatedToken() throws Exception {
        // given
        Path configDir = Files.createDirectory(temporary.resolve("config"));
        Path tokenFile = Files.writeString(temporary.resolve("token.txt"), "synthetic-first-token");
        Path managed = Files.writeString(configDir.resolve("WORKFLOW.queue.md"), """
                ---
                tracker:
                  kind: trello
                  board_id: board-1
                  api_key: synthetic-key
                  api_token: file:%s
                ---
                Queue
                """.formatted(tokenFile));
        new ConnectedBoardRepository(configDir.resolve(ConnectedBoardManifest.FILE_NAME))
                .save(new ConnectedBoardManifest(
                        List.of(board("board-1", managed, temporary.resolve("credentials.env"), null))));
        Map<String, String> workerEnvironment =
                Map.of("SYMPHONY_TRELLO_CONFIG_DIR", configDir.toString(), "TOKEN_COPY", "synthetic-second-token");
        var resolver = new ConnectedWorkflowResolver(workerEnvironment);
        var loaded = resolver.resolveRuntime(
                new WorkflowLoader().load(managed), new ConfigResolver(name -> Optional.empty()));
        Files.writeString(tokenFile, "synthetic-second-token");
        var child = new ProcessBuilder();
        child.environment().clear();
        child.environment().putAll(workerEnvironment);

        // when
        ProcessEnvironment.removeSecrets(child, resolver.protectSession(loaded));

        // then
        assertThat(loaded.tracker().apiToken()).isEqualTo("synthetic-first-token");
        assertThat(child.environment()).containsOnlyKeys("SYMPHONY_TRELLO_CONFIG_DIR");
    }

    @Test
    void removalHookDropsVariablesOfALateBoardAndAnUnresolvableBoardDoesNotBlockCleanup() throws Exception {
        // given
        String inherited = System.getenv("HOME");
        assumeTrue(inherited != null, "HOME provides an inherited variable for this process test");
        Path configDir = Files.createDirectory(temporary.resolve("config"));
        Path managed = configDir.resolve("WORKFLOW.queue.md");
        Path env = temporary.resolve("credentials.env");
        var repository = new ConnectedBoardRepository(configDir.resolve(ConnectedBoardManifest.FILE_NAME));
        ConnectedBoard first = board("board-1", managed, env, null);
        repository.save(new ConnectedBoardManifest(List.of(first)));
        var resolver = new ConnectedWorkflowResolver(
                Map.of("SYMPHONY_TRELLO_CONFIG_DIR", configDir.toString(), "HOME", inherited));
        Path observed = temporary.resolve("observed.txt");
        Path workspaces = temporary.resolve("workspaces");
        var loaded = resolver.resolveRuntime(
                definition(
                        managed,
                        Map.of(
                                "workspace",
                                Map.of("root", workspaces.toString()),
                                "hooks",
                                Map.of("before_remove", "printf '%s' \"${HOME-unset}\" > ../../observed.txt"))),
                new ConfigResolver(name -> Optional.empty()));
        Path lateManaged = Files.writeString(configDir.resolve("WORKFLOW.late.md"), """
                ---
                tracker:
                  kind: trello
                  board_id: board-3
                  api_key: synthetic-late-key
                  api_token: $HOME
                ---
                Late
                """);
        repository.save(new ConnectedBoardManifest(List.of(
                first,
                board("board-2", configDir.resolve("WORKFLOW.missing.md"), env, null),
                board("board-3", lateManaged, env, null))));
        Path workspace = Files.createDirectories(workspaces.resolve("TRELLO-abc"));

        // when
        new WorkspaceManager(new HookRunner(resolver)).removeForIdentifierIfPresent("TRELLO-abc", loaded);

        // then
        assertThat(observed).hasContent("unset");
        assertThat(workspace).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void hookKeepsTheResolvedSourcesWhenTheInstallationIsUnreadable(boolean configDirReplaced) throws Exception {
        // given
        Path configDir = Files.createDirectory(temporary.resolve("config"));
        Path managed = configDir.resolve("WORKFLOW.queue.md");
        Path manifest = configDir.resolve(ConnectedBoardManifest.FILE_NAME);
        new ConnectedBoardRepository(manifest)
                .save(new ConnectedBoardManifest(
                        List.of(board("board-1", managed, temporary.resolve("credentials.env"), null))));
        var resolver = new ConnectedWorkflowResolver(Map.of("SYMPHONY_TRELLO_CONFIG_DIR", configDir.toString()));
        var loaded = resolver.resolveRuntime(definition(managed), new ConfigResolver(name -> Optional.empty()));
        if (configDirReplaced) {
            Files.delete(manifest);
            Files.delete(configDir);
            Files.writeString(configDir, "a file where the config directory was");
        } else {
            Files.writeString(manifest, "{ not json");
        }

        // when
        var hookConfig = resolver.protectHook(loaded);

        // then
        assertThat(hookConfig).isEqualTo(loaded);
    }

    @Test
    void sessionFindsTheWorkersOwnBoardTheSameWayAsTheLoad() throws Exception {
        // given
        Path configDir = Files.createDirectory(temporary.resolve("config"));
        Path managed = configDir.resolve("WORKFLOW.queue.md");
        Path env = temporary.resolve("credentials.env");
        var repository = new ConnectedBoardRepository(configDir.resolve(ConnectedBoardManifest.FILE_NAME));
        repository.save(new ConnectedBoardManifest(List.of(board("board-1", managed, env, null))));
        var resolver = new ConnectedWorkflowResolver(Map.of("SYMPHONY_TRELLO_CONFIG_DIR", configDir.toString()));
        var configResolver = new ConfigResolver(name -> Optional.empty());
        var loaded = resolver.resolveRuntime(definition(managed), configResolver);
        // The running workflow is now only the source of another managed copy.
        repository.save(new ConnectedBoardManifest(
                List.of(board("board-1", configDir.resolve("WORKFLOW.copy.md"), env, managed))));

        // when
        Throwable loadFailure = catchThrowable(() -> resolver.resolveRuntime(definition(managed), configResolver));
        Throwable sessionFailure = catchThrowable(() -> resolver.protectSession(loaded));

        // then
        assertThat(sessionFailure).isInstanceOf(TrelloBoardSetupException.class).hasMessage(loadFailure.getMessage());
    }

    @Test
    void sourceAliasSelectsManagedMetadataEvenWhenNeitherFileExists() {
        // given
        Path managed = temporary.resolve("config/WORKFLOW.queue.md");
        Path source = temporary.resolve("source/WORKFLOW.md");
        var board = new ConnectedBoard(
                "board-1",
                "board-1",
                "Queue",
                "https://trello.com/b/board-1",
                managed,
                temporary.resolve("missing.env"),
                temporary.resolve("workspaces"),
                8080,
                false,
                List.of(),
                false,
                source);
        var manifest = new ConnectedBoardManifest(List.of(board));

        // when
        ConnectedBoard result =
                ConnectedWorkflowResolver.select(manifest, Optional.empty(), Optional.of(source), "stop");

        // then
        assertThat(result).isEqualTo(board);
        assertThat(result.workflowPath()).isEqualTo(managed).doesNotExist();
    }

    @Test
    void unregisteredSourceGetsAConnectionInstructionWithoutReadingItsContents() throws Exception {
        // given
        Path source = temporary.resolve("untrusted.md");
        Files.writeString(source, "private invalid YAML");

        // when
        Throwable thrown = catchThrowable(() -> ConnectedWorkflowResolver.select(
                new ConnectedBoardManifest(List.of()), Optional.empty(), Optional.of(source), "card list"));

        // then
        assertThat(thrown)
                .isInstanceOf(TrelloBoardSetupException.class)
                .hasMessageContaining("start --workflow PATH", "trusted terminal")
                .hasMessageNotContaining("private");
    }

    @Test
    void managedSnapshotResolvesRelativePathsAtItsSourceDirectory() throws Exception {
        // given
        Path source = Files.createDirectory(temporary.resolve("source"));
        Files.writeString(source.resolve("key"), "synthetic-key");
        Path managed = temporary.resolve("config/WORKFLOW.queue.md");
        var workflow = new WorkflowDefinition(
                managed,
                Map.of(
                        "tracker",
                        Map.of(
                                "kind",
                                "trello",
                                "board_id",
                                "board-1",
                                "api_key",
                                "file:key",
                                "api_token",
                                "synthetic-token"),
                        "workspace",
                        Map.of("root", "workspaces"),
                        "repository",
                        Map.of("default_path", "repository"),
                        "codex",
                        Map.of("additional_writable_roots", List.of("extra"))),
                "Queue");

        // when
        var config = new ConfigResolver(name -> Optional.empty()).resolve(workflow, source);

        // then
        assertThat(config.workflowPath()).isEqualTo(managed);
        assertThat(config.tracker().apiKey()).isEqualTo("synthetic-key");
        assertThat(config.workspace().root()).isEqualTo(source.resolve("workspaces"));
        assertThat(config.repository().defaultPath()).isEqualTo(source.resolve("repository"));
        assertThat(config.codex().additionalWritableRoots()).containsExactly(source.resolve("extra"));
    }

    private static ConnectedBoard board(String boardId, Path managed, Path env, @Nullable Path source) {
        return new ConnectedBoard(
                boardId,
                boardId,
                "Board " + boardId,
                "https://trello.com/b/" + boardId,
                managed,
                env,
                managed.getParent().resolveSibling("workspaces"),
                8080,
                false,
                List.of(),
                false,
                source);
    }

    private static WorkflowDefinition definition(Path managed) {
        return definition(managed, Map.of());
    }

    private static WorkflowDefinition definition(Path managed, Map<String, Object> settings) {
        Map<String, Object> frontMatter = new HashMap<>(settings);
        frontMatter.put(
                "tracker",
                Map.of(
                        "kind",
                        "trello",
                        "board_id",
                        "board-1",
                        "api_key",
                        "synthetic-key",
                        "api_token",
                        "synthetic-token"));
        return new WorkflowDefinition(managed, frontMatter, "");
    }
}
