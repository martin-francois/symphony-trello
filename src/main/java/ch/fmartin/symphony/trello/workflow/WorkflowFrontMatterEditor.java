package ch.fmartin.symphony.trello.workflow;

import com.google.common.base.CharMatcher;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Parse;
import org.snakeyaml.engine.v2.common.Anchor;
import org.snakeyaml.engine.v2.common.ScalarStyle;
import org.snakeyaml.engine.v2.events.AliasEvent;
import org.snakeyaml.engine.v2.events.DocumentStartEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.snakeyaml.engine.v2.events.MappingStartEvent;
import org.snakeyaml.engine.v2.events.NodeEvent;
import org.snakeyaml.engine.v2.events.ScalarEvent;
import org.snakeyaml.engine.v2.events.SequenceStartEvent;
import org.snakeyaml.engine.v2.exceptions.Mark;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLMapper;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;

/// Changes settings in `WORKFLOW.md` front matter by editing only the text of those settings, so
/// comments, quoting, and layout elsewhere stay as written. ADR 0167 explains why it edits the text
/// at the positions the YAML parser reports instead of using a library that writes the whole document.
public final class WorkflowFrontMatterEditor {
    /// Each step changes one setting, so a real edit needs a few steps. The bound only ends an edit
    /// that makes no lasting progress.
    private static final int MAX_STEPS = 1_000;

    private static final int NESTED_INDENT = 2;
    private static final CharMatcher LINE_BREAKS = CharMatcher.anyOf("\r\n").precomputed();
    private static final CharMatcher SPACES = CharMatcher.is(' ');
    private static final CharMatcher BLANKS = CharMatcher.anyOf(" \t").precomputed();
    private static final Set<ScalarStyle> BLOCK_SCALAR_STYLES = Set.of(ScalarStyle.LITERAL, ScalarStyle.FOLDED);
    /// The anchor and tag before the `|` or `>` can be on lines of their own.
    private static final Pattern BLOCK_SCALAR_HEADER =
            Pattern.compile("(?:[&!]\\S*\\s+)*[|>]\\S*(?<comment>[ \\t]+#.*)");
    /// A setting that [WorkflowFrontMatterYaml] reads must also be writable. Jackson stops writing at
    /// 500 levels by default.
    private static final StreamWriteConstraints WRITE_CONSTRAINTS = StreamWriteConstraints.builder()
            .maxNestingDepth(WorkflowFrontMatterYaml.MAX_NESTING_DEPTH)
            .build();
    private static final ObjectMapper BLOCK_YAML = new YAMLMapper(YAMLFactory.builder()
            .streamWriteConstraints(WRITE_CONSTRAINTS)
            .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
            .disable(YAMLWriteFeature.SPLIT_LINES)
            .build());
    /// JSON is valid inside YAML flow collections and as a scalar anywhere.
    private static final ObjectMapper FLOW_YAML = new JsonMapper(
            JsonFactory.builder().streamWriteConstraints(WRITE_CONSTRAINTS).build());

    private WorkflowFrontMatterEditor() {}

    /// Returns the front matter with the values of `intended`, or empty when no text edit reaches
    /// them. The result is returned only after [WorkflowFrontMatterYaml] read exactly `intended`
    /// from it, so an edit cannot change another setting unnoticed.
    ///
    /// Each step changes the first setting that differs and reads the result again. When a changed
    /// setting is anchored, a later step sees that its aliases changed too and writes their former
    /// values out.
    public static Optional<String> withSettings(String frontMatter, Map<String, Object> intended) {
        String lineBreak = lineBreak(frontMatter);
        String text = frontMatter;
        for (int step = 0; step < MAX_STEPS; step++) {
            Map<String, Object> current;
            try {
                current = WorkflowFrontMatterYaml.readMap(text);
            } catch (JacksonException ignored) {
                // The edit broke the YAML, for example by removing an anchor. The caller reports that
                // the settings cannot be changed in place, and nothing was written.
                return Optional.empty();
            }
            if (sameValue(current, intended)) {
                return Optional.of(text);
            }
            String edited = withoutFinalLineBreak(
                    new Document(text + lineBreak, lineBreak).change(current == null ? Map.of() : current, intended),
                    lineBreak);
            if (edited.equals(text)) {
                return Optional.empty();
            }
            text = edited;
        }
        return Optional.empty();
    }

    /// Returns the front matter with the top-level setting `key` replaced by the lines, comments
    /// included, that hold it in `source`. Returns the front matter unchanged when `source` does not
    /// write that setting on lines of its own.
    public static String withSectionFrom(String source, String key, String frontMatter) {
        String lineBreak = lineBreak(frontMatter);
        return new Document(source + lineBreak(source), lineBreak)
                .section(key)
                .map(section -> withoutFinalLineBreak(
                        new Document(frontMatter + lineBreak, lineBreak).withSection(key, section), lineBreak))
                .orElse(frontMatter);
    }

