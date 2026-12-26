package ch.fmartin.symphony.trello.setup;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class UpdateRestartRecordTest {
    @TempDir
    Path configDir;

    private Path file;
    private Path first;
    private Path second;

    @BeforeEach
    void setUp() {
        file = configDir.resolve("update-restart-workflows.txt");
        first = configDir.resolve("WORKFLOW.first.md");
        second = configDir.resolve("WORKFLOW.second.md");
    }

    @Test
    void forgetsOnlyTheNamedWorkflow() throws Exception {
        // given
        Files.write(file, List.of(first.toString(), second.toString()));

        // when
        new UpdateRestartRecord(configDir).forget(first);

        // then
        assertThat(file).content().isEqualToIgnoringNewLines(second.toString());
        assertThat(configDir).isDirectoryNotContaining("glob:**.tmp");
    }

    @Test
    void forgetsAWorkflowRecordedInAnotherSpelling() throws Exception {
        // given
        Files.write(file, List.of(configDir + "/./WORKFLOW.first.md"));

        // when
        new UpdateRestartRecord(configDir).forget(first);

        // then
        assertThat(file).doesNotExist();
    }

    @Test
    void leavesARecordOfOtherWorkflowsAndAMissingRecordAlone() throws Exception {
        // given
        var record = new UpdateRestartRecord(configDir);
        record.forget(first);
        boolean createdByForget = Files.exists(file);
        Files.write(file, List.of(second.toString()));

        // when
        record.forget(first);

        // then
        assertThat(createdByForget)
                .as("forgetting without a record creates none")
                .isFalse();
        assertThat(file).content().isEqualToIgnoringNewLines(second.toString());
    }
}
