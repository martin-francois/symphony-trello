package ch.fmartin.symphony.trello.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NotLinkException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.Set;

/// Shared path rules for worker and external-client profiles. Nested denies must be collapsed:
/// bubblewrap cannot mount a denied file beneath an already denied directory.
public final class ProtectedPaths {
    private ProtectedPaths() {}

    /// Every spelling of the paths, for comparing whether one path contains another.
    public static Set<Path> aliases(Set<Path> paths) throws IOException {
        Set<Path> result = new HashSet<>();
        for (Path path : paths) {
            Path absolute = path.toAbsolutePath().normalize();
            result.add(absolute);
            result.add(real(absolute));
        }
        return Set.copyOf(result);
    }

    /// The spellings that a profile rule needs. On Linux, bubblewrap cannot mount a rule at a path
    /// that contains a link, so Codex would not start. The rule for the real path is enough there,
    /// because the kernel follows every link to the protected file. Seatbelt and the Windows sandbox
    /// get both spellings.
    public static Set<Path> enforceable(Set<Path> paths, boolean linux) throws IOException {
        if (!linux) {
            return aliases(paths);
        }
        Set<Path> result = new HashSet<>();
        for (Path path : paths) {
            result.add(real(path.toAbsolutePath().normalize()));
        }
        return Set.copyOf(result);
    }

    /// Whether an agent that can write to `writable` could replace a link that leads to one of the
    /// paths. The next session would then protect whatever the agent chose. A link inside a protected
    /// directory is safe, because the sandbox keeps that directory unchanged.
    public static boolean hasReplaceableLink(Set<Path> paths, Set<Path> writable) throws IOException {
        Set<Path> links = new HashSet<>();
        for (Path path : paths) {
            collectLinks(path.toAbsolutePath().normalize(), links);
        }
        Set<Path> writableAliases = aliases(writable);
        Set<Path> protectedAliases = aliases(paths);
        return links.stream()
                .anyMatch(link ->
                        writableAliases.stream().anyMatch(link::startsWith) && !hasAncestor(link, protectedAliases));
    }

    public static Set<Path> outermost(Set<Path> paths) {
        Set<Path> result = new HashSet<>(paths);
        result.removeIf(path -> hasAncestor(path, paths));
        return Set.copyOf(result);
    }

    private static boolean hasAncestor(Path path, Set<Path> paths) {
        return paths.stream().anyMatch(parent -> !parent.equals(path) && path.startsWith(parent));
    }

    /// The real path of the nearest existing ancestor with the missing rest. A missing file stays
    /// protected under the name that it will get.
    private static Path real(Path absolute) throws IOException {
        Path existing = absolute;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            throw new IOException("cannot protect path: no existing ancestor for " + absolute);
        }
        try {
            return existing.toRealPath().resolve(existing.relativize(absolute));
        } catch (IOException unresolvable) {
            throw new IOException(
                    "cannot protect configuration, credential or launch path: a link to it has no usable target; restore the target or configure the real path",
                    unresolvable);
        }
    }

    /// Adds the real location of every link that the path crosses, including links to links.
    private static void collectLinks(Path path, Set<Path> links) throws IOException {
        Path parent = path.getParent();
        if (parent == null) {
            return;
        }
        collectLinks(parent, links);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path directory = parent.toRealPath();
        Path location = directory.resolve(parent.relativize(path));
        if (leadsElsewhere(location) && links.add(location)) {
            collectLinks(directory.resolve(target(location)), links);
        }
    }

    /// Windows reports a directory junction as another file type instead of a symbolic link.
    private static boolean leadsElsewhere(Path location) throws IOException {
        var attributes = Files.readAttributes(location, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return attributes.isSymbolicLink()
                || (attributes.isOther() && !location.toRealPath().equals(location));
    }

    private static Path target(Path location) throws IOException {
        try {
            return Files.readSymbolicLink(location);
        } catch (NotLinkException junction) {
            return location.toRealPath();
        }
    }
}
