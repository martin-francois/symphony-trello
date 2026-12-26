package ch.fmartin.symphony.trello.setup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.abort;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class PathsEqualTest {
    @TempDir
    Path tempDir;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void linkMatchesItsTargetWhetherTheTargetExistsOrNot(boolean targetExists) throws IOException {
        // given
        Path directory = Files.createDirectory(tempDir.resolve("config"));
        Path target = directory.resolve("WORKFLOW.demo.md");
        Path relativeLink = symbolicLink(directory.resolve("custom.md"), Path.of("WORKFLOW.demo.md"));
        Path linkToLink = symbolicLink(tempDir.resolve("alias.md"), relativeLink);
        if (targetExists) {
            Files.createFile(target);
        }

        // when
        Path canonical = PathsEqual.canonical(linkToLink);

        // then
        assertThat(canonical).isEqualTo(PathsEqual.canonical(target));
        assertThat(PathsEqual.canonical(relativeLink)).isEqualTo(PathsEqual.canonical(target));
    }

    @Test
    void linkCycleEndsAtTheLink() throws IOException {
        // given
        Path cycle = symbolicLink(tempDir.resolve("cycle.md"), Path.of("cycle.md"));

        // when
        Path canonical = PathsEqual.canonical(cycle);

        // then
        assertThat(canonical).isEqualTo(tempDir.toRealPath().resolve("cycle.md"));
    }

    private static Path symbolicLink(Path link, Path target) {
        try {
            return Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException exception) {
            return abort("symbolic links are not available: " + exception.getMessage());
        }
    }
}
