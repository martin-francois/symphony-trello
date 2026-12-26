package ch.fmartin.symphony.trello.testsupport;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/// Runs commands in the sandbox of the installed Codex, because only Codex itself shows whether it can
/// enforce a generated permission profile.
public final class CodexSandbox {
    private CodexSandbox() {}

    /// Runs a shell script under the named profile of the given Codex configuration. The calling test
    /// is skipped where Codex or its sandbox is not available, for example in a container.
    public static CliRunResult run(String configuration, String profile, Path workingDirectory, String script)
            throws IOException, InterruptedException {
        Path home = Files.createTempDirectory(workingDirectory.getParent(), "codex-home-");
        assumeTrue(available(home, workingDirectory), "an installed Codex with a working sandbox is required");
        Files.writeString(home.resolve("config.toml"), configuration);
        return execute(home, workingDirectory, List.of("-P", profile, "bash", "-c", script));
    }

    private static boolean available(Path home, Path workingDirectory) throws InterruptedException {
        try {
            return execute(home, workingDirectory, List.of("-P", ":read-only", "true"))
                            .exitCode()
                    == 0;
        } catch (IOException notInstalled) {
            return false;
        }
    }

    private static CliRunResult execute(Path home, Path workingDirectory, List<String> arguments)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("codex", "sandbox"));
        command.addAll(arguments);
        Path stdout = Files.createTempFile(home, "sandbox-", ".stdout");
        Path stderr = Files.createTempFile(home, "sandbox-", ".stderr");
        var builder = new ProcessBuilder(command)
                .directory(workingDirectory.toFile())
                .redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile());
        builder.environment().put("CODEX_HOME", home.toString());
        Process process = builder.start();
        try {
            if (!process.waitFor(Duration.ofSeconds(30))) {
                throw new IOException("cannot run the Codex sandbox: it did not finish within thirty seconds");
            }
            return new CliRunResult(process.exitValue(), Files.readString(stdout), Files.readString(stderr));
        } finally {
            process.destroyForcibly();
        }
    }
}
