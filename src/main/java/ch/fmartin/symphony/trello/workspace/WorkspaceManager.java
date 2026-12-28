package ch.fmartin.symphony.trello.workspace;

import ch.fmartin.symphony.trello.config.EffectiveConfig;
import com.google.common.base.Throwables;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

@ApplicationScoped
public class WorkspaceManager {
    private static final Pattern UNSAFE = Pattern.compile("[^A-Za-z0-9._-]");

    private final HookRunner hooks;
    private final Set<Path> failedRollbacks = ConcurrentHashMap.newKeySet();

    public WorkspaceManager(HookRunner hooks) {
        this.hooks = hooks;
    }

    public Workspace createForCard(String cardIdentifier, EffectiveConfig config) {
        String key = sanitize(cardIdentifier);
        Path root = config.workspace().root().toAbsolutePath().normalize();
        Path workspacePath = root.resolve(key).toAbsolutePath().normalize();
        requireInsideRoot(root, workspacePath);
        rejectIncompleteWorkspace(workspacePath);

        try {
            Files.createDirectories(root);
            boolean created = Files.notExists(workspacePath);
            if (created) {
                Files.createDirectory(workspacePath);
            } else if (!Files.isDirectory(workspacePath)) {
                throw new WorkspaceException(
                        "workspace_not_directory", workspacePath + " exists but is not a directory");
            }
            var workspace = new Workspace(workspacePath, key, created);
            if (created) {
                try {
                    hooks.runRequired("after_create", config.hooks().afterCreate(), workspacePath, config);
                } catch (WorkspaceException failure) {
                    // A normal hook failure is reported only after shutdown is confirmed.
                    // UnconfirmedExitException must escape without touching the workspace.
                    rollbackCreation(workspacePath, config, failure);
                    throw failure;
                }
            }
            return workspace;
        } catch (IOException e) {
            throw new WorkspaceException("workspace_create_failed", "Workspace creation failed: " + workspacePath, e);
        }
    }

    private void rejectIncompleteWorkspace(Path workspacePath) {
        if (failedRollbacks.contains(workspacePath)) {
            if (Files.notExists(workspacePath, LinkOption.NOFOLLOW_LINKS)) {
                failedRollbacks.remove(workspacePath);
            } else {
                throw new WorkspaceException(
                        "workspace_create_failed",
                        "Inspect and remove incomplete workspace before retry: " + workspacePath);
            }
        }
    }

    private void rollbackCreation(Path workspacePath, EffectiveConfig config, WorkspaceException failure) {
        try {
            removeUninterrupted(workspacePath, config);
        } catch (WorkspaceException cleanupFailure) {
            failedRollbacks.add(workspacePath);
            var rollbackFailure = new WorkspaceException(
                    failure.code(),
                    failure.getMessage() + "; cannot remove incomplete workspace: " + workspacePath,
                    cleanupFailure);
            rollbackFailure.addSuppressed(failure);
            throw rollbackFailure;
        }
    }

    /// Rollback runs inside the worker task, so a cancellation can arrive at any time. A separate
    /// thread keeps it from stopping before_remove halfway; join() keeps the interrupt for the worker.
    private void removeUninterrupted(Path workspacePath, EffectiveConfig config) {
        try {
            CompletableFuture.runAsync(
                            () -> removeWorkspace(workspacePath, config),
                            Thread.ofVirtual().name("symphony-workspace-rollback")::start)
                    .join();
        } catch (CompletionException e) {
            Throwables.throwIfUnchecked(e.getCause());
            throw e;
        }
    }

    public void removeForIdentifierIfPresent(@Nullable String cardIdentifier, EffectiveConfig config) {
        if (cardIdentifier == null || cardIdentifier.isBlank()) {
            return;
        }
        Path root = config.workspace().root().toAbsolutePath().normalize();
        Path workspacePath =
                root.resolve(sanitize(cardIdentifier)).toAbsolutePath().normalize();
        requireInsideRoot(root, workspacePath);
        if (!Files.exists(workspacePath)) {
            if (Files.notExists(workspacePath, LinkOption.NOFOLLOW_LINKS)) {
                failedRollbacks.remove(workspacePath);
            }
            return;
        }
        removeWorkspace(workspacePath, config);
        failedRollbacks.remove(workspacePath);
    }

    private void removeWorkspace(Path workspacePath, EffectiveConfig config) {
        hooks.runBestEffort("before_remove", config.hooks().beforeRemove(), workspacePath, config);
        if (Files.notExists(workspacePath, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var paths = Files.walk(workspacePath)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    throw new WorkspaceException("workspace_remove_failed", "Failed to delete " + path, e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            throw new WorkspaceException("workspace_remove_failed", "Failed to remove workspace " + workspacePath, e);
        }
    }

    public static void requireInsideRoot(Path root, Path workspacePath) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path normalizedWorkspace = workspacePath.toAbsolutePath().normalize();
        if (!normalizedWorkspace.startsWith(normalizedRoot) || normalizedWorkspace.equals(normalizedRoot)) {
            throw new WorkspaceException(
                    "workspace_outside_root",
                    "Workspace path must be a child of workspace root: " + normalizedWorkspace);
        }
    }

    public static String sanitize(@Nullable String identifier) {
        if (identifier == null || identifier.isBlank()) {
            throw new WorkspaceException("workspace_identifier_missing", "Card identifier is required");
        }
        return UNSAFE.matcher(identifier).replaceAll("_");
    }
}
