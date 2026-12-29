package ch.fmartin.symphony.trello.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.snakeyaml.engine.v2.common.FlowStyle;

final class WorkflowFrontMatterEditorTest {
    /// Two Java characters but one position for the YAML parser.
    private static final String SUPPLEMENTARY_CHARACTER = "\ud83d\ude80";

    /// `after` is both the intended settings and the exact text the edit must produce.
    private record EditCase(String description, String before, String after) {
        @Override
        public String toString() {
            return description;
        }
    }

    private static List<EditCase> edits() {
        return List.of(
                new EditCase("empty front matter", "", "\nserver:\n  port: 1"),
                new EditCase("comment-only front matter", "# note", "# note\nserver:\n  port: 1"),
                new EditCase("omitted value", "port: # note\nz: 1", "port: 2 # note\nz: 1"),
                new EditCase(
                        "omitted section",
                        "server: # note\n  # port: 1\nz: 1",
                        "server: # note\n  port: 2\n  # port: 1\nz: 1"),
                new EditCase("null section", "server: ~ # note\nz: 1", "server: # note\n  port: 2\nz: 1"),
                new EditCase("scalar section", "server: off", "server:\n  port: 2"),
                new EditCase("flow mapping value", "server: {port: 1, a: b} # note", "server: {port: 2, a: b} # note"),
                new EditCase("flow mapping entry", "server: {a: b}", "server: {a: b, \"port\": 2}"),
                new EditCase("empty flow mapping", "server: {}", "server: {\"port\": 2}"),
                new EditCase(
                        "flow mapping over several lines",
                        "server: {\n  a: b # note\n}",
                        "server: {\n  a: b, \"port\": 2 # note\n}"),
                new EditCase("whole front matter in flow style", "{a: b}", "{a: b, \"server\": {\"port\":2}}"),
                new EditCase("aligned value", "a:    1\nbb:   2", "a:    3\nbb:   2"),
                new EditCase("quoted value", "'a': \"x: # y\" # note", "'a': 3 # note"),
                new EditCase("value over several lines", "a: one\n  two # note\nz: 1", "a: 3 # note\nz: 1"),
                new EditCase("block scalar", "a: |\n  one\n\n  two\n\nz: 1", "a: 3\nz: 1"),
                new EditCase("comment after a block scalar header", "a: &x#1 |- # note\n  2", "a: &x#1 3 # note"),
                new EditCase(
                        "comment after a block scalar header below its anchor",
                        "a:\n  &x\n  |- # note\n  2",
                        "a:\n  &x 3 # note"),
                new EditCase(
                        "section from a block scalar with a comment",
                        "s: > # note\n  one\nz: 1",
                        "s: # note\n  a: 1\nz: 1"),
                new EditCase(
                        "text beyond the basic plane",
                        "a: " + SUPPLEMENTARY_CHARACTER + "\nb: 1",
                        "a: " + SUPPLEMENTARY_CHARACTER + "\nb: 2"),
                new EditCase(
                        "new entry after the comments that end the section",
                        "s:\n    a: 1\n    # b: 2\n\n# next\nz: 1",
                        "s:\n    a: 1\n    # b: 2\n    c: 3\n\n# next\nz: 1"),
                new EditCase(
                        "new section when a block scalar without final line break ends the front matter",
                        "a: 1\nhooks:\n  # note\n  run: |\n    one\n    two",
                        "a: 1\ns:\n  b: 1\nhooks:\n  # note\n  run: |\n    one\n    two"),
                new EditCase("null entry added", "s:\n  a: 1\nz: 1", "s:\n  a: 1\n  b: null\nz: 1"),
                new EditCase("list from omitted value", "s:\n  a:\nz: 1", "s:\n  a:\n    - \"x\"\nz: 1"),
                new EditCase("list from empty list", "s:\n  a: [] # note", "s:\n  a: # note\n    - \"x\"\n    - \"y\""),
                new EditCase(
                        "list entries added and removed",
                        "a:\n- 1 # one\n# two\n- 2\n- 3\nz: 1",
                        "a:\n- 1 # one\n# two\n- 3\nz: 1"),
                new EditCase("list entry added", "a:\n  - 1 # one\nz: 1", "a:\n  - 1 # one\n  - \"x\"\nz: 1"),
                new EditCase("list emptied", "a:\n  - 1\nz: 1", "a:\n  []\nz: 1"),
                new EditCase("entry removed", "s:\n  a: 1\n  # b note\n  b: 2\nz: 1", "s:\n  a: 1\n  # b note\nz: 1"),
                new EditCase(
                        "value of an anchor keeps its alias at the former value",
                        "a: &port 1 # note\nb: *port # other",
                        "a: &port 2 # note\nb: 1 # other"),
                new EditCase(
                        "setting inside an anchored section keeps the aliased section at its former values",
                        "a: &s # note\n  p: 1\n  q: 2\nb: *s # other",
                        "a: &s # note\n  p: 3\n  q: 2\nb: # other\n  p: 1\n  q: 2"),
                new EditCase("aliased section", "a: &s\n  p: 1\nb: *s # other", "a: &s\n  p: 1\nb: # other\n  p: 3"));
    }

    @MethodSource("edits")
    @ParameterizedTest(name = "{0}")
    void editsOnlyTheTextOfTheChangedSetting(EditCase edit) {
        // given
        Map<String, Object> intended = settings(edit.after());

        // when
        Optional<String> edited = WorkflowFrontMatterEditor.withSettings(edit.before(), intended);

        // then
        assertThat(edited).hasValue(edit.after());
    }

    @CsvSource(delimiter = '|', textBlock = """
                    BLOCK | '['    | ']'
                    BLOCK | '{k: ' | '}'
                    FLOW  | '['    | ']'
                    FLOW  | '{k: ' | '}'
                    """)
    @ParameterizedTest
    void writesOutAnAliasNestedToTheReaderLimit(FlowStyle style, String open, String close) {
        // given
        // The root map and the section are the first two levels.
        int levels = WorkflowFrontMatterYaml.MAX_NESTING_DEPTH - 2;
        String nested = open.repeat(levels) + close.repeat(levels);
        String frontMatter =
                (style == FlowStyle.BLOCK ? "s:\n  a: &x %s\n  b: *x" : "s: {a: &x %s, b: *x}").formatted(nested);
        Map<String, Object> section =
                new HashMap<>((Map<String, Object>) settings(frontMatter).get("s"));
        section.put("a", 1);
        Map<String, Object> intended = Map.of("s", section);

        // when
        Optional<String> edited = WorkflowFrontMatterEditor.withSettings(frontMatter, intended);

        // then
        assertThat(edited).map(WorkflowFrontMatterEditorTest::settings).hasValue(intended);
    }

    @Test
    void refusesAnEditThatLeavesAnAliasWithoutItsAnchor() {
        // given
        String frontMatter = "a:\n  b: &x 1\nc: *x";
        Map<String, Object> intended = new HashMap<>(settings(frontMatter));
        intended.put("a", 2);

        // when
        Optional<String> edited = WorkflowFrontMatterEditor.withSettings(frontMatter, intended);

        // then
        assertThat(edited).isEmpty();
    }

    private static Map<String, Object> settings(String frontMatter) {
        return Objects.requireNonNull(WorkflowFrontMatterYaml.readMap(frontMatter));
    }
}
