package ch.fmartin.symphony.trello.setup;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/// The process environment with temporary directories for setup failure reports. With the defaults,
/// a test that provokes a failure puts the diagnostics key into the checkout and the report into a
/// `state` directory next to it.
final class FailureReportEnvironment {
    private FailureReportEnvironment() {}

    static Map<String, String> in(Path tempDir) {
        var environment = new HashMap<>(System.getenv());
        environment.put(SetupEnvironmentVariables.CONFIG_DIR_ENV, tempDir.toString());
        environment.put(
                SetupEnvironmentVariables.STATE_HOME_ENV, stateHome(tempDir).toString());
        return Map.copyOf(environment);
    }

    static Path stateHome(Path tempDir) {
        return tempDir.resolve("failure-report-state");
    }
}
