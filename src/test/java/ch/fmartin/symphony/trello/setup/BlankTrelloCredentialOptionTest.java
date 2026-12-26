package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.CliExitCodes.SETUP_FAILURE;
import static ch.fmartin.symphony.trello.testsupport.TestRepositoryUrls.HTTPS;
import static org.assertj.core.api.Assertions.assertThat;

import ch.fmartin.symphony.trello.testsupport.CliRunResult;
import ch.fmartin.symphony.trello.testsupport.SetupRunResult;
import ch.fmartin.symphony.trello.testsupport.TestEnv;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/// A script that passes an unset variable, such as `--key "$KEY"`, must learn which option is
/// empty. Falling back to a stored credential could act on the wrong Trello account.
final class BlankTrelloCredentialOptionTest extends LocalSetupFixtureSupport {
    private static final String ENV_FILE = "<envFile>";
    private static final String OTHER_CREDENTIAL = "synthetic-direct-credential";

    @MethodSource("blankCredentialCommands")
    @ParameterizedTest
    void rejectsABlankCredentialOptionBeforeAnyTrelloRequest(Scenario scenario) throws Exception {
        // given
        givenStoredCredentials();
        List<String> args = new ArrayList<>(scenario.command());
        args.addAll(scenario.credentialArgs());
        args.addAll(List.of("--endpoint", endpoint()));
        args.replaceAll(arg -> arg.equals(ENV_FILE) ? fixture.envPath().toString() : arg);

        // when
        CliRunResult result = runMain(args.toArray(String[]::new));

        // then
        result.assertFailure(SETUP_FAILURE)
                .stderrContains("setup_failed code=setup_invalid_arguments message=" + scenario.blankOption()
                        + " must not be empty.")
                .stderrDoesNotContain(OTHER_CREDENTIAL, "Troubleshooting report written");
        assertThat(trello.memberLookups()).isEmpty();
        assertThat(trello.workspaceLookups()).isEmpty();
        assertThat(trello.boardLookups()).isEmpty();
    }

    private static Stream<Scenario> blankCredentialCommands() {
        List<List<String>> commands = List.of(
                List.of("new-board", "--name", "Queue", "--env", ENV_FILE),
                List.of("import-board", "--board", "abc123", "--env", ENV_FILE),
                List.of("list-workspaces", "--env", ENV_FILE),
                List.of("tutorial", "--env", ENV_FILE),
                List.of("tutorial", "--offer", "--env", ENV_FILE),
                List.of("setup-local", "--non-interactive"),
                List.of("setup-local", "--dry-run"),
                List.of("setup-local", "check"),
                List.of("setup-local", "configure-github", "--non-interactive"));
        return commands.stream()
                .flatMap(command -> Stream.of(
                        new Scenario(command, "--key", List.of("--key", "", "--token", OTHER_CREDENTIAL)),
                        new Scenario(command, "--key", List.of("--key=", "--token", OTHER_CREDENTIAL)),
                        new Scenario(command, "--key", List.of("--key", " \t", "--token", OTHER_CREDENTIAL)),
                        new Scenario(command, "--token", List.of("--key", OTHER_CREDENTIAL, "--token", "")),
                        new Scenario(command, "--token", List.of("--token="))));
    }

    @CsvSource({
        "check, --key, ''",
        "check, --token, ' '",
        "configure-github, --key, ' '",
        "configure-github, --token, ''"
    })
    @ParameterizedTest
    void aSubcommandValueDoesNotHideABlankOptionBeforeTheSubcommand(String subcommand, String option, String blank)
            throws Exception {
        // given
        givenStoredCredentials();

        // when
        CliRunResult result = runMain(
                "setup-local",
                "--endpoint",
                endpoint(),
                "--non-interactive",
                option,
                blank,
                subcommand,
                option,
                OTHER_CREDENTIAL);

        // then
        result.assertFailure(SETUP_FAILURE)
                .stderrContains("setup_failed code=setup_invalid_arguments message=" + option + " must not be empty.")
                .stderrDoesNotContain(OTHER_CREDENTIAL);
        assertThat(trello.memberLookups()).isEmpty();
    }

    @Test
    void interactiveSetupDoesNotPromptForABlankKeyOption() throws Exception {
        // given
        givenStoredCredentials();

        // when
        SetupRunResult result = runSetupWithInput(
                "typed-key\n",
                "--endpoint",
                endpoint(),
                "--key",
                "",
                "--token",
                "token",
                "--board-name",
                "Queue",
                "--repository-url",
                HTTPS,
                "--workflow",
                fixture.workflowPath().toString(),
                "--env",
                fixture.envPath().toString(),
                "--no-github");

        // then
        result.assertFailure(SETUP_FAILURE)
                .stdoutDoesNotContain("Trello API key")
                .stderrContains("--key must not be empty.");
        assertThat(trello.memberLookups()).isEmpty();
        assertThat(fixture.workflowPath()).doesNotExist();
    }

    private void givenStoredCredentials() throws IOException {
        Files.createDirectories(fixture.configDir());
        Files.writeString(fixture.envPath(), TestEnv.trelloCredentials() + "TRELLO_API_ENDPOINT=" + endpoint() + "\n");
    }

    private record Scenario(List<String> command, String blankOption, List<String> credentialArgs) {}
}
