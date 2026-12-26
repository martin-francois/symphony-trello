package ch.fmartin.symphony.trello.workspace;

import ch.fmartin.symphony.trello.config.EffectiveConfig;
import ch.fmartin.symphony.trello.process.ProcessEnvironment;
import ch.fmartin.symphony.trello.process.RuntimeProcessShutdown;
import ch.fmartin.symphony.trello.setup.ConnectedWorkflowResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;
import org.jboss.logging.Logger;
import org.jspecify.annotations.Nullable;

@ApplicationScoped
public class HookRunner {
    private static final Logger LOG = Logger.getLogger(HookRunner.class);
    private static final int LOG_OUTPUT_LIMIT = 4_096;

    private final UnaryOperator<EffectiveConfig> credentialProtection;

    @Inject
    public HookRunner(ConnectedWorkflowResolver connectedWorkflows) {
        this(connectedWorkflows::protectHook);
    }

    /// @param credentialProtection adds the credential sources known when a hook runs, because a
    ///     hook can run long after its config was resolved
    public HookRunner(UnaryOperator<EffectiveConfig> credentialProtection) {
        this.credentialProtection = credentialProtection;
    }

    public void runRequired(String name, @Nullable String script, Path cwd, EffectiveConfig config) {
        if (script == null || script.isBlank()) {
            return;
        }
        HookResult result = run(name, script, cwd, config);
        if (!result.success()) {
            throw new WorkspaceException("hook_failed", "Hook " + name + " failed: " + result.summary());
        }
    }

    public void runBestEffort(String name, @Nullable String script, @Nullable Path cwd, EffectiveConfig config) {
        if (script == null || script.isBlank() || cwd == null) {
            return;
        }
        HookResult result = run(name, script, cwd, config);
        if (!result.success()) {
            LOG.warnf("hook=%s outcome=failed reason=%s", name, result.summary());
        }
    }

    private HookResult run(String name, String script, Path cwd, EffectiveConfig config) {
        LOG.infof("hook=%s cwd=%s outcome=started", name, cwd);
        Process process;
        try {
            ProcessBuilder processBuilder = new ProcessBuilder(List.of("bash", "-c", script))
                    .directory(cwd.toFile())
                    .redirectErrorStream(true);
            ProcessEnvironment.removeSecrets(processBuilder, credentialProtection.apply(config));
            Path workspaceParent = cwd.toAbsolutePath().normalize().getParent();
            if (workspaceParent != null) {
                ProcessEnvironment.limitGitDiscovery(processBuilder, workspaceParent);
            }
            process = processBuilder.start();
        } catch (IOException e) {
            return HookResult.failure("start_failed: " + e.getMessage());
        }
        try {
            boolean finished = process.waitFor(config.hooks().timeout());
            if (!finished) {
                return HookResult.failure(
                        "timeout after " + config.hooks().timeout().toMillis() + " ms");
            }
            String output = truncate(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            if (process.exitValue() == 0) {
                LOG.infof("hook=%s cwd=%s outcome=completed", name, cwd);
                return HookResult.success(output);
            }
            return HookResult.failure("exit_code=" + process.exitValue() + " output=" + output);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return HookResult.failure("interrupted");
        } catch (IOException e) {
            return HookResult.failure("output_read_failed: " + e.getMessage());
        } finally {
            RuntimeProcessShutdown.stop(process);
        }
    }

    private static String truncate(String output) {
        if (output == null || output.length() <= LOG_OUTPUT_LIMIT) {
            return output;
        }
        return output.substring(0, LOG_OUTPUT_LIMIT) + "...";
    }

    private record HookResult(boolean success, String summary) {
        static HookResult success(String output) {
            return new HookResult(true, output);
        }

        static HookResult failure(String reason) {
            return new HookResult(false, reason);
        }
    }
}