    private static String lineBreak(String text) {
        return text.contains("\r\n") ? "\r\n" : "\n";
    }

    private static String withoutFinalLineBreak(String text, String lineBreak) {
        return text.endsWith(lineBreak) ? text.substring(0, text.length() - lineBreak.length()) : text;
    }

    private static boolean sameValue(@Nullable Object left, @Nullable Object right) {
        if (left instanceof Map<?, ?> leftMap && right instanceof Map<?, ?> rightMap) {
            if (!leftMap.keySet().equals(rightMap.keySet())) {
                return false;
            }
            // A stream needs several stack frames per level, which overflows the stack near the nesting limit.
            for (Map.Entry<?, ?> entry : leftMap.entrySet()) {
                if (!sameValue(entry.getValue(), rightMap.get(entry.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (left instanceof List<?> leftList && right instanceof List<?> rightList) {
            return leftList.size() == rightList.size() && firstDifference(leftList, rightList) == leftList.size();
        }
        // Binary values are arrays, which compare by identity in equals.
        return Objects.deepEquals(left, right);
    }

    private static int firstDifference(List<?> left, List<?> right) {
        int index = 0;
        while (index < left.size() && index < right.size() && sameValue(left.get(index), right.get(index))) {
            index++;
        }
        return index;
    }

    private static boolean hasContent(@Nullable Object value) {
        return (value instanceof Map<?, ?> map && !map.isEmpty()) || (value instanceof List<?> list && !list.isEmpty());
    }

    /// Where a node is written. `end` is the end of its last scalar or closing bracket, because the
    /// parser ends a block collection only at the next setting, after the comments in between.
    private sealed interface Node {
        int start();

        int end();

        @Nullable
        String anchor();
    }

    /// A scalar, an omitted value, or an alias. `headerComment` is the comment after the `|` or `>` of a
    /// block scalar, blanks before it included, because it lies between `start` and `end`.
    private record Leaf(int start, int end, @Nullable String anchor, String headerComment) implements Node {}

    private record Mapping(int start, int end, @Nullable String anchor, boolean flow, List<Entry> entries)
            implements Node {
        Optional<Entry> entry(Object key) {
            return entries.stream().filter(entry -> key.equals(entry.key())).findAny();
        }
    }

    private record Sequence(int start, int end, @Nullable String anchor, boolean flow, List<Node> items)
            implements Node {}

    /// A mapping entry. The key is `null` when it is not written as a scalar.
    private record Entry(@Nullable String key, int start, Node value) {}

    /// Front matter whose last line ends with a line break, with the positions of its nodes. Each
    /// change returns the new text; the positions are then out of date.
    private static final class Document {
        private final String text;
        private final String lineBreak;
        private final @Nullable Mapping root;

        Document(String text, String lineBreak) {
            this.text = text;
            this.lineBreak = lineBreak;
            this.root = root();
        }

        private @Nullable Mapping root() {
            Iterator<Event> events =
                    new Parse(LoadSettings.builder().build()).parseString(text).iterator();
            while (events.hasNext()) {
                if (events.next() instanceof DocumentStartEvent) {
                    return node(events.next(), events) instanceof Mapping mapping ? mapping : null;
                }
            }
            return null;
        }

        private Node node(Event event, Iterator<Event> events) {
            int start = offset(event.getStartMark());
            String anchor = event instanceof NodeEvent node && !(event instanceof AliasEvent)
                    ? node.getAnchor().map(Anchor::getValue).orElse(null)
                    : null;
            return switch (event) {
                case MappingStartEvent mapping -> mapping(start, anchor, mapping.isFlow(), events);
                case SequenceStartEvent sequence -> sequence(start, anchor, sequence.isFlow(), events);
                default -> new Leaf(start, offset(event.getEndMark()), anchor, headerComment(event, start));
            };
        }

        private String headerComment(Event event, int start) {
            if (!(event instanceof ScalarEvent scalar) || !BLOCK_SCALAR_STYLES.contains(scalar.getScalarStyle())) {
                return "";
            }
            Matcher header = BLOCK_SCALAR_HEADER.matcher(text).region(start, text.length());
            return header.lookingAt() ? header.group("comment") : "";
        }

        private Mapping mapping(int start, @Nullable String anchor, boolean flow, Iterator<Event> events) {
            List<Entry> entries = new ArrayList<>();
            int end = start;
            Event event = events.next();
            while (event.getEventId() != Event.ID.MappingEnd) {
                Node key = node(event, events);
                Node value = node(events.next(), events);
                entries.add(
                        new Entry(event instanceof ScalarEvent scalar ? scalar.getValue() : null, key.start(), value));
                end = value.end();
                event = events.next();
            }
            return new Mapping(start, flow ? offset(event.getEndMark()) : end, anchor, flow, List.copyOf(entries));
        }

        private Sequence sequence(int start, @Nullable String anchor, boolean flow, Iterator<Event> events) {
            List<Node> items = new ArrayList<>();
            int end = start;
            Event event = events.next();
            while (event.getEventId() != Event.ID.SequenceEnd) {
                Node item = node(event, events);
                items.add(item);
                end = item.end();
                event = events.next();
            }
            return new Sequence(start, flow ? offset(event.getEndMark()) : end, anchor, flow, List.copyOf(items));
        }

        private int offset(Optional<Mark> mark) {
            return text.offsetByCodePoints(0, mark.orElseThrow().getIndex());
        }

        /// Changes the first setting whose current value differs from the intended one. Returns the
        /// text unchanged when that setting cannot be located.
        String change(Map<?, ?> current, Map<?, ?> intended) {
            if (root == null) {
                return text + block(intended, 0);
            }
            return change(root, current, intended, false, 0);
        }

        private String change(
                Node node, @Nullable Object current, @Nullable Object intended, boolean insideFlow, int parentColumn) {
            if (current instanceof Map<?, ?> currentMap
                    && intended instanceof Map<?, ?> intendedMap
                    && !intendedMap.isEmpty()
                    && node instanceof Mapping mapping
                    && (!mapping.flow() || intendedMap.keySet().containsAll(currentMap.keySet()))) {
                return changeMapping(mapping, currentMap, intendedMap, insideFlow || mapping.flow());
            }
            if (current instanceof List<?> currentList
                    && intended instanceof List<?> intendedList
                    && !intendedList.isEmpty()
                    && node instanceof Sequence sequence
                    && !sequence.flow()) {
                return changeSequence(sequence, currentList, intendedList);
            }
            return replaceValue(node, intended, insideFlow, parentColumn);
        }

        private String changeMapping(Mapping mapping, Map<?, ?> current, Map<?, ?> intended, boolean insideFlow) {
            for (Map.Entry<?, ?> setting : intended.entrySet()) {
                Object key = setting.getKey();
                if (!current.containsKey(key)) {
                    return insertEntry(mapping, String.valueOf(key), setting.getValue());
                }
                if (!sameValue(current.get(key), setting.getValue())) {
                    int column = column(mapping.entries().getFirst().start());
                    return mapping.entry(key)
                            .map(entry ->
                                    change(entry.value(), current.get(key), setting.getValue(), insideFlow, column))
                            .orElse(text);
                }
            }
            return mapping.entries().stream()
                    .filter(entry -> entry.key() != null && !intended.containsKey(entry.key()))
                    .findAny()
                    .map(entry -> removeLines(entry.start(), entry.value().end()))
                    .orElse(text);
        }

        private String changeSequence(Sequence sequence, List<?> current, List<?> intended) {
            int index = firstDifference(current, intended);
            if (index == current.size()) {
                Node first = sequence.items().getFirst();
                String line = " ".repeat(indentation(lineStart(first.start()))) + "- " + flow(intended.get(index));
                return insertLines(nextLine(sequence.end()), line + lineBreak);
            }
            Node item = sequence.items().get(index);
            return current.size() > intended.size()
                    ? removeLines(item.start(), item.end())
                    : change(item, current.get(index), intended.get(index), true, 0);
        }

        private String insertEntry(Mapping mapping, String key, @Nullable Object value) {
            List<Entry> entries = mapping.entries();
            if (mapping.flow()) {
                String entry = flow(key) + ": " + flow(value);
                return entries.isEmpty()
                        ? replace(mapping.end() - 1, mapping.end() - 1, entry)
                        : replace(
                                entries.getLast().value().end(),
                                entries.getLast().value().end(),
                                ", " + entry);
            }
            int column = column(entries.getFirst().start());
            // Map.of would reject the null value that a setting such as `default_url: null` has.
            Map<String, @Nullable Object> entry = new HashMap<>();
            entry.put(key, value);
            return insertLines(insertionPoint(mapping, column), block(entry, column));
        }

        /// New entries go after the comments that end the mapping. A block scalar that ends the front
        /// matter has no final line break, and a line after it would add one to its value, so the new
        /// entry goes before that scalar's entry and the comments directly above it.
        private int insertionPoint(Mapping mapping, int column) {
            if (mapping.end() < text.length()) {
                return afterTrailingComments(mapping.end(), column);
            }
            int point = lineStart(mapping.entries().getLast().start());
            while (point > 0 && isComment(lineStart(point - 1), column)) {
                point = lineStart(point - 1);
            }
            return point;
        }

        private String replaceValue(Node node, @Nullable Object value, boolean insideFlow, int parentColumn) {
            String anchor = node.anchor() == null ? "" : "&" + node.anchor() + " ";
            String before = text.substring(0, node.start());
            int nextLine = nextLine(node.end());
            String headerComment = node instanceof Leaf leaf ? leaf.headerComment() : "";
            String restOfLine =
                    headerComment + (nextLine == node.end() ? lineBreak : text.substring(node.end(), nextLine));
            String after = text.substring(nextLine);
            if (!insideFlow && hasContent(value)) {
                return SPACES.trimTrailingFrom(before + " " + anchor)
                        + restOfLine
                        + block(value, parentColumn + NESTED_INDENT)
                        + after;
            }
            boolean omitted = node.start() == node.end();
            return before + (omitted ? " " : "") + anchor + flow(value) + restOfLine + after;
        }

        Optional<String> section(String key) {
            return blockEntry(key)
                    .map(entry -> text.substring(lineStart(entry.start()), sectionEnd(entry))
                            .lines()
                            .map(line -> line + lineBreak)
                            .collect(Collectors.joining()));
        }

        /// Writes the lines of a top-level setting, in place of the setting with the same key if there
        /// is one. Without top-level settings on lines of their own the text stays unchanged.
        String withSection(String key, String section) {
            return blockEntry(key)
                    .map(entry -> replace(lineStart(entry.start()), sectionEnd(entry), section))
                    .orElseGet(() -> root == null || root.flow() || column(root.start()) > 0
                            ? text
                            : insertLines(insertionPoint(root, 0), section));
        }

        /// The entry of a top-level setting that starts in the first column.
        private Optional<Entry> blockEntry(String key) {
            return Optional.ofNullable(root)
                    .filter(mapping -> !mapping.flow() && column(mapping.start()) == 0)
                    .flatMap(mapping -> mapping.entry(key));
        }

        /// A section includes the comments after its last setting that are indented below its key.
        private int sectionEnd(Entry entry) {
            return afterTrailingComments(entry.value().end(), column(entry.start()) + 1);
        }

        private int afterTrailingComments(int contentEnd, int minimumColumn) {
            int end = nextLine(contentEnd);
            int line = end;
            while (line < text.length() && (isBlank(line) || isComment(line, minimumColumn))) {
                boolean comment = !isBlank(line);
                line = lineAfter(line);
                end = comment ? line : end;
            }
            return end;
        }

        private boolean isBlank(int lineStart) {
            int content = lineStart + indentation(lineStart);
            return content == text.length() || LINE_BREAKS.matches(text.charAt(content));
        }

        private boolean isComment(int lineStart, int minimumColumn) {
            int indentation = indentation(lineStart);
            return indentation >= minimumColumn && text.startsWith("#", lineStart + indentation);
        }

        private int indentation(int lineStart) {
            int content = BLANKS.negate().indexIn(text, lineStart);
            return (content < 0 ? text.length() : content) - lineStart;
        }

        private int lineStart(int offset) {
            return text.lastIndexOf('\n', offset - 1) + 1;
        }

        /// The start of the line after `offset`, or `offset` itself when a block scalar ended there
        /// and it already starts a line.
        private int nextLine(int offset) {
            return lineStart(offset) == offset ? offset : lineAfter(offset);
        }

        private int lineAfter(int offset) {
            int lineFeed = text.indexOf('\n', offset);
            return lineFeed < 0 ? text.length() : lineFeed + 1;
        }

        private int column(int offset) {
            return offset - lineStart(offset);
        }

        private String removeLines(int start, int contentEnd) {
            return replace(lineStart(start), nextLine(contentEnd), "");
        }

        private String insertLines(int lineStart, String lines) {
            return replace(lineStart, lineStart, lines);
        }

        private String replace(int start, int end, String replacement) {
            return text.substring(0, start) + replacement + text.substring(end);
        }

        /// Renders a map or list with content as lines that start in `column`.
        private String block(@Nullable Object value, int column) {
            return BLOCK_YAML
                    .writeValueAsString(value)
                    .lines()
                    .map(line -> " ".repeat(column) + line + lineBreak)
                    .collect(Collectors.joining());
        }

        private static String flow(@Nullable Object value) {
            return FLOW_YAML.writeValueAsString(value);
        }
    }
}
