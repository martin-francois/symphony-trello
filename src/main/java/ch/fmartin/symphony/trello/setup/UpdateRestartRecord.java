package ch.fmartin.symphony.trello.setup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import org.jspecify.annotations.NullMarked;

/// The workflows whose workers an installer update stopped and still has to start again. Both
/// installers write one workflow path per line before they stop a worker and restart the listed
/// workflows, also after an interrupted run. Starting or stopping a worker by hand settles what
/// that board should do, so it leaves the record; otherwise a later update would start a board that
/// someone stopped. See docs/adr/0166-replace-the-app-only-after-the-update-is-ready.md.
@NullMarked
final class UpdateRestartRecord {
    static final String FILE_NAME = "update-restart-workflows.txt";
    /// Set to [#STOP_FOR_UPDATE] while the installer itself stops workers, which must keep the record.
    static final String INSTALLER_UPDATE_ENV = "SYMPHONY_TRELLO_INSTALLER_UPDATE";

    static final String STOP_FOR_UPDATE = "stop";

    private final Path file;

    UpdateRestartRecord(Path configDir) {
        this.file = configDir.resolve(FILE_NAME);
    }

    void forget(Path workflowPath) throws IOException {
        if (!Files.isRegularFile(file)) {
            return;
        }
        List<String> recorded = Files.readAllLines(file);
        List<String> remaining =
                recorded.stream().filter(line -> !names(line, workflowPath)).toList();
        if (remaining.size() == recorded.size()) {
            return;
        }
        if (remaining.isEmpty()) {
            Files.deleteIfExists(file);
            return;
        }
        Path temporary = AtomicFiles.siblingTemporaryFile(file);
        try {
            Files.write(temporary, remaining);
            AtomicFiles.replace(temporary, file);
        } finally {
            AtomicFiles.deleteQuietly(temporary);
        }
    }

    private static boolean names(String line, Path workflowPath) {
        try {
            return PathsEqual.samePath(Path.of(line), workflowPath);
        } catch (InvalidPathException e) {
            return false;
        }
    }
}
