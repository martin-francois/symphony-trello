package ch.fmartin.symphony.trello.setup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/// Trusted lifecycle metadata stays in the helper's private directory. It survives stop so an
/// installer can restart every initialized manifest after replacing the application.
final class CardHelperInstallations {
    private static final String FILE_NAME = "installation.json";

    private CardHelperInstallations() {}

    static void save(LocalWorkerPaths paths, CardHelperFiles files) throws IOException {
        var registration = new Registration(
                paths.configDir().toString(), paths.manifestPath().toString());
        CardHelperFiles.publish(
                files.privateState(),
                files.privateState().resolve(FILE_NAME),
                CardHelperProtocol.json().writeValueAsBytes(registration),
                CardHelperProtocol.MAX_REQUEST_BYTES);
    }

    /// Returns the initialized installations of the selected config directory with the paths that
    /// were recorded. A recorded directory can lead elsewhere now, for example after it was moved and
    /// replaced by a link, so its helper is found by comparing what both paths lead to.
    static List<LocalWorkerPaths> find(LocalWorkerPaths paths) throws IOException {
        Path home = paths.stateHome().resolve("card-helper");
        if (!Files.exists(home, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        if (!Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS)) {
            throw invalid();
        }
        Path selected = CardHelperFiles.resolve(paths).configDir();
        List<LocalWorkerPaths> result = new ArrayList<>();
        try (var directories = Files.newDirectoryStream(home)) {
            for (Path root : directories) {
                if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                var files = new CardHelperFiles(root);
                Path metadata = files.privateState().resolve(FILE_NAME);
                if (!Files.exists(metadata, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (!Files.isDirectory(files.privateState(), LinkOption.NOFOLLOW_LINKS)) {
                    throw invalid();
                }
                Registration registration = CardHelperProtocol.read(
                        CardHelperProtocol.json(),
                        CardHelperFiles.read(metadata, CardHelperProtocol.MAX_REQUEST_BYTES),
                        Registration.class);
                if (registration == null || registration.configDir() == null || registration.manifestPath() == null) {
                    throw invalid();
                }
                LocalWorkerPaths installation = new LocalWorkerPaths(
                                paths.appHome(),
                                Path.of(registration.configDir())
                                        .toAbsolutePath()
                                        .normalize(),
                                paths.workspaceRoot(),
                                paths.stateHome())
                        .withManifestPath(Path.of(registration.manifestPath()));
                if (!CardHelperFiles.resolve(installation).configDir().equals(selected)) {
                    continue;
                }
                if (!CardHelperFiles.identifiedBy(installation).root().equals(root)) {
                    throw invalid();
                }
                result.add(installation);
            }
        }
        return List.copyOf(result);
    }

    private static IOException invalid() {
        return new IOException(
                "cannot inspect card helper installations: repair the private lifecycle metadata before updating");
    }

    private record Registration(String configDir, String manifestPath) {}
}
