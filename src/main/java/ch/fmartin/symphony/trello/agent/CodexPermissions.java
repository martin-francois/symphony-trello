package ch.fmartin.symphony.trello.agent;

import ch.fmartin.symphony.trello.config.ConfigException;
import ch.fmartin.symphony.trello.config.EffectiveConfig;
import ch.fmartin.symphony.trello.config.ProtectedPaths;
import ch.fmartin.symphony.trello.process.PlatformEnvironment;
import ch.fmartin.symphony.trello.workflow.CodexSandboxPolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/// Sends one immutable permission profile for the session. A fresh name prevents local profile
/// entries from merging additional grants into the worker's protected paths.
final class CodexPermissions {
    private static final String UNAVAILABLE = "codex_permissions_unavailable";
    private static final String EXCLUDE_TMPDIR = "excludeTmpdirEnvVar";
    private static final String EXCLUDE_SLASH_TMP = "excludeSlashTmp";

    private final String id;
    private final ObjectNode overrides;

    /// The permissions for one session on this host.
    static CodexPermissions forSession(ObjectMapper json, EffectiveConfig config, Path workspace) {
        try {
            return new CodexPermissions(json, config, workspace, System.getenv(), System.getProperty("os.name"));
        } catch (IOException unprotectable) {
            throw new ConfigException(UNAVAILABLE, unprotectable.getMessage(), unprotectable);
        }
    }

    CodexPermissions(
            ObjectMapper json, EffectiveConfig config, Path workspace, Map<String, String> environment, String osName)
            throws IOException {
        overrides = json.createObjectNode();
        if (config.codex().bypassesSandbox()) {
            id = ":danger-full-access";
            overrides.put("default_permissions", id);
            return;
        }
        id = "symphony-worker-" + UUID.randomUUID();
        overrides.put("default_permissions", id);
        ObjectNode profile = overrides.putObject("permissions").putObject(id);
        JsonNode policy = CodexSandboxPolicy.effectivePolicy(
                json, config.codex().turnSandboxPolicy(), config.codex().additionalWritableRoots(), false);
        boolean readOnly = readOnly(config, policy);
        profile.put("extends", readOnly ? ":read-only" : ":workspace");
        profile.putObject("network")
                .put("enabled", policy != null && policy.path("networkAccess").asBoolean(false));
        Set<Path> unwritablePaths = new HashSet<>(config.credentialSources().files());
        unwritablePaths.addAll(config.protectedLaunchPaths());
        Set<Path> unwritableAliases = ProtectedPaths.aliases(unwritablePaths);
        Set<Path> writableRoots = new HashSet<>();
        if (!readOnly) {
            writableRoots.addAll(ProtectedPaths.aliases(Set.of(workspace)));
        }
        if (policy != null) {
            for (JsonNode root : policy.path("writableRoots")) {
                writableRoots.addAll(ProtectedPaths.aliases(Set.of(Path.of(root.asString()))));
            }
        }
        ObjectNode roots = profile.putObject("workspace_roots");
        for (Path root : writableRoots) {
            for (Path protectedPath : unwritableAliases) {
                if (root.startsWith(protectedPath)) {
                    throw invalid(
                            "cannot grant workspace access: move the workspace outside protected configuration and credential paths");
                }
            }
            roots.put(root.toString(), true);
        }
        Set<Path> agentWritable = new HashSet<>(writableRoots);
        if (!readOnly) {
            agentWritable.addAll(temporaryDirectories(policy, environment, osName));
        }
        if (ProtectedPaths.hasReplaceableLink(unwritablePaths, agentWritable)) {
            throw invalid(
                    "cannot protect configuration, credential or launch path: a link to it is in a directory that the agent can write; configure the real path or move the link outside the workspace and temporary directories");
        }
        boolean linux = PlatformEnvironment.isLinux(osName);
        Set<Path> denied = ProtectedPaths.enforceable(config.credentialSources().files(), linux);
        ObjectNode filesystem = profile.putObject("filesystem");
        for (Path path : ProtectedPaths.enforceable(config.protectedLaunchPaths(), linux)) {
            if (denied.stream().noneMatch(path::startsWith)) {
                filesystem.put(path.toString(), "read");
            }
        }
        for (Path path : ProtectedPaths.outermost(denied)) {
            filesystem.put(path.toString(), "deny");
        }
        if (excludes(policy, EXCLUDE_TMPDIR)) {
            filesystem.put(":tmpdir", "read");
        }
        if (excludes(policy, EXCLUDE_SLASH_TMP)) {
            filesystem.put(":slash_tmp", "read");
        }
    }

    void applyThread(ObjectNode params) {
        params.put("permissions", id);
        params.set("config", overrides);
    }

    void applyTurn(ObjectNode params) {
        params.put("permissions", id);
    }

    void requireSelected(JsonNode response) {
        if (!id.equals(response.path("activePermissionProfile").path("id").asString(""))) {
            throw invalid(
                    "cannot start protected Codex session: install a Codex version that acknowledges the requested permission profile");
        }
    }

    /// The Codex workspace profile also grants these directories unless the policy excludes them.
    private static Set<Path> temporaryDirectories(
            @Nullable JsonNode policy, Map<String, String> environment, String osName) {
        boolean windows = PlatformEnvironment.isWindows(osName);
        Set<Path> directories = new HashSet<>();
        if (!windows && !excludes(policy, EXCLUDE_SLASH_TMP)) {
            directories.add(Path.of("/tmp"));
        }
        if (!excludes(policy, EXCLUDE_TMPDIR)) {
            var variables = new PlatformEnvironment(environment, windows);
            for (String name : windows ? List.of("TEMP", "TMP") : List.of("TMPDIR")) {
                variables
                        .value(name)
                        .filter(Predicate.not(String::isBlank))
                        .map(Path::of)
                        .ifPresent(directories::add);
            }
        }
        directories.removeIf(Predicate.not(Files::isDirectory));
        return directories;
    }

    private static boolean excludes(@Nullable JsonNode policy, String directory) {
        return policy != null && policy.path(directory).asBoolean(false);
    }

    private static boolean readOnly(EffectiveConfig config, JsonNode policy) {
        if (policy != null) {
            return CodexSandboxPolicy.READ_ONLY.equals(policy.path("type").asString(""));
        }
        Object sandbox = config.codex().threadSandbox();
        if (sandbox == null || "workspace-write".equals(sandbox)) {
            return false;
        }
        if ("read-only".equals(sandbox)) {
            return true;
        }
        throw invalid("cannot select Codex permissions: use read-only, workspace-write or explicit danger-full-access");
    }

    private static ConfigException invalid(String message) {
        return new ConfigException(UNAVAILABLE, message);
    }
}
