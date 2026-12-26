package ch.fmartin.symphony.trello.setup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

final class PathsEqual {
    /// Ends the search in a cycle of links.
    private static final int MAX_LINKS = 40;

    private PathsEqual() {}

    static boolean samePath(Path first, Path second) {
        return canonical(first).equals(canonical(second));
    }

    /// Resolves symlinks so selectors such as a symlinked workflow file match the connected board and
    /// managed worker of the real target path. A missing file resolves through its closest existing
    /// directory, and a link still names its target after the target was removed, because a connected
    /// board keeps its workflow path while the file is missing.
    static Path canonical(Path path) {
        return canonical(path.toAbsolutePath().normalize(), MAX_LINKS);
    }

    private static Path canonical(Path absolute, int remainingLinks) {
        try {
            return absolute.toRealPath();
        } catch (IOException missing) {
            Path parent = absolute.getParent();
            if (parent == null) {
                return absolute;
            }
            Path location = canonical(parent, remainingLinks).resolve(PathNames.fileName(absolute));
            return remainingLinks == 0 ? location : linkTarget(location, remainingLinks - 1);
        }
    }

    private static Path linkTarget(Path location, int remainingLinks) {
        try {
            Path target = Files.readSymbolicLink(location);
            return canonical(location.resolveSibling(target).normalize(), remainingLinks);
        } catch (IOException | UnsupportedOperationException notALink) {
            return location;
        }
    }
}
