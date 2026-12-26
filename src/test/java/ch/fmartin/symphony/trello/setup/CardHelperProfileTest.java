package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.InstallerScriptFixture.directoryLink;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import ch.fmartin.symphony.trello.testsupport.CliRunResult;
import ch.fmartin.symphony.trello.testsupport.CodexSandbox;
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
import org.junit.jupiter.params.provider.CsvSource;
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

    @EnabledOnOs({OS.LINUX, OS.MAC})
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void linkedPathsGetRulesThatThePlatformCanEnforce(boolean linux) throws Exception {
        // given
        LinkedInstallation installation = linkedInstallation();
        LocalWorkerPaths paths = installation.paths();
        CardHelperFiles files = CardHelperFiles.from(paths);

        // when
        String profile = CardHelperProfile.render(paths, installation.workspace(), Map.of(), linux);

        // then
        Path real = installation.root().resolve("real");
        assertThat(profile)
                .contains(
                        rule(real.resolve("config"), "deny"),
                        rule(real.resolve("state"), "deny"),
                        rule(real.resolve("app"), "read"),
                        rule(
                                real.resolve(
                                        "state-card-requests/" + files.replies().getFileName()),
                                "read"),
                        rule(
                                real.resolve("state-card-requests/"
                                        + files.requests().getFileName()),
                                "write"),
                        rule(installation.workspace().resolve(".git"), "read"));
        assertThat(List.of(
                        profile.contains(rule(paths.configDir(), "deny")),
                        profile.contains(rule(paths.stateHome(), "deny")),
                        profile.contains(rule(paths.appHome(), "read")),
                        profile.contains(rule(files.replies(), "read"))))
                .as("rules at a link exist only where the sandbox can enforce them")
                .containsOnly(!linux);
    }

    @CsvSource({
        "true,config-link,cannot generate card profile: a link to a protected",
        "false,config-link,cannot generate card profile: a link to a protected",
        "true,.agents,cannot generate card profile: .git"
    })
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @ParameterizedTest
    void rejectsALinkThatTheAgentCouldReplace(boolean linux, String name, String message) throws Exception {
        // given
        Path config = Files.createDirectory(temporary.resolve("config"));
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path link = Files.createSymbolicLink(workspace.resolve(name), config);
        var paths = new LocalWorkerPaths(
                temporary.resolve("app"),
                name.startsWith(".") ? config : link,
                temporary.resolve("workspaces"),
                temporary.resolve("state"));

        // when
        Throwable failure = catchThrowable(() -> CardHelperProfile.render(paths, workspace, Map.of(), linux));

        // then
        assertThat(failure).isInstanceOf(IOException.class).hasMessageStartingWith(message);
    }

    @EnabledOnOs(OS.LINUX)
    @Test
    void installedCodexStartsWithTheProfileOfALinkedInstallation() throws Exception {
        // given
        LinkedInstallation installation = linkedInstallation();
        CardHelperFiles files = CardHelperFiles.from(installation.paths());
        files.initialize(installation.paths().configDir());
        Files.writeString(files.ready(), "ready");
        String profile = CardHelperProfile.render(installation.paths(), installation.workspace(), Map.of());
        String script = """
                cat ../config-link/.env ../real/config/.env ../parent-link/state/worker.log
                echo changed > ../parent-link/app/launcher
                echo changed > .git/config
                cat "$1"/ready.json
                echo "$SYMPHONY_TRELLO_CONFIG_DIR" > result
                """.replace("$1", files.replies().toString());

        // when
        CliRunResult result = CodexSandbox.run(
                profile, "symphony-cards-" + files.root().getFileName(), installation.workspace(), script);

        // then
        assertThat(result.exitCode()).as(result.stderr()).isZero();
        assertThat(result.stdout()).isEqualTo("ready");
        assertThat(installation.workspace().resolve("result"))
                .hasContent(installation.root().resolve("real/config").toString());
        assertThat(installation.root().resolve("real/app/launcher")).hasContent("trusted");
        assertThat(installation.workspace().resolve(".git")).isEmptyDirectory();
    }

    private record LinkedInstallation(Path root, LocalWorkerPaths paths, Path workspace) {}

    /// The config directory is a link and everything else is below a linked parent directory.
    private LinkedInstallation linkedInstallation() throws IOException {
        Path root = temporary.toRealPath();
        Path config = Files.createDirectories(root.resolve("real/config"));
        Files.writeString(config.resolve(".env"), "synthetic-secret");
        Files.writeString(Files.createDirectory(root.resolve("real/app")).resolve("launcher"), "trusted");
        Files.writeString(Files.createDirectory(root.resolve("real/state")).resolve("worker.log"), "synthetic-log");
        Path workspace = Files.createDirectories(root.resolve("workspace/.git")).getParent();
        Path parent = Files.createSymbolicLink(root.resolve("parent-link"), root.resolve("real"));
        var paths = new LocalWorkerPaths(
                parent.resolve("app"),
                Files.createSymbolicLink(root.resolve("config-link"), config),
                root.resolve("workspaces"),
                parent.resolve("state"));
        return new LinkedInstallation(root, paths, workspace);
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
