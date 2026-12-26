package ch.fmartin.symphony.trello.setup;

import static org.assertj.core.api.Assertions.assertThat;

import ch.fmartin.symphony.trello.Sha3;
import ch.fmartin.symphony.trello.process.PlatformEnvironment;
import com.google.common.base.Splitter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

final class ManagedProcessStoreTest {
    @TempDir
    Path tempDir;

    @Test
    void namesManagedProcessFilesWithSha3WorkflowPathHash() throws Exception {
        // given
        Path stateHome = tempDir.resolve("state");
        Path workflow = tempDir.resolve("WORKFLOW.md");
        Files.writeString(workflow, "---\n---\n");
        String expectedHash = Sha3.sha3_256(workflow.toRealPath().toString()).substring(0, 12);

        // when
        ManagedProcessStore.ManagedProcessFiles files = new ManagedProcessStore(stateHome).files(workflow);

        // then
        assertThat(files.pidFile()).hasFileName("WORKFLOW.md." + expectedHash + ".pid");
        assertThat(files.stdoutLog()).hasFileName("WORKFLOW.md." + expectedHash + ".log");
        assertThat(files.stderrLog()).hasFileName("WORKFLOW.md." + expectedHash + ".err");
        assertThat(files.processLockFile()).hasFileName("WORKFLOW.md." + expectedHash + ".lock");
        assertThat(files.workflowPathFile()).hasFileName("WORKFLOW.md." + expectedHash + ".workflow");
    }

    private static List<String> supportedWorkflowNames() {
        return PlatformEnvironment.current().windows()
                ? List.of("WORKFLOW.md", "WORKFLOW .md")
                : List.of("WORKFLOW.md", "WORKFLOW .md", "WORKFLOW.md ", "WORK\u2028FLOW.md");
    }

    @MethodSource("supportedWorkflowNames")
    @ParameterizedTest
    void recordsTheWorkflowPathOfAStartAttemptAsGiven(String filename) throws Exception {
        // given
        Path stateHome = tempDir.resolve("state");
        Files.createDirectories(stateHome);
        Path realDir = tempDir.resolve("real");
        Files.createDirectories(realDir);
        Files.createSymbolicLink(tempDir.resolve("link"), realDir);
        Path workflow = tempDir.resolve("link").resolve(filename);
        Files.writeString(workflow, "---\n---\n");
        var store = new ManagedProcessStore(stateHome);

        // when
        store.recordStartAttempt(workflow, tempDir.resolve(".env"));

        // then
        assertThat(store.recordedWorkflowPaths())
                .as("the record keeps the symbolic link the start was given, like the tokens it printed")
                .containsExactly(workflow.toAbsolutePath().normalize());
        assertThat(store.files(workflow).workflowPathFile()).isRegularFile();
        assertThat(store.stoppableFiles()).containsExactly(store.files(workflow));
    }

    @Test
    void remembersTheEnvFileOfTheLastStartAttempt() throws Exception {
        // given
        Path stateHome = Files.createDirectories(tempDir.resolve("state"));
        Path workflow = Files.writeString(tempDir.resolve("WORKFLOW.md"), "---\n---\n");
        var store = new ManagedProcessStore(stateHome);
        store.recordStartAttempt(workflow, tempDir.resolve(".env"));

        // when
        store.recordStartAttempt(
                workflow, tempDir.resolve("other").resolve("..").resolve(".env.override"));

        // then
        assertThat(store.recordedEnvPath(workflow)).hasValue(tempDir.resolve(".env.override"));
        assertThat(store.recordedWorkflowPaths()).containsExactly(workflow);
    }

