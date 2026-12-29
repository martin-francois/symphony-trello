package ch.fmartin.symphony.trello.workflow;

import static ch.fmartin.symphony.trello.fuzz.WorkflowLoaderInvariants.MAX_MARKDOWN_BYTES;
import static ch.fmartin.symphony.trello.fuzz.WorkflowLoaderInvariants.assertWorkflowLoaderProperties;
import static ch.fmartin.symphony.trello.fuzz.WorkflowLoaderInvariants.hasTrailingDocumentContent;
import static ch.fmartin.symphony.trello.fuzz.WorkflowLoaderInvariants.parse;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;

import ch.fmartin.symphony.trello.fuzz.WorkflowConfigInvariants;
import ch.fmartin.symphony.trello.fuzz.WorkflowLoaderInvariants.LoadResult;
import ch.fmartin.symphony.trello.testsupport.FuzzIsolationExtension;
import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(FuzzIsolationExtension.class)
@Isolated
final class WorkflowLoaderFuzzTest {
    private static final Path STANDALONE_SEED_CORPUS = Path.of("oss-fuzz/corpora/WorkflowLoaderFuzzer");
    private static final int DEEP_NESTING_LEVELS = 4_000;
    // Enough "?," pairs that the config has more nodes than the input has bytes.
    private static final int EXPLICIT_EMPTY_KEYS = 40;

    @TempDir
    Path tempDir;

    private final WorkflowLoader loader = new WorkflowLoader();

    @ParameterizedTest
    @ValueSource(strings = {"\"\\x", "\"\\u", "\"\\U", "\"\\UFFFFFFFF\"", "\"\\U00110000\""})
    void malformedEscapesDoNotCrashTheDocumentBoundaryOracle(String malformedYaml) {
        // given
        String afterDocumentEnd = "a: 1\n...\n" + malformedYaml;

        // when
        boolean malformedFirstDocument = hasTrailingDocumentContent(malformedYaml);
        boolean malformedTrailingContent = hasTrailingDocumentContent(afterDocumentEnd);

        // then
        assertThat(malformedFirstDocument)
                .as("an invalid first document does not imply trailing content")
                .isFalse();
        assertThat(malformedTrailingContent)
                .as("malformed content after a document end remains trailing content")
                .isTrue();
    }

    @FuzzTest(maxDuration = "10s", maxExecutions = 20_000)
    void workflowLoaderHandlesArbitraryWorkflowBytes(FuzzedDataProvider data) {
        // given
        byte[] candidate = data.consumeBytes(MAX_MARKDOWN_BYTES);

        // when
        LoadResult result = parse(loader, candidate);

        // then
        assertWorkflowLoaderProperties(loader, candidate, result);
        if (result.definition() != null) {
            WorkflowConfigInvariants.assertResolutionProperties(result.definition());
        }
    }

