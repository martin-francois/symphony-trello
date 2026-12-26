package ch.fmartin.symphony.trello.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ch.fmartin.symphony.trello.config.ConfigResolver;
import ch.fmartin.symphony.trello.config.EnvironmentSource;
import ch.fmartin.symphony.trello.config.EnvironmentSources;
import ch.fmartin.symphony.trello.workflow.WorkflowDefinition;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class ProcessEnvironmentTest {

    @Test
    void removesDefaultTrelloSecretsWithoutChangingOtherEnvironment() {
        // given
        Map<String, String> environment = new HashMap<>();
        environment.put("PATH", "/usr/bin");
        environment.put("TRELLO_API_KEY", "key");
        environment.put("TRELLO_API_TOKEN", "token");

        // when
        ProcessEnvironment.removeDefaultSecrets(environment);

        // then
        assertThat(environment)
                .containsEntry("PATH", "/usr/bin")
                .doesNotContainKeys("TRELLO_API_KEY", "TRELLO_API_TOKEN");
    }

    @TempDir
    Path tempDir;

    @Test
    void removesCustomCredentialNamesAndAliasesContainingResolvedValues() {
        // given
        Map<String, String> environment = new HashMap<>(Map.of(
                "PATH",
                "/usr/bin",
                "CUSTOM_TOKEN",
                "synthetic-token",
                "ALIASED_TOKEN",
                "prefix-synthetic-token-suffix",
                "ALIASED_KEY",
                "synthetic-key",
                "TRELLO_API_KEY",
                "unused-key"));
        var resolver = new ConfigResolver(EnvironmentSources.of(EnvironmentSource.shellEnvironment(environment)));
        var config = resolver.resolve(new WorkflowDefinition(
                tempDir.resolve("WORKFLOW.md"),
                Map.of("tracker", Map.of("api_key", "synthetic-key", "api_token", "$CUSTOM_TOKEN")),
                ""));

        // when
        ProcessEnvironment.removeSecrets(environment, config);

        // then
        assertThat(environment).containsExactlyEntriesOf(Map.of("PATH", "/usr/bin"));
    }

    @CsvSource({"'        ','        '", "'',''", "/usr,1"})
    @ParameterizedTest(name = "credentials [{0}] and [{1}]")
    void keepsUnrelatedVariablesWhenACredentialIsTooShortOrBlankToIdentifyThem(String apiKey, String apiToken) {
        // given
        Map<String, String> unrelated = Map.of("PATH", "/usr/bin", "SHLVL", "1", "BANNER", "wide        gap");
        Map<String, String> environment = new HashMap<>(unrelated);
        var config = new ConfigResolver(name -> Optional.empty())
                .resolve(new WorkflowDefinition(
                        tempDir.resolve("WORKFLOW.md"),
                        Map.of("tracker", Map.of("api_key", apiKey, "api_token", apiToken)),
                        ""));

        // when
        ProcessEnvironment.removeSecrets(environment, config);

        // then
        assertThat(environment).containsExactlyInAnyOrderEntriesOf(unrelated);
    }

    @Test
    void limitGitDiscoverySetsCeilingDirectory() {
        // given
        Map<String, String> environment = new HashMap<>();

        // when
        ProcessEnvironment.limitGitDiscovery(environment, tempDir.resolve("workspaces"));

        // then
        assertThat(environment)
                .containsEntry(
                        "GIT_CEILING_DIRECTORIES",
                        tempDir.resolve("workspaces")
                                .toAbsolutePath()
                                .normalize()
                                .toString());
    }

    @Test
    void limitGitDiscoveryStopsRepositoryDiscoveryAboveWorkspacesRoot() throws Exception {
        // given
        assumeTrue(gitAvailable(), "git is required for this discovery boundary test");
        Path parentRepo = tempDir.resolve("parent-repo");
        Path workspacesRoot = parentRepo.resolve("workspaces");
        Path workspace = workspacesRoot.resolve("TRELLO-SYNTH001");
        Files.createDirectories(workspace);
        runProcess(parentRepo, Map.of(), "git", "init", "--quiet", ".");

        // when
        ProcessResult unbounded = runProcess(workspace, Map.of(), "git", "rev-parse", "--show-toplevel");
        ProcessResult bounded = runProcess(
                workspace,
                Map.of(
                        "GIT_CEILING_DIRECTORIES",
                        workspacesRoot.toAbsolutePath().normalize().toString()),
                "git",
                "rev-parse",
                "--show-toplevel");

        // then
        assertThat(unbounded.exitCode()).isZero();
        assertThat(unbounded.stdout().trim()).isEqualTo(parentRepo.toRealPath().toString());
        assertThat(bounded.exitCode()).isNotZero();
    }

    private static boolean gitAvailable() {
        try {
            return new ProcessBuilder("git", "--version").start().waitFor() == 0;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    private record ProcessResult(int exitCode, String stdout) {}

    private static ProcessResult runProcess(Path cwd, Map<String, String> extraEnvironment, String... command)
            throws IOException, InterruptedException {
        ProcessBuilder builder =
                new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true);
        builder.environment().putAll(extraEnvironment);
        Process process = builder.start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        return new ProcessResult(exitCode, output);
    }
}
