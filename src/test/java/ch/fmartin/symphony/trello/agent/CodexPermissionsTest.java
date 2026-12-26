package ch.fmartin.symphony.trello.agent;

import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import ch.fmartin.symphony.trello.config.ConfigException;
import ch.fmartin.symphony.trello.config.ConfigResolver;
import ch.fmartin.symphony.trello.config.CredentialSources;
import ch.fmartin.symphony.trello.config.EffectiveConfig;
import ch.fmartin.symphony.trello.setup.SourceWorkspaceDefaults;
import ch.fmartin.symphony.trello.testsupport.CliRunResult;
import ch.fmartin.symphony.trello.testsupport.CodexSandbox;
import ch.fmartin.symphony.trello.workflow.WorkflowDefinition;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

final class CodexPermissionsTest {
    private final ObjectMapper json = new JsonMapper();

    @TempDir
    Path temporary;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesExplicitUnrestrictedThreadOrTurnPolicy(boolean turnPolicy) throws Exception {
        // given
        var config = config(
                turnPolicy
                        ? Map.of("turn_sandbox_policy", Map.of("type", "dangerFullAccess"))
                        : Map.of("thread_sandbox", "danger-full-access"));
        var permissions = CodexPermissions.forSession(json, config, temporary.resolve("workspace"));
        ObjectNode thread = json.createObjectNode();
        ObjectNode turn = json.createObjectNode();

        // when
        permissions.applyThread(thread);
        permissions.applyTurn(turn);

        // then
        assertThat(thread.path("permissions").asString()).isEqualTo(":danger-full-access");
        assertThat(turn.path("permissions")).isEqualTo(thread.path("permissions"));
        assertThat(thread.path("config").has("permissions"))
                .as("unrestricted mode has no deny profile")
                .isFalse();
    }

