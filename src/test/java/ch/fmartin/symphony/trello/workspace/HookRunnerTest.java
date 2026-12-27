package ch.fmartin.symphony.trello.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ch.fmartin.symphony.trello.config.ConfigResolver;
import ch.fmartin.symphony.trello.config.EffectiveConfig;
import ch.fmartin.symphony.trello.workflow.WorkflowDefinition;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class HookRunnerTest {
    private final HookRunner hooks = new HookRunner(UnaryOperator.identity());

    @TempDir
    Path tempDir;

    @Test
    void requiredHookFailureIncludesExitCodeAndOutput() {
        // given
        EffectiveConfig config = hooksConfig();

        // when
        Throwable thrown =
                catchThrowable(() -> hooks.runRequired("before_run", "echo nope && exit 7", tempDir, config));

        // then
        assertThat(thrown)
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("Hook before_run failed")
                .hasMessageContaining("exit_code=7")
                .hasMessageContaining("nope");
    }

    @Test
    void requiredHookCompletesWithVerboseBuildOutput() throws Exception {
        // given
        Files.writeString(tempDir.resolve("build.log"), "Compilation finished for source file.\n".repeat(30_000));

        // when
        Throwable thrown =
                catchThrowable(() -> hooks.runRequired("before_run", "exec cat build.log", tempDir, hooksConfig(5000)));

        // then
        assertThat(thrown).isNull();
    }

    @Test
    void requiredVerboseHookFailurePreservesExitCodeAndBoundedUtf8Prefix() throws Exception {
        // given
        String prefix = "编".repeat(4096);
        Files.writeString(tempDir.resolve("build.log"), prefix + "Compilation output.\n".repeat(60_000));

        // when
        Throwable thrown = catchThrowable(
                () -> hooks.runRequired("before_run", "cat build.log; exit 7", tempDir, hooksConfig(5000)));

        // then
        assertThat(thrown)
                .isInstanceOf(WorkspaceException.class)
                .hasMessage("Hook before_run failed: exit_code=7 output=%s...", prefix);
    }

    @Test
    void requiredHookTimeoutIncludesOutputAndStopsAttachedChild() throws Exception {
        // given
        String script = """
                sleep 30 &
                child=$!
                trap 'wait "$child" || true; exit' TERM
                printf '%s\n' "$child" > child.pid
                printf '%s\n' 'build started'
                wait "$child"
                """;

        // when
        Throwable thrown = catchThrowable(() -> hooks.runRequired("before_run", script, tempDir, hooksConfig(2000)));

        // then
        assertThat(thrown)
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("timeout after 2000 ms")
                .hasMessageContaining("build started");
        long childPid =
                Long.parseLong(Files.readString(tempDir.resolve("child.pid")).strip());
        assertThat(ProcessHandle.of(childPid)).isEmpty();
    }

    @Test
    void requiredHookRunsInWorkspaceWithNonLoginShell() throws Exception {
        // given
        EffectiveConfig config = hooksConfig();

        // when
        hooks.runRequired(
                "before_run",
                "pwd > cwd.txt && if shopt -q login_shell; then exit 9; fi && echo non-login > shell.txt",
                tempDir,
                config);

        // then
        assertThat(tempDir.resolve("cwd.txt")).content(StandardCharsets.UTF_8).contains(tempDir.toString());
        assertThat(tempDir.resolve("shell.txt")).content(StandardCharsets.UTF_8).contains("non-login");
    }

    @Test
    void removesInheritedCustomCredentialVariableBeforeRunningHook() throws Exception {
        // given
        assumeTrue(System.getenv("HOME") != null, "HOME provides an inherited variable for this boundary test");
        var config = new ConfigResolver()
                .resolve(new WorkflowDefinition(
                        tempDir.resolve("WORKFLOW.md"), Map.of("tracker", Map.of("api_token", "$HOME")), ""));

        // when
        hooks.runRequired("before_run", "printf '%s' \"${HOME-unset}\" > inherited.txt", tempDir, config);

        // then
        assertThat(tempDir.resolve("inherited.txt")).hasContent("unset");
    }

    @Test
    void bestEffortHookIgnoresBlankScriptMissingDirectoryAndFailures() {
        // Expected WARN in the build log (issue #354): logging the failed best-effort hook is the
        // production behavior under test; muting shared logger categories would be JVM-global
        // state and is unsafe with parallel test execution.
        // given
        EffectiveConfig config = hooksConfig();

        // when
        Throwable thrown = catchThrowable(() -> {
            hooks.runBestEffort("after_run", "", tempDir, config);
            hooks.runBestEffort("after_run", "exit 1", null, config);
            hooks.runBestEffort("after_run", "echo ignored && exit 1", tempDir, config);
        });

        // then
        assertThat(thrown).isNull();
    }

    private EffectiveConfig hooksConfig() {
        return hooksConfig(2000);
    }

    private EffectiveConfig hooksConfig(int timeoutMillis) {
        return new ConfigResolver()
                .resolve(new WorkflowDefinition(
                        tempDir.resolve("WORKFLOW.md"), Map.of("hooks", Map.of("timeout_ms", timeoutMillis)), ""));
    }
}
