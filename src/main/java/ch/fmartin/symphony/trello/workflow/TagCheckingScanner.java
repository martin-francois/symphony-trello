package ch.fmartin.symphony.trello.workflow;

import java.io.Serial;
import java.util.regex.Pattern;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.exceptions.Mark;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;
import org.snakeyaml.engine.v2.scanner.Scanner;
import org.snakeyaml.engine.v2.scanner.ScannerImpl;
import org.snakeyaml.engine.v2.scanner.StreamReader;
import org.snakeyaml.engine.v2.tokens.DirectiveToken;
import org.snakeyaml.engine.v2.tokens.TagToken;
import org.snakeyaml.engine.v2.tokens.Token;

/// Rejects the malformed tags that SnakeYAML Engine's scanner accepts: a `%` without two hex digits,
/// which the engine decodes to some other character, and a verbatim tag that YAML 1.2 does not
/// allow. The checks read the tag as written, because tokens and events only carry the decoded tag. ADR
/// 0171 explains the rule and why it sits here.
final class TagCheckingScanner implements Scanner {
    private static final Pattern MALFORMED_ESCAPE = Pattern.compile("%(?![0-9A-Fa-f]{2})");
    private static final String VERBATIM_TAG_START = "!<";
    // A lone ! is the non-specific tag, not a local tag, so YAML 1.2 does not allow !<!> either.
    private static final Pattern VALID_VERBATIM_TAG = Pattern.compile("!<(?:!.+|[A-Za-z][A-Za-z0-9+.-]*:.*)>");

    private final Scanner tokens;
    private final String source;
    // Where the last looked up mark is, in code points as marks count and in Java characters.
    private int markIndex;
    private int sourceOffset;

    TagCheckingScanner(LoadSettings settings, String source) {
        this.tokens = new ScannerImpl(settings, new StreamReader(settings, source));
        this.source = source;
    }

    @Override
    public boolean checkToken(Token.ID... choices) {
        return tokens.checkToken(choices);
    }

    @Override
    public Token peekToken() {
        return tokens.peekToken();
    }

    @Override
    public boolean hasNext() {
        return tokens.hasNext();
    }

    @Override
    public Token next() {
        Token token = tokens.next();
        if (token instanceof TagToken) {
            rejectMalformedTag(token);
        } else if (token instanceof DirectiveToken<?> directive
                && DirectiveToken.TAG_DIRECTIVE.equals(directive.getName())) {
            // The prefix that a %TAG directive defines becomes part of the tags that use its handle.
            rejectMalformedEscape(token, written(token));
        }
        return token;
    }

    @Override
    public void resetDocumentIndex() {
        tokens.resetDocumentIndex();
    }

    private void rejectMalformedTag(Token token) {
        String tag = written(token);
        rejectMalformedEscape(token, tag);
        if (tag.startsWith(VERBATIM_TAG_START)
                && !VALID_VERBATIM_TAG.matcher(tag).matches()) {
            throw new MalformedTagException(
                    "has a verbatim YAML tag !<...> that is neither a local tag starting with ! nor a URI with a scheme",
                    "remove the tag or fix it",
                    token);
        }
    }

    private static void rejectMalformedEscape(Token token, String written) {
        // The first character starts the tag or the directive. It is the % of a directive, not an escape.
        if (MALFORMED_ESCAPE.matcher(written).find(1)) {
            throw new MalformedTagException(
                    "has a YAML tag with a % that two hex digits don't follow",
                    "remove the tag or fix its escape", token);
        }
    }

    private String written(Token token) {
        int start = offset(token.getStartMark().orElseThrow());
        return source.substring(start, offset(token.getEndMark().orElseThrow()));
    }

    // Tokens arrive in document order, so counting on from the previous mark keeps the read linear.
    private int offset(Mark mark) {
        sourceOffset = source.offsetByCodePoints(sourceOffset, mark.getIndex() - markIndex);
        markIndex = mark.getIndex();
        return sourceOffset;
    }

    /// Names the problem, the front matter line and the fix, but not the tag, like every other front
    /// matter rule message.
    static final class MalformedTagException extends YamlEngineException {
        @Serial
        private static final long serialVersionUID = 1L;

        private MalformedTagException(String problem, String fix, Token token) {
            super("%s (front matter line %d); %s"
                    .formatted(problem, token.getStartMark().orElseThrow().getLine() + 1, fix));
        }
    }
}