    @Test
    void preservesReadOnlyAndRejectsMissingProfileAcknowledgement() throws Exception {
        // given
        var permissions = CodexPermissions.forSession(json, config(Map.of("thread_sandbox", "read-only")), temporary);
        ObjectNode thread = json.createObjectNode();

        // when
        permissions.applyThread(thread);

        // then
        JsonNode profile = thread.path("config")
                .path("permissions")
                .path(thread.path("permissions").asString());
        assertThat(profile.path("extends").asString()).isEqualTo(":read-only");
        assertThat(profile.path("workspace_roots")).isEmpty();
        assertThatThrownBy(() -> permissions.requireSelected(json.createObjectNode()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("acknowledges the requested permission profile");
    }

    @ParameterizedTest
    @ValueSource(strings = {"setup-local", "new-board", "start"})
    void sourceSetupDefaultsPermitWorkspacesOutsideProtectedCheckout(String command) throws Exception {
        // given
        Path checkout = Path.of(".").toAbsolutePath().normalize();
        Path workspace = SourceWorkspaceDefaults.workspaceRoot(command)
                .toAbsolutePath()
                .normalize()
                .resolve("TRELLO-test");
        EffectiveConfig base = config(Map.of());
        var config = base.withCredentialSources(base.credentialSources().withFiles(Set.of(checkout)))
                .withProtectedLaunchPaths(Set.of(checkout));
        ObjectNode thread = json.createObjectNode();

        // when
        CodexPermissions.forSession(json, config, workspace).applyThread(thread);

        // then
        JsonNode profile = thread.path("config")
                .path("permissions")
                .path(thread.path("permissions").asString());
        assertThat(profile.path("workspace_roots").path(workspace.toString()).asBoolean())
                .as("the source setup default grants the per-card workspace")
                .isTrue();
        assertThat(profile.path("filesystem").path(checkout.toString()).asString())
                .isEqualTo("deny");
    }

    @CsvSource({
        "setup-local, checkout, checkout/config",
        "start, checkout, checkout/config",
        "setup-local, workspaces, symphony-workspaces",
        "start, workspaces, symphony-workspaces"
    })
    @ParameterizedTest
    void sourceConfigDefaultsPermitWorkspacesOutsideProtectedDirectories(
            String command, String appDirectory, String configDirectory) throws Exception {
        // given
        Path app = temporary.resolve(appDirectory);
        Path configDir = temporary.resolve(configDirectory);
        Path workspace = SourceWorkspaceDefaults.workspaceRoot(
                        command,
                        Map.of(
                                "SYMPHONY_TRELLO_CONFIG_DIR", configDir.toString(),
                                "SYMPHONY_TRELLO_APP_HOME", app.toString()))
                .resolve("TRELLO-test");
        EffectiveConfig base = config(Map.of());
        var config = base.withCredentialSources(base.credentialSources().withFiles(Set.of(configDir)))
                .withProtectedLaunchPaths(Set.of(app));
        ObjectNode thread = json.createObjectNode();

        // when
        CodexPermissions.forSession(json, config, workspace).applyThread(thread);

        // then
        JsonNode profile = thread.path("config")
                .path("permissions")
                .path(thread.path("permissions").asString());
        assertThat(profile.path("workspace_roots").path(workspace.toString()).asBoolean())
                .as("source config defaults grant the per-card workspace")
                .isTrue();
        assertThat(profile.path("filesystem").path(configDir.toString()).asString())
                .isEqualTo("deny");
        assertThat(profile.path("filesystem").path(app.toString()).asString()).isEqualTo("read");
    }

    @Test
    void refusesWorkspaceInsideProtectedState() {
        // given
        Path state = temporary.resolve("state");
        EffectiveConfig base = config(Map.of());
        var config = base.withCredentialSources(base.credentialSources().withFiles(Set.of(state)));

        // when
        Throwable thrown = catchThrowable(() -> CodexPermissions.forSession(json, config, state.resolve("workspace")));

        // then
        assertThat(thrown)
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("move the workspace outside protected");
    }

    @Test
    void freshSessionNamesPreventMergingExistingProfileGrants() throws Exception {
        // given
        EffectiveConfig config = config(Map.of());
        ObjectNode first = json.createObjectNode();
        ObjectNode second = json.createObjectNode();

        // when
        CodexPermissions.forSession(json, config, temporary.resolve("workspace"))
                .applyThread(first);
        CodexPermissions.forSession(json, config, temporary.resolve("workspace"))
                .applyThread(second);

        // then
        assertThat(first.path("permissions").asString())
                .startsWith("symphony-worker-")
                .isNotEqualTo(second.path("permissions").asString());
    }

    private EffectiveConfig config(Map<String, Object> codex) {
        return new ConfigResolver(name -> Optional.empty())
                .resolve(new WorkflowDefinition(temporary.resolve("WORKFLOW.md"), Map.of("codex", codex), ""));
    }

    @Test
    void enclosingDenyReplacesNestedDeniesThatPreventSandboxStartup() throws Exception {
        // given
        EffectiveConfig base = config(Map.of());
        var config = base.withCredentialSources(base.credentialSources().withFiles(Set.of(temporary)));
        var permissions = CodexPermissions.forSession(json, config, temporary.resolveSibling("workspace"));
        ObjectNode thread = json.createObjectNode();

        // when
        permissions.applyThread(thread);

        // then
        JsonNode profile = thread.path("config")
                .path("permissions")
                .path(thread.path("permissions").asString());
        assertThat(profile.path("filesystem").properties())
                .containsExactly(
                        Map.entry(temporary.toString(), json.getNodeFactory().stringNode("deny")));
    }

    @CsvSource({
        "Linux,config-link,real/config,",
        "Linux,parent-link/config,real/config,",
        "Linux,parent-link/config/.env,real/config/.env,",
        "Linux,parent-link/config/missing/.env,real/config/missing/.env,",
        "Linux,chained-link,real/config,",
        "Mac OS X,config-link,real/config,config-link",
        "Windows 11,config-link,real/config,config-link"
    })
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @ParameterizedTest
    void linksToProtectedPathsGetRulesThatThePlatformCanEnforce(
            String osName, String selected, String real, @Nullable String alias) throws Exception {
        // given
        Path root = linkedLayout();
        Set<String> expected = Stream.of(real, alias)
                .filter(Objects::nonNull)
                .map(path -> root.resolve(path).toString())
                .collect(toImmutableSet());
        var denied = protecting(Set.of(root.resolve(selected)), Set.of());
        var readOnly = protecting(Set.of(), Set.of(root.resolve(selected)));

        // when
        Map<String, String> deniedRules = fileRules(permissions(denied, root.resolve("workspace"), Map.of(), osName));
        Map<String, String> readRules = fileRules(permissions(readOnly, root.resolve("workspace"), Map.of(), osName));

        // then
        assertThat(deniedRules)
                .containsOnlyKeys(expected)
                .allSatisfy((path, access) -> assertThat(access).isEqualTo("deny"));
        assertThat(readRules)
                .containsOnlyKeys(expected)
                .allSatisfy((path, access) -> assertThat(access).isEqualTo("read"));
    }

    @EnabledOnOs({OS.LINUX, OS.MAC})
    @Test
    void linuxRulesCollapsePathsThatOnlyShareTheirRealDirectory() throws Exception {
        // given
        Path root = linkedLayout();
        var config = protecting(
                Set.of(root.resolve("config-link"), root.resolve("real/config/.env")),
                Set.of(root.resolve("parent-link/config/bin")));

        // when
        Map<String, String> rules = fileRules(permissions(config, root.resolve("workspace"), Map.of(), "Linux"));

        // then
        assertThat(rules).containsExactly(Map.entry(root.resolve("real/config").toString(), "deny"));
    }

    @CsvSource({
        "config-link,real/config/workspace",
        "real/config,config-link/workspace",
        "parent-link/config,chained-link/workspace"
    })
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @ParameterizedTest
    void refusesAWorkspaceInsideAProtectedPathInEverySpelling(String selected, String workspace) throws Exception {
        // given
        Path root = linkedLayout();
        var config = protecting(Set.of(root.resolve(selected)), Set.of());

        // when
        Throwable thrown = catchThrowable(() -> permissions(config, root.resolve(workspace), Map.of(), "Linux"));

        // then
        assertThat(thrown)
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("move the workspace outside protected");
    }

    @CsvSource({
        "Linux,workspace/env-link,,true",
        "Linux,workspace/parent/config/.env,,true",
        "Linux,outer-link,,true",
        "Linux,scratch/env-link,scratch,true",
        "Linux,scratch/env-link,,false",
        "Mac OS X,workspace/env-link,,true",
        "Linux,workspace/protected/env-link,,false"
    })
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @ParameterizedTest
    void refusesALinkToAProtectedPathThatTheAgentCouldReplace(
            String osName, String selected, @Nullable String temporaryDirectory, boolean refused) throws Exception {
        // given
        Path root = linkedLayout();
        Path secret = root.resolve("real/config/.env");
        Path protectedDirectory = Files.createDirectories(root.resolve("workspace/protected"));
        Files.createSymbolicLink(protectedDirectory.resolve("env-link"), secret);
        Files.createSymbolicLink(root.resolve("workspace/env-link"), secret);
        Files.createSymbolicLink(root.resolve("workspace/parent"), root.resolve("real"));
        Files.createSymbolicLink(root.resolve("outer-link"), root.resolve("workspace/env-link"));
        Files.createSymbolicLink(Files.createDirectory(root.resolve("scratch")).resolve("env-link"), secret);
        Map<String, String> environment = temporaryDirectory == null
                ? Map.of()
                : Map.of("TMPDIR", root.resolve(temporaryDirectory).toString());
        var policy = Map.<String, Object>of("type", "workspaceWrite", "excludeSlashTmp", true);
        var config = protecting(policy, Set.of(root.resolve(selected)), Set.of(protectedDirectory));

        // when
        Throwable thrown = catchThrowable(() -> permissions(config, root.resolve("workspace"), environment, osName));

        // then
        if (refused) {
            assertThat(thrown)
                    .isInstanceOfSatisfying(
                            ConfigException.class,
                            failure -> assertThat(failure.code()).isEqualTo("codex_permissions_unavailable"))
                    .hasMessageContaining("configure the real path or move the link")
                    .hasMessageNotContaining(root.toString());
        } else {
            assertThat(thrown).isNull();
        }
    }

    @EnabledOnOs({OS.LINUX, OS.MAC})
    @Test
    void refusesALinkInTheSharedTemporaryDirectoryUnlessThePolicyExcludesIt() throws Exception {
        // given
        Path shared = Files.createTempDirectory(Path.of("/tmp"), "codex-permissions-");
        Path link = Files.createSymbolicLink(
                shared.resolve("env-link"), linkedLayout().resolve("real/config/.env"));
        Path workspace = temporary.resolve("workspace");
        var included = protecting(Map.of("type", "workspaceWrite"), Set.of(link), Set.of());
        var excluded = protecting(Set.of(link), Set.of());
        try {

            // when
            Throwable refused = catchThrowable(() -> permissions(included, workspace, Map.of(), "Linux"));
            Throwable permitted = catchThrowable(() -> permissions(excluded, workspace, Map.of(), "Linux"));

            // then
            assertThat(refused).isInstanceOf(ConfigException.class).hasMessageContaining("temporary directories");
            assertThat(permitted).isNull();
        } finally {
            Files.delete(link);
            Files.delete(shared);
        }
    }

    @EnabledOnOs({OS.LINUX, OS.MAC})
    @Test
    void refusesALinkWithoutATargetInsteadOfLeavingItsTargetUnprotected() throws Exception {
        // given
        Path link = Files.createSymbolicLink(temporary.resolve("env-link"), temporary.resolve("removed"));
        var config = protecting(Set.of(link), Set.of());

        // when
        Throwable thrown =
                catchThrowable(() -> CodexPermissions.forSession(json, config, temporary.resolve("workspace")));

        // then
        assertThat(CodexAppServerClient.sessionFailure((Exception) thrown).reason())
                .startsWith("codex_permissions_unavailable: ")
                .contains("restore the target or configure the real path")
                .doesNotContain(temporary.toString());
    }

    @EnabledOnOs(OS.LINUX)
    @ParameterizedTest
    @ValueSource(strings = {"config-link", "env-link", "parent-link/config/.env", "chained-link"})
    void installedCodexStartsAndDeniesTheFileBehindALink(String selected) throws Exception {
        // given
        Path root = linkedLayout();
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Files.createSymbolicLink(root.resolve("env-link"), root.resolve("real/config/.env"));
        var config = protecting(Set.of(root.resolve(selected)), Set.of(root.resolve("app-link")));
        ObjectNode thread = json.createObjectNode();
        permissions(config, workspace, Map.of(), "Linux").applyThread(thread);
        String script = """
                cat ../real/config/.env ../config-link/.env ../parent-link/config/.env ../chained-link/.env ../env-link
                echo changed > ../app-link/launcher
                echo written > result
                """;

        // when
        CliRunResult result = CodexSandbox.run(
                toml(thread.path("config")), thread.path("permissions").asString(), workspace, script);

        // then
        assertThat(result.exitCode()).as(result.stderr()).isZero();
        assertThat(result.stdout()).isEmpty();
        assertThat(workspace.resolve("result")).hasContent("written");
        assertThat(root.resolve("app/launcher")).hasContent("trusted");
    }

    /// `config-link`, `parent-link` and `chained-link` lead to the real config directory in one or two
    /// steps or through its parent, and `app-link` leads to an installation.
    private Path linkedLayout() throws IOException {
        Path root = temporary.toRealPath();
        Path config = Files.createDirectories(root.resolve("real/config"));
        Files.writeString(config.resolve(".env"), "synthetic-secret");
        Files.writeString(Files.createDirectory(root.resolve("app")).resolve("launcher"), "trusted");
        Files.createSymbolicLink(root.resolve("config-link"), config);
        Files.createSymbolicLink(root.resolve("parent-link"), root.resolve("real"));
        Files.createSymbolicLink(root.resolve("chained-link"), Path.of("config-link"));
        Files.createSymbolicLink(root.resolve("app-link"), root.resolve("app"));
        return root;
    }

    /// The policy excludes the temporary directories, because the test directory is inside one.
    private EffectiveConfig protecting(Set<Path> denied, Set<Path> launchPaths) {
        return protecting(
                Map.of("type", "workspaceWrite", "excludeSlashTmp", true, "excludeTmpdirEnvVar", true),
                denied,
                launchPaths);
    }

    private EffectiveConfig protecting(Map<String, Object> policy, Set<Path> denied, Set<Path> launchPaths) {
        EffectiveConfig base = config(Map.of("turn_sandbox_policy", policy));
        return base.withCredentialSources(new CredentialSources(denied, Set.of()))
                .withProtectedLaunchPaths(launchPaths);
    }

    private CodexPermissions permissions(
            EffectiveConfig config, Path workspace, Map<String, String> environment, String osName) throws IOException {
        return new CodexPermissions(json, config, workspace, environment, osName);
    }

    private Map<String, String> fileRules(CodexPermissions permissions) {
        ObjectNode thread = json.createObjectNode();
        permissions.applyThread(thread);
        return thread
                .path("config")
                .path("permissions")
                .path(thread.path("permissions").asString())
                .path("filesystem")
                .properties()
                .stream()
                .filter(rule -> !rule.getKey().startsWith(":"))
                .collect(toImmutableMap(
                        Map.Entry::getKey, rule -> rule.getValue().asString()));
    }

    private static String toml(JsonNode table) {
        return table.properties().stream()
                .map(entry -> entry.getKey() + " = " + tomlValue(entry.getValue()) + "\n")
                .collect(joining());
    }

    /// JSON strings and booleans are valid TOML, so only the tables need another notation.
    private static String tomlValue(JsonNode value) {
        return value.isObject()
                ? value.properties().stream()
                        .map(entry -> "\"" + entry.getKey() + "\" = " + tomlValue(entry.getValue()))
                        .collect(joining(", ", "{", "}"))
                : value.toString();
    }
}
