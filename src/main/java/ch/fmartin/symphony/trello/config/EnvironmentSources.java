package ch.fmartin.symphony.trello.config;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/// The ordered sources a workflow's environment references resolve from: the first source that
/// sets a non-blank value wins. Local runs use the shell environment first and one env file second,
/// so a real environment variable takes precedence over the file. The result keeps the winning
/// source, because a Trello key and token belong to the endpoint that source names.
public final class EnvironmentSources implements Function<String, Optional<String>> {
    private final List<EnvironmentSource> sources;

    private EnvironmentSources(List<EnvironmentSource> sources) {
        this.sources = sources;
    }

    public static EnvironmentSources of(EnvironmentSource... sources) {
        return new EnvironmentSources(List.of(sources));
    }

    public EnvironmentSources snapshot() {
        return new EnvironmentSources(
                sources.stream().map(EnvironmentSource::snapshot).toList());
    }

    public Set<Path> files() {
        Set<Path> files = new HashSet<>();
        for (EnvironmentSource source : sources) {
            source.filePath().ifPresent(files::add);
        }
        return Set.copyOf(files);
    }

    public Optional<EnvironmentValue> lookup(String name) {
        return sources.stream().flatMap(source -> source.lookup(name).stream()).findFirst();
    }

    /// The value of `name` in every source that sets one, also those that an earlier source overrides.
    public List<String> everyValue(String name) {
        return sources.stream().flatMap(source -> source.value(name).stream()).toList();
    }

    @Override
    public Optional<String> apply(String name) {
        return lookup(name).map(EnvironmentValue::value);
    }
}
