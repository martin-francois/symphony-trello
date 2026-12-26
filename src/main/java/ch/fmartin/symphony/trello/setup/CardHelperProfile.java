package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.CONFIG_DIR_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.MANIFEST_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.STATE_HOME_ENV;

import ch.fmartin.symphony.trello.config.ProtectedPaths;
import ch.fmartin.symphony.trello.process.PlatformEnvironment;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/// Generates the external caller's profile in a trusted terminal. The helper cannot confine an
/// existing parent agent; the operator installs this profile before starting that agent.
final class CardHelperProfile {
    private CardHelperProfile() {}

    static String render(LocalWorkerPaths paths, Path agentWorkspace, Map<String, String> environment)
            throws IOException {
        return render(paths, agentWorkspace, environment, PlatformEnvironment.isLinux(System.getProperty("os.name")));
    }

    static String render(LocalWorkerPaths paths, Path agentWorkspace, Map<String, String> environment, boolean linux)
            throws IOException {
        LocalWorkerPaths resolved = CardHelperFiles.resolve(paths);
        CardHelperFiles helper = CardHelperFiles.identifiedBy(resolved);
        Set<Path> workspaces =
                ProtectedPaths.aliases(Set.of(agentWorkspace.toAbsolutePath().normalize()));
        Set<Path> queueParents = ProtectedPaths.aliases(Set.of(helper.requests().getParent()));
        for (Path workspace : workspaces) {
            for (Path queueParent : queueParents) {
                if (workspace.startsWith(queueParent) || queueParent.startsWith(workspace)) {
                    throw new IOException(
                            "cannot generate card profile: place the agent workspace outside shared card request storage and its ancestors");
                }
            }
        }
        var repository = new ConnectedBoardRepository(paths.manifestPath());
        Set<Path> launchPaths = InstalledLaunchPaths.resolve(paths, environment);
        for (Path state : ProtectedPaths.aliases(Set.of(paths.stateHome()))) {
            if (launchPaths.stream().anyMatch(launchPath -> launchPath.startsWith(state))) {
                throw new IOException(
                        "cannot generate card profile: place the installation and its wrappers outside runtime state");
            }
        }
        // Runtime state holds worker logs and every helper's private files, including helpers created
        // after this profile. The client's own files are outside it, so all of it can be denied.
        Set<Path> denied =
                new HashSet<>(Set.of(paths.configDir(), paths.manifestPath(), paths.stateHome(), helper.submissions()));
        denied.addAll(otherHelpersFiles(helper));
        try (var _ = repository.lock()) {
            denied.addAll(ConnectedWorkflowResolver.credentialSourcesOf(
                            repository.loadForLifecycle().boards(), environment, paths.configDir())
                    .files());
        }
        Set<Path> requests = ProtectedPaths.aliases(Set.of(helper.requests()));
        // Sorted by path so regenerating the profile yields the same TOML and its diffs stay readable.
        Map<String, String> rules = new TreeMap<>();
        Set<Path> readOnlyPaths = new HashSet<>(launchPaths);
        // Windows protects both directories from inherited grants, so each needs its own rule.
        readOnlyPaths.add(helper.replies());
        readOnlyPaths.add(helper.responses());
        Set<Path> protectedPaths = new HashSet<>(denied);
        protectedPaths.addAll(readOnlyPaths);
        Set<Path> protectedAliases = ProtectedPaths.aliases(protectedPaths);
        Set<Path> writablePaths = new HashSet<>(requests);
        writablePaths.addAll(workspaces);
        for (Path request : writablePaths) {
            if (protectedAliases.stream().anyMatch(request::startsWith)) {
                throw new IOException(
                        "cannot generate card profile: place runtime state and the agent workspace outside protected configuration, credential and launch paths");
            }
        }
        if (ProtectedPaths.hasReplaceableLink(protectedPaths, writablePaths)) {
            throw new IOException(
                    "cannot generate card profile: a link to a protected configuration, credential or launch path is in the agent workspace; configure the real path or move the link outside the workspace");
        }
        Set<Path> metadataPaths = new HashSet<>();
        for (Path workspace : ProtectedPaths.enforceable(Set.of(agentWorkspace), linux)) {
            for (String metadata : List.of(".git", ".agents", ".codex", ".aws")) {
                metadataPaths.add(workspace.resolve(metadata));
            }
        }
        if (linux && ProtectedPaths.hasReplaceableLink(metadataPaths, writablePaths)) {
            throw new IOException(
                    "cannot generate card profile: .git, .agents, .codex or .aws in the agent workspace is a link, which Codex cannot protect on Linux; replace it with the real file or directory");
        }
        denied = ProtectedPaths.outermost(ProtectedPaths.enforceable(denied, linux));
        for (Path readOnly : ProtectedPaths.enforceable(readOnlyPaths, linux)) {
            if (denied.stream().noneMatch(readOnly::startsWith)) {
                rules.put(readOnly.toString(), "read");
            }
        }
        for (Path path : denied) {
            rules.put(path.toString(), "deny");
        }
        for (Path writable : writablePaths) {
            rules.put(writable.toString(), "write");
        }
        for (Path metadata : metadataPaths) {
            if (denied.stream().noneMatch(metadata::startsWith)) {
                rules.put(metadata.toString(), "read");
            }
        }
        var json = CardHelperProtocol.json();
        String profile = "symphony-cards-" + helper.root().getFileName();
        var result = new StringBuilder("default_permissions = ")
                .append(json.writeValueAsString(profile))
                .append("\n\n[permissions.")
                .append(profile)
                .append("]\nextends = \":read-only\"\n\n[permissions.")
                .append(profile)
                .append(".filesystem]\n");
        for (var rule : rules.entrySet()) {
            result.append(json.writeValueAsString(rule.getKey()))
                    .append(" = ")
                    .append(json.writeValueAsString(rule.getValue()))
                    .append('\n');
        }
        Map<String, String> selection = resolvedSelection(paths, resolved);
        if (!selection.isEmpty()) {
            result.append("\n[shell_environment_policy.set]\n");
            for (var variable : selection.entrySet()) {
                result.append(variable.getKey())
                        .append(" = ")
                        .append(json.writeValueAsString(variable.getValue()))
                        .append('\n');
            }
        }
        return result.toString();
    }