    @MethodSource("workflowBytes")
    @ParameterizedTest
    @SuppressWarnings("JUnitValueSource")
    void workflowLoaderSeedsHandleKnownBoundaries(byte[] markdown) {
        // given
        byte[] candidate = markdown;

        // when
        LoadResult result = parse(loader, candidate);

        // then
        assertWorkflowLoaderProperties(loader, candidate, result);
        if (result.definition() != null) {
            WorkflowConfigInvariants.assertResolutionProperties(result.definition());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u0085", "\u2028", "\u2029"})
    void unicodeBreaksDoNotEndYamlComments(String separator) {
        // given
        byte[] markdown = bytes("""
                ---
                a: b # comment%1$sa: c
                ... # comment%1$s\t---
                ---
                Body
                """.formatted(separator));

        // when
        LoadResult result = parse(loader, markdown);

        // then
        assertThat(result.definition())
                .isNotNull()
                .extracting(WorkflowDefinition::config)
                .isEqualTo(Map.of("a", "b"));
        assertWorkflowLoaderProperties(loader, markdown, result);
    }

    // Maven maps the standalone seeds by class and method name, so renames must keep the copy intact.
    @Test
    void standaloneSeedCorpusReplaysAsFuzzTestInputs() throws IOException {
        // given
        String inputsDirectory = WorkflowLoaderFuzzTest.class.getSimpleName() + "Inputs/" + fuzzTestMethodName();
        List<String> seeds = new ArrayList<>();

        // when
        try (DirectoryStream<Path> files = Files.newDirectoryStream(STANDALONE_SEED_CORPUS)) {
            for (Path file : files) {
                seeds.add(file.getFileName().toString());
            }
        }

        // then
        assertThat(seeds)
                .isNotEmpty()
                .allSatisfy(seed -> assertThat(WorkflowLoaderFuzzTest.class.getResource(inputsDirectory + "/" + seed))
                        .as(seed)
                        .isNotNull());
    }

    private static String fuzzTestMethodName() {
        List<String> names = new ArrayList<>();
        for (Method method : WorkflowLoaderFuzzTest.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(FuzzTest.class)) {
                names.add(method.getName());
            }
        }
        if (names.size() != 1) {
            throw new IllegalStateException("Expected one @FuzzTest method but found " + names.size());
        }
        return names.getFirst();
    }

    @MethodSource("workflowBytes")
    @ParameterizedTest
    @SuppressWarnings("JUnitValueSource")
    void fileLoadMatchesInMemoryParse(byte[] markdown) throws IOException {
        // given
        Path workflow = tempDir.resolve("WORKFLOW.md");
        Files.write(workflow, markdown);

        // when
        String fromFile = LoadResult.of(() -> loader.load(workflow)).canonical();
        String fromMemory =
                LoadResult.of(() -> loader.parse(workflow, markdown)).canonical();

        // then
        assertThat(fromFile).isEqualTo(fromMemory);
        assertThat(workflow).hasBinaryContent(markdown);
    }

    @Test
    void nestingBeyondTheParserDepthLimitIsRejectedAsParseError() {
        // given
        byte[] candidate = nestedFrontMatter(DEEP_NESTING_LEVELS);

        // when
        LoadResult result = parse(loader, candidate);

        // then
        assertThat(result.failure())
                .as("deep nesting fails as a workflow error instead of overflowing the stack")
                .extracting(WorkflowException::code)
                .isEqualTo("workflow_parse_error");
    }

    private static Stream<Named<byte[]>> workflowBytes() {
        return Stream.of(
                named("empty file", bytes("")),
                named("valid front matter", bytes("""
                                ---
                                tracker:
                                  kind: trello
                                  board_id: board-1
                                ---
                                ## Work
                                """)),
                named("list front matter", bytes("---\n[]\n---\nBody\n")),
                named("empty key", bytes("---\n:\n---\nBody\n")),
                named(
                        "explicit empty keys in a flow sequence",
                        bytes("---\nx: [" + "?,".repeat(EXPLICIT_EMPTY_KEYS) + "?]\n---\n")),
                named("empty front matter", bytes("---\n---\nBody\n")),
                named("unclosed front matter", bytes("---\ntracker:\n  kind: trello\nBody\n")),
                named("CRLF and lone CR line ends", bytes("---\r\ntracker: {}\r---\r\n\r\nBody\rline\r\n")),
                named("binary scalar", bytes("---\nseed: !!binary aGVsbG8=\n---\nBody\n")),
                named("alias chain", bytes("---\na: &a [x, x, x]\nb: &b [*a, *a, *a]\nc: [*b, *b, *b]\n---\nBody\n")),
                // The root map is the first level.
                named(
                        "nesting at the parser depth limit",
                        nestedFrontMatter(WorkflowFrontMatterYaml.MAX_NESTING_DEPTH - 1)),
                named("nesting beyond the parser depth limit", nestedFrontMatter(DEEP_NESTING_LEVELS)),
                named("key with the non-specific tag", bytes("---\na:\n  ! <<: {b: 1}\n---\nBody\n")),
                named("repeated key with a line break", bytes("---\n\"a\\nb\": 1\n\"a\\nb\": 2\n---\nBody\n")),
                named(
                        "repeated nested key with a next-line character",
                        bytes("---\nc:\n  \"a\\Nb\": 1\n  \"a\\Nb\": 2\n---\nBody\n")),
                named("invalid UTF-8", new byte[] {(byte) 0xC3, 0x28}));
    }

    private static byte[] nestedFrontMatter(int lists) {
        return bytes("---\nx: " + "[".repeat(lists) + "]".repeat(lists) + "\n---\nBody\n");
    }

    private static byte[] bytes(String value) {
        return value.getBytes(UTF_8);
    }
}
