package ch.fmartin.symphony.trello.workspace;

import ch.fmartin.symphony.trello.config.EffectiveConfig;
import ch.fmartin.symphony.trello.process.ProcessEnvironment;
import ch.fmartin.symphony.trello.process.RuntimeProcessShutdown;
import ch.fmartin.symphony.trello.setup.ConnectedWorkflowResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.UnaryOperator;
import org.jboss.logging.Logger;
import org.jspecify.annotations.Nullable;

@ApplicationScoped
public class HookRunner {
    private static final Logger LOG = Logger.getLogger(HookRunner.class);
    private static final int LOG_OUTPUT_LIMIT = 4_096;
    // Three UTF-8 bytes per UTF-16 code unit suffice to detect character-level truncation,
    // including one extra code unit beyond the preserved prefix.
    private static final int CAPTURE_BYTE_LIMIT = 3 * (LOG_OUTPUT_LIMIT + 1);
    private static final int READ_BUFFER_SIZE = 8_192;
    private static final Duration OUTPUT_POLL_INTERVAL = Duration.ofMillis(5);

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
        try (InputStream input = process.getInputStream()) {
            try {
                var captured = new ByteArrayOutputStream(CAPTURE_BYTE_LIMIT);
                boolean finished =
                        waitForAndCapture(process, input, config.hooks().timeout(), captured);
                String output = truncate(captured.toString(StandardCharsets.UTF_8));
                if (!finished) {
                    return HookResult.failure(
                            "timeout after " + config.hooks().timeout().toMillis() + " ms output=" + output);
                }
                if (process.exitValue() == 0) {
                    LOG.infof("hook=%s cwd=%s outcome=completed", name, cwd);
                    return HookResult.success(output);
                }
                return HookResult.failure("exit_code=" + process.exitValue() + " output=" + output);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return HookResult.failure("interrupted");
            } finally {
                // Confirm process shutdown before closing its output pipe.
                RuntimeProcessShutdown.stop(process);
            }
        } catch (IOException e) {
            return HookResult.failure("output_read_failed: " + e.getMessage());
        }
    }

    private static boolean waitForAndCapture(
            Process process, InputStream input, Duration timeout, ByteArrayOutputStream captured)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        byte[] buffer = new byte[READ_BUFFER_SIZE];
        while (true) {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            boolean exited = !process.isAlive();
            long remaining = deadline - System.nanoTime();
            // Drain a snapshot of available bytes without waiting for EOF. A descendant can
            // still hold the pipe open, so an unbounded read after exit would defeat the deadline.
            int available = input.available();
            if (available > 0) {
                drainAvailable(input, buffer, captured, available);
            }
            if (exited) {
                return true;
            }
            if (remaining <= 0) {
                return false;
            }
            if (available == 0) {
                process.waitFor(Duration.ofNanos(Math.min(remaining, OUTPUT_POLL_INTERVAL.toNanos())));
            }
        }
    }

    private static void drainAvailable(InputStream input, byte[] buffer, ByteArrayOutputStream captured, int available)
            throws IOException {
        int remaining = available;
        while (remaining > 0) {
            int count = input.read(buffer, 0, Math.min(buffer.length, remaining));
            if (count <= 0) {
                return;
            }
            int retained = Math.min(count, CAPTURE_BYTE_LIMIT - captured.size());
            captured.write(buffer, 0, retained);
            remaining -= count;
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
