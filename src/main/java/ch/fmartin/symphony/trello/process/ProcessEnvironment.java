package ch.fmartin.symphony.trello.process;

import static com.google.common.collect.ImmutableSet.toImmutableSet;

import ch.fmartin.symphony.trello.TrelloEnvironment;
import ch.fmartin.symphony.trello.config.EffectiveConfig;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

public final class ProcessEnvironment {
    private static final Set<String> DEFAULT_SECRET_ENVIRONMENT_VARIABLES =
            Set.of(TrelloEnvironment.API_KEY, TrelloEnvironment.API_TOKEN);
    /// A shorter value also occurs inside unrelated variables such as `PATH`. Trello issues keys
    /// and tokens of 32 characters and more.
    private static final int SHORTEST_MATCHED_CREDENTIAL = 8;

    private ProcessEnvironment() {}

    public static void removeDefaultSecrets(ProcessBuilder processBuilder) {
        removeDefaultSecrets(processBuilder.environment());
    }

    static void removeDefaultSecrets(Map<String, String> environment) {
        DEFAULT_SECRET_ENVIRONMENT_VARIABLES.forEach(environment::remove);
    }

    public static void removeSecrets(ProcessBuilder builder, EffectiveConfig config) {
        removeSecrets(builder.environment(), config);
    }

    static void removeSecrets(Map<String, String> environment, EffectiveConfig config) {
        removeDefaultSecrets(environment);
        environment.remove("BASH_ENV");
        environment.remove("ENV");
        config.credentialSources().environmentVariables().forEach(environment::remove);
        variablesContainingCredentials(environment, config).forEach(environment::remove);
    }

    /// The names of the variables whose value contains the config's resolved Trello key or token.
    /// Callers can keep the names after they drop the config with the secret values.
    public static Set<String> variablesContainingCredentials(Map<String, String> environment, EffectiveConfig config) {
        return environment.entrySet().stream()
                .filter(variable -> containsSecret(
                                variable.getValue(), config.tracker().apiKey())
                        || containsSecret(variable.getValue(), config.tracker().apiToken()))
                .map(Map.Entry::getKey)
                .collect(toImmutableSet());
    }

    private static boolean containsSecret(String value, @Nullable String secret) {
        return secret != null
                && secret.length() >= SHORTEST_MATCHED_CREDENTIAL
                && !secret.isBlank()
                && value.contains(secret);
    }

    /// Stops Git repository discovery from ascending above the given boundary directory, so
    /// per-card workspaces without a task repository do not inherit an unrelated parent Git
    /// repository such as the operator's home directory.
    public static void limitGitDiscovery(ProcessBuilder processBuilder, Path boundary) {
        limitGitDiscovery(processBuilder.environment(), boundary);
    }

    static void limitGitDiscovery(Map<String, String> environment, Path boundary) {
        environment.put(
                "GIT_CEILING_DIRECTORIES", boundary.toAbsolutePath().normalize().toString());
    }
}
