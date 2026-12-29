package ch.fmartin.symphony.trello.workflow;

import ch.fmartin.symphony.trello.SingleLineText;
import java.io.Reader;
import java.io.Serial;
import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.common.Anchor;
import org.snakeyaml.engine.v2.events.AliasEvent;
import org.snakeyaml.engine.v2.events.CollectionEndEvent;
import org.snakeyaml.engine.v2.events.CollectionStartEvent;
import org.snakeyaml.engine.v2.events.DocumentEndEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.snakeyaml.engine.v2.events.NodeEvent;
import org.snakeyaml.engine.v2.events.ScalarEvent;
import org.snakeyaml.engine.v2.exceptions.Mark;
import org.snakeyaml.engine.v2.nodes.Tag;
import org.snakeyaml.engine.v2.parser.ParserImpl;
import org.yaml.snakeyaml.nodes.NodeId;
import org.yaml.snakeyaml.resolver.Resolver;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.TokenStreamContext;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.io.IOContext;
import tools.jackson.core.type.TypeReference;
import tools.jackson.core.util.BufferRecycler;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLParser;
import tools.jackson.dataformat.yaml.YAMLReadFeature;

/// Reads `WORKFLOW.md` front matter into the map that the workflow loader, the startup port check,
/// and setup share. The reader preserves the scalar types of existing workflows. It
/// applies the YAML rules of `SPEC.md` section 5.2. Aliases resolve to their anchored value,
/// merge keys, repeated keys, malformed tags and multiple documents fail, and front matter without
/// content is an empty map. ADR 0147 explains why the rules sit on Jackson's event hook instead of
/// another YAML library.
public final class WorkflowFrontMatterYaml {
    /// The most YAML nodes that all aliases in one front matter may copy, so a few lines of nested
    /// aliases cannot expand into a huge config. A real workflow copies a few hundred at most. ADR
    /// 0147 records why this value; `SPEC.md` section 5.2 and the tests take it from here.
    public static final int MAX_ALIAS_EXPANDED_NODES = 10_000;

    /// The most scalar characters that all aliases in one front matter may copy, so a few aliases of
    /// one long scalar cannot turn into a config that a setup write would store gigabytes of. A real
    /// workflow copies a few kilobytes at most. ADR 0147 records why this value; `SPEC.md` section
    /// 5.2 and the tests take it from here.
    public static final int MAX_ALIAS_COPIED_CHARACTERS = 1_000_000;

    /// The most levels that maps and sequences in front matter may nest, the root map included. Jackson
    /// limits reading and writing separately, so every mapper that writes a loaded config needs this
    /// limit too. ADR 0147 records why this value; `SPEC.md` section 5.2 and the tests take it from here.
    public static final int MAX_NESTING_DEPTH = 1_000;

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final ObjectMapper MAPPER = new ObjectMapper(new Factory());

    private WorkflowFrontMatterYaml() {}

    /// Returns the front matter as a map, or `null` when the YAML is the single value `null`.
    /// Throws [RuleViolation] when the YAML breaks one of the section 5.2 rules, and another
    /// [tools.jackson.core.JacksonException] when it is not valid YAML or not a map.
    public static @Nullable LinkedHashMap<String, Object> readMap(String frontMatter) {
        return MAPPER.readValue(frontMatter, MAP_TYPE);
    }

    /// Front matter that breaks a section 5.2 rule.
    /// [tools.jackson.core.JacksonException#getOriginalMessage()] is one line that names the offending key,
    /// alias or document line and says how to fix it, without any value from the front matter.
    public static final class RuleViolation extends StreamReadException {
        @Serial
        private static final long serialVersionUID = 1L;

        RuleViolation(YAMLParser parser, String message) {
            super(parser, message);
        }

        RuleViolation(YAMLParser parser, String message, Throwable cause) {
            super(parser, message, cause);
        }
    }

    /// Creates [FrontMatterParser] for the string entry point that [#readMap(String)] uses, retaining
    /// the source for the document-tail check. [YAMLReadFeature#EMPTY_DOCUMENT_AS_EMPTY_OBJECT]
    /// turns empty and comment-only front matter into an empty map.
    private static final class Factory extends YAMLFactory {
        @Serial
        private static final long serialVersionUID = 1L;

