package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.SetupCliOptionNames.STATE_HOME;

import java.nio.file.Path;
import java.util.Optional;
import java.util.regex.Pattern;

final class ShellCommandRenderer {
    static final String DEFAULT_CLI_COMMAND = "symphony-trello";
    static final String SHELL_PROPERTY = "symphony.trello.shell";

    /// PowerShell also ends a single-quoted string at a typographic quote, as in `O\u2019Neil`.
    private static final Pattern POWERSHELL_SINGLE_QUOTE = Pattern.compile("['\\u2018-\\u201B]");

    /// Text that Bash, PowerShell, and cmd all pass on as one unchanged argument. An option name may
    /// start with a dash; PowerShell splits other text that does, as in `-a.b`.
    private static final Pattern PLAIN_ARGUMENT =
            Pattern.compile("--?[A-Za-z0-9][A-Za-z0-9-]*|[A-Za-z0-9_./:+][A-Za-z0-9_./:+-]*");

    private static final String CLI_COMMAND_PROPERTY = "symphony.trello.command";

    private ShellCommandRenderer() {}

    /// The command the installed wrapper was started with, or `symphony-trello` outside a wrapper.
    static String installedCliCommand() {
        String configured = SetupSystemProperties.get(CLI_COMMAND_PROPERTY);
        return configured == null || configured.isBlank() ? DEFAULT_CLI_COMMAND : configured;
    }

    /// Renders the `start` command for one workflow, without the options that select an installation.
    static String startCommand(String command, Path envPath, Path workflowPath, String shell) {
        return executable(command, shell) + " start --env " + argument(envPath.toString(), shell) + " --workflow "
                + argument(workflowPath.toString(), shell);
    }

    /// Renders the options that make a lifecycle command use the same config and state directories.
    static String configAndStateArguments(Path configDir, Optional<Path> stateHome, String shell) {
        return " --config-dir " + argument(configDir.toString(), shell)
                + stateHome
                        .map(path -> " " + STATE_HOME + " " + argument(path.toString(), shell))
                        .orElse("");
    }

    static String executable(String command, String shell) {
        if ("powershell".equalsIgnoreCase(shell) && !DEFAULT_CLI_COMMAND.equals(command)) {
            return "& " + argument(command, shell);
        }
        return DEFAULT_CLI_COMMAND.equals(command) ? command : argument(command, shell);
    }

    /// Quotes an argument only when a shell could read the plain text differently, so a command that
    /// is shown to people stays readable.
    static String argumentWhereNeeded(String value, String shell) {
        return isPlainArgument(value) ? value : argument(value, shell);
    }

    static boolean isPlainArgument(String value) {
        return PLAIN_ARGUMENT.matcher(value).matches();
    }

    static String argument(String value, String shell) {
        if ("powershell".equalsIgnoreCase(shell)) {
            return "'" + POWERSHELL_SINGLE_QUOTE.matcher(value).replaceAll("$0$0") + "'";
        }
        if ("cmd".equalsIgnoreCase(shell)) {
            return "\"" + value.replace("\"", "\\\"") + "\"";
        }
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
