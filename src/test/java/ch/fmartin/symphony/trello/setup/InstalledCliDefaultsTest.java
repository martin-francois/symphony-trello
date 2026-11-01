package ch.fmartin.symphony.trello.setup;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class InstalledCliDefaultsTest {
    private final Path fixtureHome =
            Path.of("test-installation").toAbsolutePath().normalize();
    private final Path configDir = fixtureHome.resolve("installed/config");
    private final Path workspaceRoot = fixtureHome.resolve("installed/workspaces");
    private final Path stateHome = fixtureHome.resolve("installed/state");
    private final Path appHome = fixtureHome.resolve("installed/app");

    @Test
    void addsInstalledDefaultsForLifecycleCommands() {
        // given
        InstalledCliDefaults.InstalledPaths paths = installedPaths();

        // when
        List<String> args = InstalledCliDefaults.apply(List.of("status"), paths);

        // then
        assertThat(args)
                .containsExactly(
                        "status",
                        "--config-dir",
                        configDir.toString(),
                        "--workspace-root",
                        workspaceRoot.toString(),
                        "--state-home",
                        stateHome.toString(),
                        "--app-home",
                        appHome.toString());
    }

    @Test
    void addsOnlyTheInstalledConfigDirForWorkflowMigration() {
        // given
        InstalledCliDefaults.InstalledPaths paths = installedPaths();

        // when
        List<String> installed = InstalledCliDefaults.apply(List.of("migrate-workflows", "--dry-run"), paths);
        List<String> explicit =
                InstalledCliDefaults.apply(List.of("migrate-workflows", "--config-dir", "/tmp/other-config"), paths);

        // then
        assertThat(installed).containsExactly("migrate-workflows", "--config-dir", configDir.toString(), "--dry-run");
        assertThat(explicit).containsExactly("migrate-workflows", "--config-dir", "/tmp/other-config");
    }

    @Test
    void addsTheInstalledConfigDirAfterTheCardSubcommand() {
        // given
        InstalledCliDefaults.InstalledPaths paths = installedPaths();

        // when
        List<String> installed = InstalledCliDefaults.apply(List.of("card", "move", "abc12345", "--to", "Done"), paths);
        List<String> explicit =
                InstalledCliDefaults.apply(List.of("card", "list", "--config-dir", "/tmp/other-config"), paths);
        List<String> help = InstalledCliDefaults.apply(List.of("card", "--help"), paths);

        // then
        assertThat(installed)
                .containsExactly(
                        "card",
                        "move",
                        "--config-dir",
                        configDir.toString(),
                        "--state-home",
                        stateHome.toString(),
                        "abc12345",
                        "--to",
                        "Done");
        assertThat(explicit).containsExactly("card", "list", "--config-dir", "/tmp/other-config");
        assertThat(help).containsExactly("card", "--help");
    }

    @Test
    void telemetryCommandsReceiveTheInstalledStateHome() {
        // given
        InstalledCliDefaults.InstalledPaths paths = installedPaths();

        // when
        List<String> args = InstalledCliDefaults.apply(List.of("telemetry", "status"), paths);

        // then
        assertThat(args)
                .containsExactly(
                        "telemetry",
                        "--config-dir",
                        configDir.toString(),
                        "--workspace-root",
                        workspaceRoot.toString(),
                        "--state-home",
                        stateHome.toString(),
                        "--app-home",
                        appHome.toString(),
                        "status");
    }

    @ParameterizedTest
    @ValueSource(strings = {"diagnostics", "setup-local"})
    void derivesIsolatedLifecycleDefaultsFromExplicitConfigDir(String command) {
        // given
        InstalledCliDefaults.InstalledPaths paths = installedPaths();
        Path isolatedConfigDir = fixtureHome.resolve("isolated-config");

        // when
        List<String> args =
                InstalledCliDefaults.apply(List.of(command, "--config-dir", isolatedConfigDir.toString()), paths);

        // then
        assertThat(args)
                .containsSubsequence(
                        "--workspace-root",
                        isolatedConfigDir.resolveSibling("workspaces").toString());
        assertThat(args).containsSubsequence("--config-dir", isolatedConfigDir.toString());
        if ("diagnostics".equals(command)) {
            assertThat(args)
                    .containsExactly(
                            command,
                            "--workspace-root",
                            isolatedConfigDir.resolveSibling("workspaces").toString(),
                            "--state-home",
                            isolatedConfigDir.resolveSibling("state").toString(),
                            "--app-home",
                            appHome.toString(),
                            "--config-dir",
                            isolatedConfigDir.toString());
        }
    }

    @Test
    void environmentOverridesWinOverIsolatedLifecycleDefaults() {
        // given
        Path environmentWorkspaceRoot = fixtureHome.resolve("environment-workspaces");
        Path environmentStateHome = fixtureHome.resolve("environment-state");
        var paths = new InstalledCliDefaults.InstalledPaths(
                Optional.of(configDir.toString()),
                Optional.of(environmentWorkspaceRoot.toString()),
                Optional.of(environmentStateHome.toString()),
                Optional.of(appHome.toString()),
                Optional.of(configDir.toString()),
                Optional.of(workspaceRoot.toString()),
                Optional.of(stateHome.toString()));

        // when
        List<String> args = InstalledCliDefaults.apply(List.of("status", "--config-dir", "/tmp/other-config"), paths);

        // then
        assertThat(args)
                .containsExactly(
                        "status",
                        "--workspace-root",
                        environmentWorkspaceRoot.toString(),
                        "--state-home",
                        environmentStateHome.toString(),
                        "--app-home",
                        appHome.toString(),
                        "--config-dir",
                        "/tmp/other-config");
    }

    @Test
    void setupLocalLifecycleSubcommandsDoNotReceiveWorkspaceRootDefaults() {
        // given
        InstalledCliDefaults.InstalledPaths paths = installedPaths();

        // when
        List<String> args = InstalledCliDefaults.apply(List.of("setup-local", "check"), paths);

        // then
        assertThat(args).containsExactly("setup-local", "--config-dir", configDir.toString(), "check");
    }

    @Test
    void setupLocalSetupReceivesWorkspaceRootAndStateHomeDefaults() {
        // given
        InstalledCliDefaults.InstalledPaths paths = installedPaths();

        // when
        List<String> args = InstalledCliDefaults.apply(List.of("setup-local", "--board", "SYNTH001"), paths);

        // then
        assertThat(args)
                .containsExactly(
                        "setup-local",
                        "--config-dir",
                        configDir.toString(),
                        "--workspace-root",
                        workspaceRoot.toString(),
                        "--state-home",
                        stateHome.toString(),
                        "--board",
                        "SYNTH001");
    }

    @ParameterizedTest
    @ValueSource(strings = {"setup-local", "logs", "start"})
    void explicitInstalledConfigDirKeepsInstalledRoots(String command) {
        // given
        InstalledCliDefaults.InstalledPaths paths = installedPaths();

        // when
        List<String> args = InstalledCliDefaults.apply(List.of(command, "--config-dir", configDir.toString()), paths);

        // then
        assertThat(args)
                .containsSequence("--workspace-root", workspaceRoot.toString())
                .containsSequence("--state-home", stateHome.toString());
    }

    @DisabledOnOs(OS.WINDOWS)
    @Test
    void symlinkToInstalledConfigKeepsTheInstalledStateHome(@TempDir Path root) throws IOException {
        // given
        Path config = Files.createDirectory(root.resolve("config"));
        Path alias = Files.createSymbolicLink(root.resolve("alias"), config);
        var paths = InstalledCliDefaults.InstalledPaths.from(
                Map.of(SetupEnvironmentVariables.STATE_HOME_ENV, stateHome.toString()),
                Map.of(
                        InstalledCliDefaults.INSTALLED_CONFIG_DIR_PROPERTY, config.toString(),
                        InstalledCliDefaults.INSTALLED_STATE_HOME_PROPERTY, stateHome.toString()));

        // when
        List<String> args = InstalledCliDefaults.apply(List.of("logs", "--config-dir", alias.toString()), paths);

        // then
        assertThat(args).containsSequence("--state-home", stateHome.toString());
    }

    @Test
    void derivesIsolatedSetupLocalDefaultsFromExplicitConfigDir() {
        // given
        InstalledCliDefaults.InstalledPaths paths = installedPaths();
        Path isolatedConfigDir = fixtureHome.resolve("isolated-config");

        // when
        List<String> args =
                InstalledCliDefaults.apply(List.of("setup-local", "--config-dir", isolatedConfigDir.toString()), paths);

        // then
        assertThat(args)
                .containsExactly(
                        "setup-local",
                        "--workspace-root",
                        isolatedConfigDir.resolveSibling("workspaces").toString(),
                        "--state-home",
                        isolatedConfigDir.resolveSibling("state").toString(),
                        "--config-dir",
                        isolatedConfigDir.toString());
    }

    @Test
    void environmentConfigOverrideDoesNotMasqueradeAsInstalledConfigDir() {
        // given
        Path customConfigDir = fixtureHome.resolve("environment-config");
        Map<String, String> environment = Map.of(
                "SYMPHONY_TRELLO_CONFIG_DIR",
                customConfigDir.toString(),
                "SYMPHONY_TRELLO_WORKSPACE_ROOT",
                workspaceRoot.toString(),
                "SYMPHONY_TRELLO_STATE_HOME",
                stateHome.toString());
        InstalledCliDefaults.InstalledPaths paths = InstalledCliDefaults.InstalledPaths.from(
                environment,
                Map.of(
                        InstalledCliDefaults.INSTALLED_CONFIG_DIR_PROPERTY,
                        configDir.toString(),
                        InstalledCliDefaults.INSTALLED_WORKSPACE_ROOT_PROPERTY,
                        workspaceRoot.toString(),
                        InstalledCliDefaults.INSTALLED_STATE_HOME_PROPERTY,
                        stateHome.toString(),
                        InstalledCliDefaults.INSTALLED_APP_HOME_PROPERTY,
                        appHome.toString()));

        // when
        List<String> args = InstalledCliDefaults.apply(List.of("setup-local"), paths);

        // then
        assertThat(args)
                .containsExactly(
                        "setup-local",
                        "--config-dir",
                        customConfigDir.toString(),
                        "--workspace-root",
                        customConfigDir.resolveSibling("workspaces").toString(),
                        "--state-home",
                        customConfigDir.resolveSibling("state").toString());
    }

    @Test
    void boardSetupReceivesWorkspaceRootAndInstalledManifestDefaults() {
        // given
        InstalledCliDefaults.InstalledPaths paths = installedPaths();

        // when
        List<String> args = InstalledCliDefaults.apply(List.of("new-board", "--name", "Synthetic Board"), paths);

        // then
        assertThat(args)
                .containsExactly(
                        "new-board",
                        "--workspace-root",
                        workspaceRoot.toString(),
                        "--manifest",
                        configDir.resolve(ConnectedBoardManifest.FILE_NAME).toString(),
                        "--name",
                        "Synthetic Board");
    }

    @Test
    void boardSetupKeepsExplicitManifestOption() {
        // given
        InstalledCliDefaults.InstalledPaths paths = installedPaths();

        // when
        List<String> args = InstalledCliDefaults.apply(
                List.of("import-board", "--board", "SYNTH001", "--manifest", "/tmp/custom-manifest.json"), paths);

        // then
        assertThat(args)
                .containsExactly(
                        "import-board",
                        "--workspace-root",
                        workspaceRoot.toString(),
                        "--board",
                        "SYNTH001",
                        "--manifest",
                        "/tmp/custom-manifest.json");
    }

    @Test
    void reportsUserStateHomeOverrideWhenEnvironmentDiffersFromInstalledDefault() {
        // given
        Map<String, String> environment =
                Map.of("SYMPHONY_TRELLO_STATE_HOME", "/tmp/state", "SYMPHONY_TRELLO_CONFIG_DIR", configDir.toString());
        InstalledCliDefaults.InstalledPaths paths = InstalledCliDefaults.InstalledPaths.from(
                environment, Map.of(InstalledCliDefaults.INSTALLED_STATE_HOME_PROPERTY, stateHome.toString()));

        // when
        boolean userOverride = paths.stateHomeFromUserEnvironment();

        // then
        assertThat(userOverride)
                .as("the user environment overrides the installed state-home default")
                .isTrue();
    }

    private InstalledCliDefaults.InstalledPaths installedPaths() {
        return new InstalledCliDefaults.InstalledPaths(
                Optional.of(configDir.toString()),
                Optional.of(workspaceRoot.toString()),
                Optional.of(stateHome.toString()),
                Optional.of(appHome.toString()),
                Optional.of(configDir.toString()),
                Optional.of(workspaceRoot.toString()),
                Optional.of(stateHome.toString()));
    }
}