    @Test
    void readsTheRecordOfAVersionThatDidNotStoreTheEnvFile() throws Exception {
        // given
        Path stateHome = Files.createDirectories(tempDir.resolve("state"));
        Path workflow = Files.writeString(tempDir.resolve("WORKFLOW.md"), "---\n---\n");
        var store = new ManagedProcessStore(stateHome);
        Files.writeString(store.files(workflow).workflowPathFile(), workflow.toString());

        // when
        var recorded = store.recordedWorkflowPaths();

        // then
        assertThat(recorded).containsExactly(workflow);
        assertThat(store.recordedEnvPath(workflow)).isEmpty();
    }

    @Test
    void readsTheEnvFileThatAStartThroughALinkRecorded() throws Exception {
        // given
        Path stateHome = Files.createDirectories(tempDir.resolve("state"));
        Path workflow = Files.writeString(
                Files.createDirectories(tempDir.resolve("real")).resolve("WORKFLOW.md"), "---\n---\n");
        Path linked = Files.createSymbolicLink(tempDir.resolve("link"), tempDir.resolve("real"))
                .resolve("WORKFLOW.md");
        var store = new ManagedProcessStore(stateHome);

        // when
        store.recordStartAttempt(linked, tempDir.resolve(".env.link"));

        // then
        assertThat(store.recordedWorkflowPaths()).containsExactly(linked);
        assertThat(store.recordedEnvPath(workflow)).hasValue(tempDir.resolve(".env.link"));
    }

    /// `W` is the workflow the record belongs to, `O` another one, `E` an env file, and `|` the
    /// character between the two paths.
    @ParameterizedTest
    @ValueSource(strings = {"relative.md|E", "|E", "O|E", "O", "W|", "W|relative.env", "W|E|E"})
    void ignoresAMalformedRecordAsAWhole(String template) throws Exception {
        // given
        Path stateHome = Files.createDirectories(tempDir.resolve("state"));
        Path workflow = Files.writeString(tempDir.resolve("WORKFLOW.md"), "---\n---\n");
        Path other = Files.writeString(tempDir.resolve("OTHER.md"), "---\n---\n");
        var store = new ManagedProcessStore(stateHome);
        Map<String, String> paths = Map.of(
                "W", workflow.toString(),
                "O", other.toString(),
                "E", tempDir.resolve(".env").toString());
        List<String> fields = new ArrayList<>();
        for (String field : Splitter.on('|').split(template)) {
            fields.add(paths.getOrDefault(field, field));
        }

        // when
        Files.writeString(store.files(workflow).workflowPathFile(), String.join("\0", fields));

        // then
        assertThat(store.recordedWorkflowPaths()).isEmpty();
        assertThat(store.recordedEnvPath(workflow)).isEmpty();
    }

    @Test
    void deletesTheRecordOfAStartAttempt() throws Exception {
        // given
        Path stateHome = tempDir.resolve("state");
        Files.createDirectories(stateHome);
        Path workflow = tempDir.resolve("WORKFLOW.md");
        Files.writeString(workflow, "---\n---\n");
        var store = new ManagedProcessStore(stateHome);
        store.recordStartAttempt(workflow, tempDir.resolve(".env"));

        // when
        boolean deleted = store.deleteWorkflowPathRecord(store.files(workflow));

        // then
        assertThat(deleted).as("the record existed and is gone").isTrue();
        assertThat(store.recordedWorkflowPaths()).isEmpty();
    }

    @Test
    void listsNoRecordedWorkflowsWithoutAStateHome() throws Exception {
        // given
        var store = new ManagedProcessStore(tempDir.resolve("missing-state"));

        // when
        var recorded = store.recordedWorkflowPaths();

        // then
        assertThat(recorded).isEmpty();
    }

    @Test
    void skipsAnEmptyRecord() throws Exception {
        // given
        Path stateHome = tempDir.resolve("state");
        Files.createDirectories(stateHome);
        Files.writeString(stateHome.resolve("WORKFLOW.md.000000000000.workflow"), " \n");

        // when
        var recorded = new ManagedProcessStore(stateHome).recordedWorkflowPaths();

        // then
        assertThat(recorded).isEmpty();
    }
}
