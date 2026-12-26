package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.SetupCliOptionNames.STATE_HOME;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.APP_HOME_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.CONFIG_DIR_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.MANIFEST_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.STATE_HOME_ENV;
import static ch.fmartin.symphony.trello.setup.SetupEnvironmentVariables.WORKSPACE_ROOT_ENV;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

record LocalWorkerPaths(Path appHome, Path configDir, Path workspaceRoot, Path stateHome, Path manifestPath) {
    LocalWorkerPaths(Path appHome, Path configDir, Path workspaceRoot, Path stateHome) {
        this(appHome, configDir, workspaceRoot, stateHome, configDir.resolve(ConnectedBoardManifest.FILE_NAME));
    }

    LocalWorkerPaths withManifestPath(Path manifest) {
        return new LocalWorkerPaths(
                appHome,
                configDir,
                workspaceRoot,
                stateHome,
                manifest.toAbsolutePath().normalize());
    }

    boolean usesDefaultManifest() {
        return manifestPath.equals(configDir.resolve(ConnectedBoardManifest.FILE_NAME));
    }

    private static final String APP_HOME_PROPERTY = "symphony.trello.app.home";

    static LocalWorkerPaths from(LocalSetup.Options options, Map<String, String> environment) {
        return from(
                Optional.empty(),
                Optional.of(options.configDir()),
                Optional.of(options.workspaceRoot()),
                options.stateHome(),
                environment);
    }

    /// Setup has already resolved its config directory. Keep the installation's state directory
    /// when setup uses that config; a separate config or manifest keeps its isolated state.
    static LocalWorkerPaths fromSetup(Path configDir, Path workspaceRoot, Map<String, String> environment) {
        return from(
                Optional.empty(), Optional.of(configDir), Optional.of(workspaceRoot), Optional.empty(), environment);
    }

    static LocalWorkerPaths from(
            Optional<Path> appHome,
            Optional<Path> configDir,
            Optional<Path> workspaceRoot,
            Optional<Path> stateHome,
            Map<String, String> environment) {
        return from(
                appHome,
                configDir,
                workspaceRoot,
                stateHome,
                environment,
                InstalledCliDefaults.InstalledPaths.from(environment));
    }

    static LocalWorkerPaths from(
            Optional<Path> appHome,
            Optional<Path> configDir,
            Optional<Path> workspaceRoot,
            Optional<Path> stateHome,
            Map<String, String> environment,
            InstalledCliDefaults.InstalledPaths installedPaths) {
        boolean explicitConfigDir = configDir.isPresent();
        Path resolvedConfigDir = configDir
                .or(() -> envPath(environment, CONFIG_DIR_ENV))
                .orElseGet(() -> Path.of("."))
                .toAbsolutePath()
                .normalize();
        Path resolvedAppHome = appHome.orElseGet(() -> defaultAppHome(environment))
                .toAbsolutePath()
                .normalize();
        Path resolvedWorkspaceRoot = workspaceRoot
                .or(() -> envPath(environment, WORKSPACE_ROOT_ENV))
                .orElseGet(() -> TrelloBoardSetup.defaultWorkspaceRoot(resolvedConfigDir, resolvedAppHome))
                .toAbsolutePath()
                .normalize();
        Path resolvedStateHome = stateHome
                .or(() -> userEnvironmentStateHome(environment, installedPaths))
                .or(() -> isolatedStateHome(explicitConfigDir, installedPaths, resolvedConfigDir))
                .or(() -> envPath(environment, STATE_HOME_ENV))
                .orElseGet(() -> resolvedConfigDir.resolveSibling("state"))
                .toAbsolutePath()
                .normalize();
        CliInputValidation.rejectExistingNonDirectoryPath("--config-dir", resolvedConfigDir);
        CliInputValidation.rejectExistingNonDirectoryPath("--workspace-root", resolvedWorkspaceRoot);
        CliInputValidation.rejectExistingNonDirectoryPath(STATE_HOME, resolvedStateHome);
        CliInputValidation.rejectExistingNonDirectoryPath("--app-home", resolvedAppHome);
        Path manifest = envPath(environment, MANIFEST_ENV)
                .orElseGet(() -> resolvedConfigDir.resolve(ConnectedBoardManifest.FILE_NAME));
        return new LocalWorkerPaths(resolvedAppHome, resolvedConfigDir, resolvedWorkspaceRoot, resolvedStateHome)
                .withManifestPath(manifest);
    }

    /// Managed workers inherit both directories from `LocalWorkerManager`; a process without them is
    /// a development or test run rather than part of an installation.
    static boolean managedWorkerEnvironmentPresent(Map<String, String> environment) {
        return envPath(environment, CONFIG_DIR_ENV).isPresent()
                && envPath(environment, STATE_HOME_ENV).isPresent();
    }

    /// Default connected-board manifest location for setup commands: the same configured or
    /// installed config directory that lifecycle commands resolve, never a path derived from a
    /// workflow file's parent directory.
    static Path defaultManifestPath(Map<String, String> environment) {
        return envPath(environment, CONFIG_DIR_ENV)
                .orElseGet(() -> Path.of("."))
                .toAbsolutePath()
                .normalize()
                .resolve(ConnectedBoardManifest.FILE_NAME);
    }

    Path defaultEnvPath() {
        return configDir.resolve(".env");
    }

    static Path defaultAppHome(Map<String, String> environment) {
        return propertyAppHome().or(() -> envPath(environment, APP_HOME_ENV)).orElseGet(() -> Path.of("."));
    }

    static Path defaultWorkspaceRoot(Path configDir, Map<String, String> environment) {
        return envPath(environment, WORKSPACE_ROOT_ENV)
                .orElseGet(() -> TrelloBoardSetup.defaultWorkspaceRoot(configDir, defaultAppHome(environment)));
    }

    private static Optional<Path> propertyAppHome() {
        String value = System.getProperty(APP_HOME_PROPERTY);
        return value == null || value.isBlank() ? Optional.empty() : Optional.of(Path.of(value));
    }

    private static Optional<Path> envPath(Map<String, String> environment, String name) {
        String value = environment.get(name);
        return value == null || value.isBlank() ? Optional.empty() : Optional.of(Path.of(value));
    }

    private static Optional<Path> userEnvironmentStateHome(
            Map<String, String> environment, InstalledCliDefaults.InstalledPaths installedPaths) {
        return installedPaths.stateHomeFromUserEnvironment() ? envPath(environment, STATE_HOME_ENV) : Optional.empty();
    }

    private static Optional<Path> isolatedStateHome(
            boolean explicitConfigDir, InstalledCliDefaults.InstalledPaths installedPaths, Path resolvedConfigDir) {
        // Presence of --config-dir is not enough to isolate: installer defaults inject the
        // installed config dir, and that layout must keep XDG/installed state home.
        if (!explicitConfigDir || installedPaths.matchesInstalledConfigDir(resolvedConfigDir)) {
            return Optional.empty();
        }
        return Optional.of(resolvedConfigDir.resolveSibling("state"));
    }
}
