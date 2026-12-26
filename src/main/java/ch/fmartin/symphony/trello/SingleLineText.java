package ch.fmartin.symphony.trello;

import static ch.fmartin.symphony.trello.TextCharacterMatchers.BIDIRECTIONAL_CONTROL_CHARACTERS;
import static ch.fmartin.symphony.trello.TextCharacterMatchers.UNSAFE_SINGLE_LINE_CHARACTERS;

/// Escapes external text so that a message that shows it stays one physical line: quotes and
/// backslashes get a backslash, line feed, carriage return, and tab become their backslash escapes,
/// and other control, line-separator, or bidirectional-control characters become a backslash, `u`, and four hex digits.
public final class SingleLineText {
    private SingleLineText() {}

    public static String escaped(String text) {
        var safe = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char current = text.charAt(index);
            switch (current) {
                case '\\' -> safe.append("\\\\");
                case '"' -> safe.append("\\\"");
                case '\n' -> safe.append("\\n");
                case '\r' -> safe.append("\\r");
                case '\t' -> safe.append("\\t");
                default -> appendVisible(safe, current);
            }
        }
        return safe.toString();
    }

    /// Escapes control, line-separator, and bidirectional-control characters like [#escaped], but
    /// keeps quotes and backslashes and shows any whitespace as a space. It is for text with its
    /// own syntax, such as a JSON error body, where secret redaction must still find the quoted fields.
    public static String withoutControlCharacters(String text) {
        var safe = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char current = text.charAt(index);
            appendVisible(safe, Character.isWhitespace(current) ? ' ' : current);
        }
        return safe.toString();
    }

    private static void appendVisible(StringBuilder safe, char current) {
        if (UNSAFE_SINGLE_LINE_CHARACTERS.matches(current) || BIDIRECTIONAL_CONTROL_CHARACTERS.matches(current)) {
            safe.append("\\u%04X".formatted((int) current));
        } else {
            safe.append(current);
        }
    }
}