    /// The denied config directory can be a link that the client may not resolve. Without the real
    /// path the client would look for the helper of the link's own name. The state directory goes
    /// along, because its default is beside the selected config directory.
    private static Map<String, String> resolvedSelection(LocalWorkerPaths paths, LocalWorkerPaths resolved) {
        Map<String, String> selection = new TreeMap<>();
        if (!sameText(resolved.configDir(), paths.configDir())) {
            selection.put(CONFIG_DIR_ENV, resolved.configDir().toString());
            selection.put(STATE_HOME_ENV, resolved.stateHome().toString());
        }
        if (!resolved.usesDefaultManifest() && !sameText(resolved.manifestPath(), paths.manifestPath())) {
            selection.put(MANIFEST_ENV, resolved.manifestPath().toString());
        }
        return selection;
    }

    /// Windows paths are equal in any case, but the helper's identity depends on their text.
    private static boolean sameText(Path first, Path second) {
        return first.toString().equals(second.toString());
    }

    /// The shared parent cannot be denied, because that would also hide the selected helper's files.
    private static List<Path> otherHelpersFiles(CardHelperFiles helper) throws IOException {
        Path shared = PathNames.requireParent(helper.requests());
        if (!Files.isDirectory(shared)) {
            return List.of();
        }
        var selected = Set.of(helper.requests(), helper.submissions(), helper.replies());
        try (var entries = Files.list(shared)) {
            return entries.filter(Predicate.not(selected::contains)).toList();
        }
    }
}
