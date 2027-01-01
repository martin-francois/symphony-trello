package ch.fmartin.symphony.trello.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import ch.fmartin.symphony.trello.config.ConfigResolver;
import ch.fmartin.symphony.trello.config.EffectiveConfig;
import ch.fmartin.symphony.trello.process.RuntimeProcessShutdown;
import ch.fmartin.symphony.trello.testsupport.BoundedWait;
import ch.fmartin.symphony.trello.workflow.WorkflowDefinition;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class WorkspaceManagerTest {
    private final WorkspaceManager manager = new WorkspaceManager(new HookRunner(UnaryOperator.identity()));

    @TempDir
    Path tempDir;

    @Test
    void createsSanitizedWorkspaceOnceAndRunsCreateHookOnlyForNewDirectory() throws Exception {
        // given
        Path marker = tempDir.resolve("work").resolve("TRELLO-a_b").resolve("created.txt");
        var config = new ConfigResolver()
                .resolve(new WorkflowDefinition(
                        tempDir.resolve("WORKFLOW.md"),
                        Map.of(
                                "tracker",
                                Map.of("kind", "trello", "api_key", "k", "api_token", "t", "board_id", "b"),
                                "workspace",
                                Map.of("root", "work"),
                                "hooks",
                                Map.of("after_create", "echo created > created.txt")),
                        ""));

        // when
        Workspace first = manager.createForCard("TRELLO-a/b", config);
        Workspace second = manager.createForCard("TRELLO-a/b", config);

        // then
        Path workspacePath = marker.getParent().toAbsolutePath().normalize();
        assertThat(first).isEqualTo(new Workspace(workspacePath, "TRELLO-a_b", true));
        assertThat(second).isEqualTo(new Workspace(workspacePath, "TRELLO-a_b", false));
        assertThat(marker).content(StandardCharsets.UTF_8).contains("created");
    }

    @Test
    void retriesAfterCreateFromFreshWorkspaceAfterOrdinaryFailure() {
        // given
        var config = workspaceWithHooks(Map.of(
                "after_create", """
                        mkdir ../registered || exit 8
                        if [ ! -e ../attempted ]; then
                            touch ../attempted
                            echo partial > partial.txt
                            exit 7
                        fi
                        echo ready > ready.txt
                        """,
                "before_remove", "rmdir ../registered"));

        // when
        Throwable failed = catchThrowable(() -> manager.createForCard("TRELLO-retry", config));
        Workspace retried = manager.createForCard("TRELLO-retry", config);

        // then
        assertThat(failed)
                .isInstanceOfSatisfying(
                        WorkspaceException.class,
                        error -> assertThat(error.code()).isEqualTo("hook_failed"));
        assertThat(retried.createdNow())
                .as("retry must create a clean workspace and rerun after_create")
                .isTrue();
        assertThat(retried.path().resolve("ready.txt")).hasContent("ready");
        assertThat(retried.path().resolve("partial.txt")).doesNotExist();
        assertThat(manager.createForCard("TRELLO-retry", config).createdNow())
                .as("successful setup must not run another after_create on reuse")
                .isFalse();
    }

    @Test
    void removesNewWorkspaceAfterConfirmedAfterCreateTimeout() {
        // given
        var config = workspaceWithHooks(
                Map.of("after_create", "echo partial > partial.txt; exec sleep 30", "timeout_ms", 1000));
        Path workspace = tempDir.resolve("work/TRELLO-timeout");

        // when
        Throwable failure = catchThrowable(() -> manager.createForCard("TRELLO-timeout", config));

        // then
        assertThat(failure)
                .isInstanceOfSatisfying(
                        WorkspaceException.class,
                        error -> assertThat(error.code()).isEqualTo("hook_failed"))
                .hasMessageContaining("timeout after 1000 ms");
        assertThat(workspace).doesNotExist();
    }

    // Keep the pause after the marker so rollback on the interrupted worker cannot finish the hook.
    @CsvSource({
        "touch ../cancel; exec sleep 30, touch ../removed",
        "exit 7, touch ../cancel; for i in $(seq 200); do test -e ../canceled && break; sleep 0.1; done; "
                + "test -e ../canceled || exit 1; sleep 1; touch ../removed"
    })
    @ParameterizedTest(name = "after_create: {0}, before_remove: {1}")
    void cancellationDuringSetupOrRollbackLetsBeforeRemoveFinish(String afterCreate, String beforeRemove)
            throws Exception {
        // given
        var config = workspaceWithHooks(Map.of("after_create", afterCreate, "before_remove", beforeRemove));
        Path cancel = tempDir.resolve("work/cancel");
        Thread worker = Thread.currentThread();
        var canceler = new FutureTask<Void>(() -> {
            BoundedWait.until(Duration.ofSeconds(20), () -> Files.exists(cancel), "the hook to start");
            worker.interrupt();
            Files.createFile(cancel.resolveSibling("canceled"));
            return null;
        });
        Thread.ofPlatform().start(canceler);

        // when
        Throwable failure = catchThrowable(() -> manager.createForCard("TRELLO-canceled", config));

        // then
        assertThat(Thread.interrupted())
                .as("rollback must hand the cancellation back to the worker")
                .isTrue();
        canceler.get();
        assertThat(failure)
                .isInstanceOfSatisfying(
                        WorkspaceException.class,
                        error -> assertThat(error.code()).isEqualTo("hook_failed"));
        assertThat(tempDir.resolve("work/removed")).exists();
        assertThat(tempDir.resolve("work/TRELLO-canceled")).doesNotExist();
    }

    @Test
    void neverRunsAfterCreateOrRemovesAnExistingWorkspace() throws Exception {
        // given
        var config = workspaceWithHooks(Map.of("after_create", "exit 7"));
        Path workspace = Files.createDirectories(tempDir.resolve("work/TRELLO-existing"));
        Path preserved = Files.writeString(workspace.resolve("preserved.txt"), "existing");

        // when
        Workspace reused = manager.createForCard("TRELLO-existing", config);

        // then
        assertThat(reused).isEqualTo(new Workspace(workspace, "TRELLO-existing", false));
        assertThat(preserved).hasContent("existing");
    }

    @Test
    void retainsNewWorkspaceWhenAfterCreateExitIsUnconfirmed() {
        // given
        var config = workspaceWithHooks(Map.of("after_create", "echo setup"));
        Path workspace = tempDir.resolve("work/TRELLO-unconfirmed");
        HookRunner hooks = mock();
        var unconfirmed = new RuntimeProcessShutdown.UnconfirmedExitException();
        doAnswer(invocation -> {
                    Files.writeString(workspace.resolve("partial.txt"), "incomplete");
                    throw unconfirmed;
                })
                .when(hooks)
                .runRequired("after_create", config.hooks().afterCreate(), workspace, config);
        var manager = new WorkspaceManager(hooks);

        // when
        Throwable failure = catchThrowable(() -> manager.createForCard("TRELLO-unconfirmed", config));

        // then
        assertThat(failure).isSameAs(unconfirmed);
        assertThat(workspace.resolve("partial.txt")).hasContent("incomplete");
    }

    @Test
    void refusesReuseWhenRollbackFailsUntilIncompleteWorkspaceIsRemoved() throws Exception {
        // given
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path probe = Files.createDirectory(tempDir.resolve("permission-probe"));
        try {
            Files.setPosixFilePermissions(probe, Set.of());
            assumeFalse(Files.isReadable(probe), "owner permissions must be enforced");
        } finally {
            Files.setPosixFilePermissions(probe, PosixFilePermissions.fromString("rwx------"));
        }

        var config = workspaceWithHooks(Map.of("after_create", "echo setup"));
        Path workspace = tempDir.resolve("work/TRELLO-rollback-failure");
        Path denied = workspace.resolve("denied");
        HookRunner hooks = mock();
        doAnswer(invocation -> {
                    Files.createDirectory(denied);
                    Files.setPosixFilePermissions(denied, Set.of());
                    throw new WorkspaceException("hook_failed", "setup failed");
                })
                .doNothing()
                .when(hooks)
                .runRequired("after_create", config.hooks().afterCreate(), workspace, config);
        var manager = new WorkspaceManager(hooks);

        // when
        Throwable failure = catchThrowable(() -> manager.createForCard("TRELLO-rollback-failure", config));
        Throwable retry = catchThrowable(() -> manager.createForCard("TRELLO-rollback-failure", config));

        // then
        try {
            assertThat(failure)
                    .hasMessageContaining("setup failed")
                    .hasMessageContaining("cannot remove incomplete workspace");
            assertThat(retry)
                    .isInstanceOf(WorkspaceException.class)
                    .hasMessageContaining("Inspect and remove incomplete workspace before retry");
            assertThat(workspace).isDirectory();
            assertThat(manager.createForCard("TRELLO-independent", config).createdNow())
                    .as("a failed rollback must not block an unrelated workspace")
                    .isTrue();
            verify(hooks).runRequired("after_create", config.hooks().afterCreate(), workspace, config);
        } finally {
            if (Files.exists(denied)) {
                Files.setPosixFilePermissions(denied, PosixFilePermissions.fromString("rwx------"));
            }
        }

        // Once the operator removes this incomplete workspace, retry starts fresh.
        Files.delete(denied);
        Files.delete(workspace);
        assertThat(manager.createForCard("TRELLO-rollback-failure", config).createdNow())
                .as("manual cleanup must allow setup to restart")
                .isTrue();
        verify(hooks, times(2)).runRequired("after_create", config.hooks().afterCreate(), workspace, config);
    }

    private EffectiveConfig workspaceWithHooks(Map<String, Object> hooks) {
        return new ConfigResolver()
                .resolve(new WorkflowDefinition(
                        tempDir.resolve("WORKFLOW.md"),
                        Map.of("workspace", Map.of("root", "work"), "hooks", hooks),
                        ""));
    }

    @Test
    void runsCreateHookBeforeWorkspaceContainsAnyManagedFiles() throws Exception {
        // given
        var config = new ConfigResolver()
                .resolve(new WorkflowDefinition(
                        tempDir.resolve("WORKFLOW.md"),
                        Map.of(
                                "tracker",
                                Map.of("kind", "trello", "api_key", "k", "api_token", "t", "board_id", "b"),
                                "workspace",
                                Map.of("root", "work"),
                                "hooks",
                                Map.of(
                                        "after_create",
                                        "test -z \"$(find . -mindepth 1 -maxdepth 1 -print -quit)\""
                                                + " && echo cloned > checkout.txt")),
                        ""));

        // when
        Workspace workspace = manager.createForCard("TRELLO-populate", config);

        // then
        assertThat(workspace.path().resolve("checkout.txt")).content().contains("cloned");
    }

    @Test
    void rejectsRootItselfAndSiblingPrefixPaths() {
        // given
        Path root = tempDir.resolve("root");

        // when
        var rootItself = catchThrowable(() -> WorkspaceManager.requireInsideRoot(root, root));
        var siblingPrefix =
                catchThrowable(() -> WorkspaceManager.requireInsideRoot(root, tempDir.resolve("root-sibling/card")));

        // then
        assertThat(rootItself)
                .isInstanceOfSatisfying(
                        WorkspaceException.class,
                        error -> assertThat(error.code()).isEqualTo("workspace_outside_root"));
        assertThat(siblingPrefix)
                .isInstanceOfSatisfying(
                        WorkspaceException.class,
                        error -> assertThat(error.code()).isEqualTo("workspace_outside_root"));
    }

    @Test
    void removesExistingWorkspaceAfterRunningBestEffortRemoveHook() throws Exception {
        // given
        Path marker = tempDir.resolve("removed.txt");
        var config = new ConfigResolver()
                .resolve(new WorkflowDefinition(
                        tempDir.resolve("WORKFLOW.md"),
                        Map.of(
                                "tracker",
                                Map.of("kind", "trello", "api_key", "k", "api_token", "t", "board_id", "b"),
                                "workspace",
                                Map.of("root", "work"),
                                "hooks",
                                Map.of("before_remove", "echo removed > " + marker)),
                        ""));
        Workspace workspace = manager.createForCard("TRELLO-remove/me", config);
        Files.writeString(workspace.path().resolve("nested.txt"), "content");

        // when
        manager.removeForIdentifierIfPresent("TRELLO-remove/me", config);
        manager.removeForIdentifierIfPresent("TRELLO-remove/me", config);

        // then
        assertThat(workspace.path()).doesNotExist();
        assertThat(marker).content(StandardCharsets.UTF_8).contains("removed");
    }

    @Test
    void removesWorkspaceSymlinkWithoutFollowingIt() throws Exception {
        // given
        Path outside = tempDir.resolve("outside");
        Files.createDirectories(outside);
        Path preserved = Files.writeString(outside.resolve("preserved.txt"), "outside");
        var config = new ConfigResolver()
                .resolve(new WorkflowDefinition(
                        tempDir.resolve("WORKFLOW.md"),
                        Map.of(
                                "tracker",
                                Map.of("kind", "trello", "api_key", "k", "api_token", "t", "board_id", "b"),
                                "workspace",
                                Map.of("root", "work")),
                        ""));
        Workspace workspace = manager.createForCard("TRELLO-symlink", config);
        Files.createSymbolicLink(workspace.path().resolve("outside-link"), outside);

        // when
        manager.removeForIdentifierIfPresent("TRELLO-symlink", config);

        // then
        assertThat(workspace.path()).doesNotExist();
        assertThat(preserved).content().isEqualTo("outside");
    }

    @Test
    void rejectsMissingWorkspaceIdentifierBeforeTouchingFilesystem() {
        // given
        String blankIdentifier = " ";

        // when
        Throwable thrown = catchThrowable(() -> WorkspaceManager.sanitize(blankIdentifier));

        // then
        assertThat(thrown)
                .isInstanceOfSatisfying(
                        WorkspaceException.class,
                        error -> assertThat(error.code()).isEqualTo("workspace_identifier_missing"));
    }
}
