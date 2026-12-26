package ch.fmartin.symphony.trello.setup;

import ch.fmartin.symphony.trello.process.PlatformEnvironment;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/// Same-folder temporary files and atomic replacement for setup-owned files next to a workflow or in
/// the config directory. Keeping the temporary file in the target's folder keeps the final move on one
/// file system, so it can be atomic.
@NullMarked
final class AtomicFiles {
    private static final Duration BUSY_TARGET_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration BUSY_TARGET_RETRY_DELAY = Duration.ofMillis(10);

    private AtomicFiles() {}

    static Path siblingTemporaryFile(Path target) throws IOException {
        Path parent = target.toAbsolutePath().normalize().getParent();
        if (parent == null) {
            throw new IOException("the file has no parent folder");
        }
        return Files.createTempFile(parent, "." + PathNames.fileName(target) + ".", ".tmp");
    }

    /// Moves `source` over `target` atomically. Moving replaces a link at `target` instead of writing
    /// through it. Windows denies the move while another process reads or replaces `target`, which
    /// takes only a moment, so the move is retried there for a short time.
    static void replace(Path source, Path target) throws IOException {
        boolean busyTargetDeniesAccess = PlatformEnvironment.current().windows();
        long deadline = System.nanoTime() + BUSY_TARGET_TIMEOUT.toNanos();
        while (true) {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AtomicMoveNotSupportedException e) {
                throw new IOException("atomic replacement is not supported in this folder", e);
            } catch (AccessDeniedException denied) {
                if (!busyTargetDeniesAccess || System.nanoTime() - deadline >= 0 || !waitForBusyTarget()) {
                    throw denied;
                }
            }
        }
    }

    /// Returns false when the thread was interrupted, which ends the retries.
    private static boolean waitForBusyTarget() {
        try {
            Thread.sleep(BUSY_TARGET_RETRY_DELAY);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /// Deletes a leftover temporary file. A failure leaves a hidden file behind, which is harmless and
    /// must not hide the result of the operation that created it.
    static boolean deleteQuietly(@Nullable Path path) {
        if (path == null) {
            return false;
        }
        try {
            return Files.deleteIfExists(path);
        } catch (IOException e) {
            return false;
        }
    }
}
