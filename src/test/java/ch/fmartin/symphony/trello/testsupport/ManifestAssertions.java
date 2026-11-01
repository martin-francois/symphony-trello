package ch.fmartin.symphony.trello.testsupport;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

public final class ManifestAssertions {
    private static final ObjectMapper JSON = manifestMapper();

    private final Path path;
    private final List<ManifestBoard> boards;

    private ManifestAssertions(Path path) {
        this.path = path;
        try {
            this.boards = JSON.readValue(path.toFile(), ManifestDocument.class).boards();
        } catch (JacksonException e) {
            throw new UncheckedIOException("Could not read connected-board manifest " + path, new IOException(e));
        }
    }

    public static ManifestAssertions assertThatManifest(Path manifest) {
        return new ManifestAssertions(manifest);
    }

    public ManifestAssertions hasBoard(String name) {
        assertThat(boards).extracting(ManifestBoard::boardName).contains(name);
        return this;
    }

    public ManifestAssertions hasNoBoard(String name) {
        assertThat(boards).extracting(ManifestBoard::boardName).doesNotContain(name);
        return this;
    }

    public ManifestAssertions hasBoardWithPort(String name, int port) {
        assertThat(board(name).serverPort()).isEqualTo(port);
        return this;
    }

    public ManifestAssertions hasBoardId(String name, String id) {
        assertThat(board(name).boardId()).isEqualTo(id);
        return this;
    }

    public ManifestAssertions hasBoardKey(String name, String key) {
        assertThat(board(name).boardKey()).isEqualTo(key);
        return this;
    }

    public ManifestAssertions hasBoardUrl(String name, String url) {
        assertThat(board(name).boardUrl()).isEqualTo(url);
        return this;
    }

    public ManifestAssertions hasGithubEnabled(String name) {
        assertThat(board(name).githubEnabled())
                .as("GitHub integration for board <%s>", name)
                .isTrue();
        return this;
    }

    public ManifestAssertions hasGithubDisabled(String name) {
        assertThat(board(name).githubEnabled())
                .as("GitHub integration for board <%s>", name)
                .isFalse();
        return this;
    }

    public ManifestAssertions hasAdditionalWritableRoot(String boardName, Path root) {
        assertThat(board(boardName).additionalWritableRoots()).contains(root);
        return this;
    }

    public ManifestAssertions hasNoAdditionalWritableRoots(String boardName) {
        assertThat(board(boardName).additionalWritableRoots()).isEmpty();
        return this;
    }

    public ManifestAssertions hasDangerFullAccess(String boardName) {
        assertThat(board(boardName).dangerFullAccess())
                .as("danger-full-access for board <%s>", boardName)
                .isTrue();
        return this;
    }

    public ManifestAssertions hasNoDangerFullAccess(String boardName) {
        assertThat(board(boardName).dangerFullAccess())
                .as("danger-full-access for board <%s>", boardName)
                .isFalse();
        return this;
    }

    public ManifestAssertions hasWorkflowPath(String boardName, Path workflow) {
        assertThat(board(boardName).workflowPath()).isEqualTo(workflow);
        return this;
    }

    public ManifestAssertions hasEnvPath(String boardName, Path env) {
        assertThat(board(boardName).envPath()).isEqualTo(env);
        return this;
    }

    public ManifestAssertions hasWorkspaceRoot(String boardName, Path workspaceRoot) {
        assertThat(board(boardName).workspaceRoot()).isEqualTo(workspaceRoot);
        return this;
    }

    public ManifestAssertions hasBoardCount(int count) {
        assertThat(boards).hasSize(count);
        return this;
    }

    private ManifestBoard board(String name) {
        return boards.stream()
                .filter(board -> board.boardName().equals(name))
                .findAny()
                .orElseThrow(() -> new AssertionError("Expected board %s in %s".formatted(name, path)));
    }

    private static ObjectMapper manifestMapper() {
        return JsonMapper.builder()
                .addModule(new SimpleModule().addDeserializer(Path.class, new PathDeserializer()))
                .build();
    }

    private static final class PathDeserializer extends ValueDeserializer<Path> {
        @Override
        public Path deserialize(JsonParser parser, DeserializationContext context) {
            String value = parser.getValueAsString();
            if (value == null) {
                return null;
            }
            if (value.startsWith("file:")) {
                return Path.of(URI.create(value));
            }
            return Path.of(value);
        }
    }

    private record ManifestDocument(List<ManifestBoard> boards) {
        private ManifestDocument {
            boards = boards == null ? List.of() : List.copyOf(boards);
        }
    }

    private record ManifestBoard(
            String boardId,
            String boardKey,
            String boardName,
            String boardUrl,
            Path workflowPath,
            Path envPath,
            Path workspaceRoot,
            int serverPort,
            boolean githubEnabled,
            List<Path> additionalWritableRoots,
            boolean dangerFullAccess,
            Path sourceWorkflowPath) {
        private ManifestBoard {
            additionalWritableRoots =
                    additionalWritableRoots == null ? List.of() : List.copyOf(additionalWritableRoots);
        }
    }
}
