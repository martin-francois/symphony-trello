package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.InstallerScriptFixture.directoryLink;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class CardHelperProfileTest {
    @TempDir
    Path temporary;

    @Test
    void rejectsRequestStorageInsideReadOnlyLaunchPaths() throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        var paths = new LocalWorkerPaths(
                temporary.resolve("app"), config, temporary.resolve("workspaces"), temporary.resolve("app/state"));

        // when
        Throwable failure = catchThrowable(() -> CardHelperProfile.render(paths, paths.workspaceRoot(), Map.of()));

        // then
        assertThat(failure)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("outside protected configuration, credential and launch paths");
    }

    @ParameterizedTest
    @ValueSource(strings = {".", "state-card-requests", "state-card-requests/agent"})
    void rejectsWorkspaceThatCanWriteAnotherManifestsQueue(String relativeWorkspace) throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        var paths = new LocalWorkerPaths(
                temporary.resolve("app"), config, temporary.resolve("workspaces"), temporary.resolve("state"));
        Path workspace = temporary.resolve(relativeWorkspace);

        // when
        Throwable failure = catchThrowable(() -> CardHelperProfile.render(paths, workspace, Map.of()));

        // then
        assertThat(failure)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("outside shared card request storage and its ancestors");
    }

    @EnabledOnOs({OS.LINUX, OS.MAC})
    @Test
    void rejectsFutureRequestStorageBelowAnAliasedWorkspace() throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path alias = Files.createSymbolicLink(temporary.resolve("alias"), workspace);
        var paths =
                new LocalWorkerPaths(temporary.resolve("app"), config, workspace, alias.resolve("future/nested/state"));

        // when
        Throwable failure = catchThrowable(() -> CardHelperProfile.render(paths, workspace, Map.of()));

        // then
        assertThat(failure)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("outside shared card request storage and its ancestors");
    }

    @Test
    void protectsEveryConnectedCredentialSourceAndGrantsOnlyTheRequestDirectoryWrites() throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        Path source = Files.writeString(temporary.resolve("original.md"), "synthetic-token");
        Path secret = Files.writeString(temporary.resolve("key"), "synthetic-key");
        Path workflow = Files.writeString(config.resolve("WORKFLOW.md"), """
                ---
                tracker:
                  kind: trello
                  board_id: board-1
                  api_key: file:%s
                  api_token: synthetic-token
                ---
                Queue
                """.formatted(secret));
        Path env = temporary.resolve("custom.env");
        var paths = new LocalWorkerPaths(
                temporary.resolve("app"), config, temporary.resolve("workspaces"), temporary.resolve("state"));
        var board = new ConnectedBoard(
                "board-1",
                "board-1",
                "Queue",
                "https://trello.com/b/board-1",
                workflow,
                env,
                paths.workspaceRoot(),
                8080,
                false,
                List.of(),
                false,
                source);
        new ConnectedBoardRepository(paths.manifestPath()).save(new ConnectedBoardManifest(List.of(board)));
        var json = CardHelperProtocol.json();

        // when
        String profile = CardHelperProfile.render(paths, paths.workspaceRoot(), Map.of());

        // then
        assertThat(profile)
                .contains(
                        "default_permissions = ",
                        "extends = \":read-only\"",
                        json.writeValueAsString(paths.workspaceRoot().toString()) + " = \"write\"",
                        json.writeValueAsString(config.toString()) + " = \"deny\"",
                        json.writeValueAsString(secret.toString()) + " = \"deny\"",
                        json.writeValueAsString(env.toString()) + " = \"deny\"",
                        json.writeValueAsString(source.toString()) + " = \"deny\"",
                        json.writeValueAsString(
                                        CardHelperFiles.from(paths).requests().toString()) + " = \"write\"")
                .doesNotContain("synthetic-key", "synthetic-token", json.writeValueAsString(workflow.toString()));

        assertThat(profile)
                .contains(json.writeValueAsString(
                                paths.workspaceRoot().resolve(".codex").toString()) + " = \"read\"")
                .doesNotContain("\":workspace_roots\"", "\":tmpdir\"", "\":slash_tmp\"");
        CardHelperFiles files = CardHelperFiles.from(paths);
        assertThat(files.requests().startsWith(paths.stateHome()))
                .as("request writes do not reopen a descendant of protected state")
                .isFalse();
    }

    @Test
    void readsOnlyTheSelectedHelpersRepliesAndQueue() throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        var paths = new LocalWorkerPaths(
                temporary.resolve("app"), config, temporary.resolve("workspaces"), temporary.resolve("state"));
        CardHelperFiles selected = CardHelperFiles.from(paths);
        CardHelperFiles other = CardHelperFiles.from(paths.withManifestPath(temporary.resolve("other.json")));
        selected.initialize(config);
        other.initialize(config);

        // when
        String profile = CardHelperProfile.render(paths, paths.workspaceRoot(), Map.of());

        // then
        assertThat(profile)
                .contains(
                        rule(selected.replies(), "read"),
                        rule(selected.responses(), "read"),
                        rule(selected.requests(), "write"),
                        rule(selected.submissions(), "deny"),
                        rule(paths.stateHome(), "deny"),
                        rule(other.requests(), "deny"),
                        rule(other.submissions(), "deny"),
                        rule(other.replies(), "deny"))
                // A Codex sandbox reopens no readable path beneath a denied one.
                .doesNotContain(rule(PathNames.requireParent(selected.requests()), "deny"));
        assertThat(List.of(selected.replies(), selected.responses(), selected.ready(), selected.requests()))
                .as("files the client uses stay outside denied runtime state")
                .noneMatch(path -> path.startsWith(paths.stateHome()));
    }

    @ParameterizedTest
    @ValueSource(strings = {ConnectedBoardManifest.FILE_NAME, "custom.json"})
    void handsTheRealPathsOfALinkedConfigDirectoryToTheClient(String manifest) throws Exception {
        // given
        Path config = Files.createDirectory(temporary.toRealPath().resolve("config"));
        Path link = directoryLink(temporary.resolve("config-alias"), config);
        Path state = temporary.resolve("state");
        var alias = new LocalWorkerPaths(temporary.resolve("app"), link, temporary.resolve("workspaces"), state)
                .withManifestPath(link.resolve(manifest));
        var direct = new LocalWorkerPaths(alias.appHome(), config, alias.workspaceRoot(), state)
                .withManifestPath(config.resolve(manifest));
        CardHelperFiles files = CardHelperFiles.from(direct);

        // when
        String linked = CardHelperProfile.render(alias, alias.workspaceRoot(), Map.of());
        String unlinked = CardHelperProfile.render(direct, direct.workspaceRoot(), Map.of());

        // then
        assertThat(linked)
                .contains(
                        rule(files.replies(), "read"),
                        rule(files.requests(), "write"),
                        "[shell_environment_policy.set]\n",
                        "SYMPHONY_TRELLO_CONFIG_DIR = " + json(config),
                        "SYMPHONY_TRELLO_STATE_HOME = " + json(state));
        // An unneeded manifest variable would also select this manifest for other config directories.
        assertThat(linked.contains("SYMPHONY_TRELLO_MANIFEST = " + json(config.resolve(manifest))))
                .as("the profile names only a manifest that is not the default one:%n%s", linked)
                .isNotEqualTo(manifest.equals(ConnectedBoardManifest.FILE_NAME));
        assertThat(unlinked).doesNotContain("shell_environment_policy");
    }

    @EnabledOnOs(OS.WINDOWS)
    @Test
    void handsTheRealPathToTheClientWhenOnlyTheCaseDiffers() throws Exception {
        // given
        Path config = Files.createDirectory(temporary.toRealPath().resolve("Config"));
        var paths = new LocalWorkerPaths(
                temporary.resolve("app"),
                config.resolveSibling("config"),
                temporary.resolve("workspaces"),
                temporary.resolve("state"));

        // when
        String profile = CardHelperProfile.render(paths, paths.workspaceRoot(), Map.of());

        // then
        assertThat(profile).contains("SYMPHONY_TRELLO_CONFIG_DIR = " + json(config));
    }

    @Test
    void rejectsAnInstallationInsideDeniedRuntimeState() throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        var paths = new LocalWorkerPaths(
                temporary.resolve("state/app"), config, temporary.resolve("workspaces"), temporary.resolve("state"));

        // when
        Throwable failure = catchThrowable(() -> CardHelperProfile.render(paths, paths.workspaceRoot(), Map.of()));

        // then
        assertThat(failure)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("place the installation and its wrappers outside runtime state");
    }

    private static String rule(Path path, String access) throws IOException {
        return json(path) + " = \"" + access + "\"\n";
    }

    private static String json(Path path) {
        return CardHelperProtocol.json().writeValueAsString(path.toString());
    }
}