        Factory() {
            super(new YAMLFactory()
                    .rebuild()
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxNestingDepth(MAX_NESTING_DEPTH)
                            .build())
                    .enable(YAMLReadFeature.EMPTY_DOCUMENT_AS_EMPTY_OBJECT));
        }

        @Override
        public YAMLParser createParser(ObjectReadContext context, String content) {
            var reader = new StringReader(content);
            IOContext io = _createContext(_createContentReference(reader), true);
            return new FrontMatterParser(
                    context,
                    io,
                    _getBufferRecycler(),
                    context.getStreamReadFeatures(_streamReadFeatures),
                    context.getFormatReadFeatures(_formatReadFeatures),
                    _loadSettings,
                    reader,
                    content);
        }
    }

    /// Replaces each alias with the events of its anchored node before Jackson turns events into
    /// tokens, and checks every mapping key Jackson reads. [YAMLParser#nextEvent()] is the hook Jackson
    /// provides for exactly this kind of event rewriting.
    private static final class FrontMatterParser extends YAMLParser {
        // The events of anchored nodes in document order, with each alias inside them kept as a
        // reference to the node it named there. Every anchor is a range of this one list, so memory
        // grows with the input and not with how deeply anchored collections nest.
        private final List<Piece> recorded = new ArrayList<>();
        private long recordedNodes;
        private long recordedCharacters;
        // The latest complete definition of each anchor.
        private final Map<String, Anchored> anchors = new HashMap<>();
        // When each anchor name was last declared, counted in document order. An anchored collection
        // declares its name where it starts, so a later declaration inside it wins once both end.
        private final Map<String, Integer> latestDeclarations = new HashMap<>();
        private int declarations;
        // Collections of the document that have started and not ended.
        private int openCollections;
        // Anchored collections whose end event has not arrived yet; the innermost is first.
        private final Deque<Recording> openRecordings = new ArrayDeque<>();
        // The parts of a copy still to hand to Jackson; the innermost alias is first.
        private final Deque<Replay> replays = new ArrayDeque<>();
        // The alias in the document whose copy Jackson reads, or null while it reads the document.
        private @Nullable AliasEvent copyingAlias;
        // The keys read so far in each open mapping; the innermost is first.
        private final Deque<OpenMapping> openMappings = new ArrayDeque<>();
        private long aliasExpandedNodes;
        // Collections Jackson has been handed and not yet closed, copies included.
        private int deliveredDepth;
        private long aliasCopiedCharacters;
        private static final Pattern YAML_LINE_BREAK = Pattern.compile("\r\n|[\r\n]");
        private static final Pattern BLANK_OR_COMMENT = Pattern.compile("[ \t]*(?:#.*)?", Pattern.DOTALL);
        private static final Pattern LEADING_TAB = Pattern.compile("(?:^|[\r\n])\t");
        private static final Resolver SCALARS = new Resolver();
        private final String source;

        FrontMatterParser(
                ObjectReadContext context,
                IOContext ctxt,
                BufferRecycler buffers,
                int parserFeatures,
                int formatFeatures,
                @Nullable LoadSettings settings,
                Reader reader,
                String source) {
            super(context, ctxt, buffers, parserFeatures, formatFeatures, reader, engineParser(settings, source));
            this.source = source;
            if (LEADING_TAB.matcher(source).find()) {
                throw new StreamReadException(this, "A line in workflow front matter starts with a tab");
            }
        }

        // Jackson passes null settings when the factory has none, and then uses the engine's defaults.
        private static ParserImpl engineParser(@Nullable LoadSettings settings, String source) {
            LoadSettings effective = settings == null ? LoadSettings.builder().build() : settings;
            return new ParserImpl(effective, new TagCheckingScanner(effective, source));
        }

        private @Nullable Event nextDocumentEvent() throws RuleViolation {
            try {
                return super.nextEvent();
            } catch (TagCheckingScanner.MalformedTagException e) {
                throw new RuleViolation(this, "Workflow front matter " + e.getMessage(), e);
            }
        }

        // Jackson 3 only recognizes JSON scalars. Keep YAML 1.1 workflow settings such as on, ~ and
        // 1_000 typed as before. Quoted values and explicit tags still go through Jackson.
        @Override
        protected JsonToken _decodeScalar(ScalarEvent scalar) {
            boolean implicit = scalar.getImplicit().canOmitTagInPlainScalar()
                    || scalar.getTag().filter("!"::equals).isPresent();
            if (scalar.getValue().isEmpty() || !implicit) {
                return super._decodeScalar(scalar);
            }
            String value = scalar.getValue();
            String tag = SCALARS.resolve(NodeId.scalar, value, true).getValue();
            if (Tag.FLOAT.getValue().equals(tag)
                    || Tag.INT.getValue().equals(tag)
                    || Tag.BOOL.getValue().equals(tag)
                    || Tag.NULL.getValue().equals(tag)) {
                return super._decodeScalar(new ScalarEvent(
                        scalar.getAnchor(),
                        Optional.of(tag),
                        scalar.getImplicit(),
                        value,
                        scalar.getScalarStyle(),
                        scalar.getStartMark(),
                        scalar.getEndMark()));
            }
            return super._decodeScalar(scalar);
        }

        @Override
        protected @Nullable Boolean _matchYAMLBoolean(String value, int length) {
            return switch (value) {
                case "yes", "Yes", "YES", "on", "On", "ON" -> true;
                case "no", "No", "NO", "off", "Off", "OFF" -> false;
                default -> super._matchYAMLBoolean(value, length);
            };
        }

        @Override
        protected @Nullable Event nextEvent() {
            Event copied = nextCopiedEvent();
            if (copied != null) {
                return delivered(copied);
            }
            copyingAlias = null;
            Event event = nextDocumentEvent();
            if (event instanceof DocumentEndEvent end) {
                rejectTrailingContent(end.getEndMark().orElseThrow());
            }
            if (event instanceof AliasEvent alias) {
                Anchored anchored = resolve(alias);
                if (!openRecordings.isEmpty()) {
                    append(new Copy(anchored));
                }
                copyingAlias = alias;
                replays.push(new Replay(anchored));
                return nextEvent();
            }
            if (event != null) {
                read(event);
                delivered(event);
            }
            return event;
        }

        private void rejectTrailingContent(Mark end) throws RuleViolation {
            int offset = source.offsetByCodePoints(0, end.getIndex());
            int line = line(end);
            for (String trailingLine : YAML_LINE_BREAK.split(source.substring(offset), -1)) {
                if (!BLANK_OR_COMMENT.matcher(trailingLine).matches()) {
                    throw secondDocument(line);
                }
                line++;
            }
        }

        private RuleViolation secondDocument(int line) {
            return new RuleViolation(
                    this,
                    ("cannot parse workflow front matter \"document at front matter line %d\": "
                                    + "expected a single YAML document; remove inner document markers and combine the settings")
                            .formatted(line));
        }

        // Jackson stops at its nesting limit with a generic parse error. A copy can push valid YAML
        // past that limit, so the copy fails with a message that names the alias instead.
        private Event delivered(Event event) throws RuleViolation {
            if (event instanceof CollectionStartEvent) {
                deliveredDepth++;
                AliasEvent alias = copyingAlias;
                int maxDepth = streamReadConstraints().getMaxNestingDepth();
                if (alias != null && deliveredDepth > maxDepth) {
                    throw violation(
                            "aliases nest the front matter deeper than %d levels (alias *%s, front matter line %d); "
                                    + "use the alias at a shallower level or write the value instead",
                            maxDepth,
                            SingleLineText.escaped(alias.getAlias().getValue()),
                            line(alias.getStartMark().orElseThrow()));
                }
            } else if (event instanceof CollectionEndEvent) {
                deliveredDepth--;
            }
            return event;
        }

        @Override
        public @Nullable JsonToken nextToken() {
            JsonToken token = super.nextToken();
            if (token == JsonToken.START_OBJECT) {
                openMappings.push(new OpenMapping());
            } else if (token == JsonToken.END_OBJECT) {
                openMappings.pop();
            } else if (token == JsonToken.PROPERTY_NAME) {
                checkKey();
            }
            return token;
        }

        // A copy can hold a further alias, which replays the node it named where the copied node was
        // defined; the explicit stack keeps long alias chains off the call stack.
        private @Nullable Event nextCopiedEvent() {
            while (!replays.isEmpty()) {
                Replay replay = replays.peek();
                if (replay.next == replay.end) {
                    replays.pop();
                    continue;
                }
                Piece piece = recorded.get(replay.next);
                replay.next++;
                switch (piece) {
                    case Read read -> {
                        return read.event();
                    }
                    case Copy copy -> replays.push(new Replay(copy.anchored()));
                }
            }
            return null;
        }

        private Anchored resolve(AliasEvent alias) throws RuleViolation {
            String anchor = alias.getAlias().getValue();
            String name = SingleLineText.escaped(anchor);
            int line = line(alias.getStartMark().orElseThrow());
            Anchored anchored = anchors.get(anchor);
            if (anchored == null && latestDeclarations.containsKey(anchor)) {
                throw violation(
                        "uses the alias *%s (front matter line %d) inside the node its anchor &%s marks; "
                                + "replace the alias with a value",
                        name, line, name);
            }
            if (anchored == null) {
                throw violation(
                        "uses the alias *%s (front matter line %d) before an anchor &%s defines it; "
                                + "define the anchor earlier or write the value instead",
                        name, line, name);
            }
            aliasExpandedNodes += anchored.nodes();
            if (aliasExpandedNodes > MAX_ALIAS_EXPANDED_NODES) {
                throw violation(
                        "aliases expand to more than %d YAML nodes (alias *%s, front matter line %d); "
                                + "use fewer aliases or smaller anchored values",
                        MAX_ALIAS_EXPANDED_NODES, name, line);
            }
            aliasCopiedCharacters += anchored.characters();
            if (aliasCopiedCharacters > MAX_ALIAS_COPIED_CHARACTERS) {
                throw violation(
                        "aliases copy more than %d characters of scalars (alias *%s, front matter line %d); "
                                + "use fewer aliases or shorter anchored values",
                        MAX_ALIAS_COPIED_CHARACTERS, name, line);
            }
            return anchored;
        }

        // Keeps the events that anchored nodes need, and defines an anchor once its node is complete.
        // Only events read from the document declare anchors: the anchor inside a copy was declared
        // earlier and may have been redeclared since.
        private void read(Event event) {
            int start = recorded.size();
            long nodesBefore = recordedNodes;
            long charactersBefore = recordedCharacters;
            String anchor = event instanceof NodeEvent node
                    ? node.getAnchor().map(Anchor::getValue).orElse(null)
                    : null;
            if (anchor != null) {
                declarations++;
                latestDeclarations.put(anchor, declarations);
            }
            if (anchor != null && event instanceof CollectionStartEvent) {
                anchors.remove(anchor);
                openRecordings.push(
                        new Recording(anchor, declarations, start, openCollections, nodesBefore, charactersBefore));
            }
            if (!openRecordings.isEmpty() || (anchor != null && event instanceof ScalarEvent)) {
                append(new Read(event));
            }
            if (anchor != null && event instanceof ScalarEvent) {
                anchors.put(anchor, anchoredSince(start, nodesBefore, charactersBefore));
            }
            if (event instanceof CollectionStartEvent) {
                openCollections++;
            } else if (event instanceof CollectionEndEvent) {
                openCollections--;
                completeRecording();
            }
        }

        // Each collection has its own end event, so one end event completes at most the innermost
        // anchored collection.
        private void completeRecording() {
            Recording innermost = openRecordings.peek();
            if (innermost == null || innermost.openCollectionsAround() != openCollections) {
                return;
            }
            openRecordings.pop();
            if (latestDeclarations.get(innermost.anchor()) == innermost.declaration()) {
                anchors.put(
                        innermost.anchor(),
                        anchoredSince(innermost.start(), innermost.nodesBefore(), innermost.charactersBefore()));
            }
        }

        private Anchored anchoredSince(int start, long nodesBefore, long charactersBefore) {
            return new Anchored(
                    start, recorded.size(), recordedNodes - nodesBefore, recordedCharacters - charactersBefore);
        }

        private void append(Piece piece) {
            recorded.add(piece);
            switch (piece) {
                case Read(ScalarEvent scalar) -> {
                    recordedNodes++;
                    recordedCharacters += scalar.getValue().length();
                }
                case Read(CollectionStartEvent _) -> {
                    recordedNodes++;
                }
                case Read _ -> {}
                case Copy(Anchored anchored) -> {
                    recordedNodes += anchored.nodes();
                    recordedCharacters += anchored.characters();
                }
            }
        }

        // A key that an alias supplies is named by the alias, so the message shows no anchored value,
        // and its line is the line of the alias. Key text is escaped so the message stays one line.
        private void checkKey() {
            String key = currentName();
            AliasEvent alias = copyingAlias;
            String label = SingleLineText.escaped(
                    alias == null ? key : "*" + alias.getAlias().getValue());
            int line = alias == null
                    ? currentTokenLocation().getLineNr()
                    : line(alias.getStartMark().orElseThrow());
            OpenMapping mapping = openMappings.peek();
            if (mapping != null) {
                mapping.currentKeyLabel = label;
            }
            if (isMergeKey(key)) {
                throw violation(
                        "uses a YAML merge key at %s (front matter line %d), which is not supported; "
                                + "repeat the keys of the merged mapping there instead",
                        displayPath(), line);
            }
            if (mapping != null && !mapping.keys.add(key)) {
                throw violation(
                        "has the key %s more than once (front matter line %d); "
                                + "keep one entry and remove the others",
                        displayPath(), line);
            }
        }

        // A merge key is the plain scalar `<<` or a key tagged `!!merge`. A quoted "<<", or one with
        // the non-specific tag `!`, which YAML reads as a string, is an ordinary string key. An
        // explicit tag is compared as text because `new Tag(...)` throws IllegalArgumentException for
        // tags the YAML reader accepts, such as one whose percent escape decodes to a space, and the
        // loader would then crash instead of reporting `workflow_parse_error`.
        private boolean isMergeKey(String key) {
            if (!(_lastEvent instanceof ScalarEvent scalar)) {
                return false;
            }
            return scalar.getTag()
                    .map(Tag.MERGE.getValue()::equals)
                    .orElseGet(() -> "<<".equals(key) && scalar.getImplicit().canOmitTagInPlainScalar());
        }

        private RuleViolation violation(String problem, Object... arguments) {
            return new RuleViolation(this, "Workflow front matter " + problem.formatted(arguments));
        }

        private static int line(Mark mark) {
            return mark.getLine() + 1;
        }

        // Spells the key path the way config errors do, such as codex.turn_timeout_ms or hooks[0].
        // Each open mapping matches one object context, innermost first in both.
        private String displayPath() {
            List<String> segments = new ArrayList<>();
            Iterator<OpenMapping> mappings = openMappings.iterator();
            for (TokenStreamContext current = streamReadContext();
                    current != null && !current.inRoot();
                    current = current.getParent()) {
                segments.addFirst(
                        current.inArray()
                                ? "[" + current.getCurrentIndex() + "]"
                                : "." + mappings.next().currentKeyLabel);
            }
            String path = String.join("", segments);
            return path.startsWith(".") ? path.substring(1) : path;
        }
    }

    // One part of the recorded events: an event read from the document, or the copy an alias made.
    private sealed interface Piece permits Copy, Read {}

    private record Read(Event event) implements Piece {}

    private record Copy(Anchored anchored) implements Piece {}

    // An anchored node: the range of recorded pieces from its first event up to its end, and how many
    // nodes and scalar characters a copy of it holds.
    private record Anchored(int start, int end, long nodes, long characters) {}

    private record Recording(
            String anchor,
            int declaration,
            int start,
            int openCollectionsAround,
            long nodesBefore,
            long charactersBefore) {}

    private static final class Replay {
        private int next;
        private final int end;

        Replay(Anchored anchored) {
            next = anchored.start();
            end = anchored.end();
        }
    }

    private static final class OpenMapping {
        private final Set<String> keys = new HashSet<>();
        private String currentKeyLabel = "";
    }
}
