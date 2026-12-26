package ch.fmartin.symphony.trello.setup;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class ShellCommandRendererTest {
    @CsvSource(
            quoteCharacter = '"',
            value = {
                "O'Neil, 'O''Neil'",
                "O\u2018Neil, 'O\u2018\u2018Neil'",
                "O\u2019Neil, 'O\u2019\u2019Neil'",
                "O\u201ANeil, 'O\u201A\u201ANeil'",
                "O\u201BNeil, 'O\u201B\u201BNeil'"
            })
    @ParameterizedTest
    void powerShellArgumentDoublesEveryCharacterThatEndsASingleQuotedString(String value, String expected) {
        // given
        String shell = "powershell";

        // when
        String argument = ShellCommandRenderer.argument(value, shell);

        // then
        assertThat(argument).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"--config-dir", "-h", "setup-local", "/srv/config-1.d/.env", "http://127.0.0.1:9/1"})
    void plainArgumentStaysUnquoted(String value) {
        // given
        String shell = "bash";

        // when
        String argument = ShellCommandRenderer.argumentWhereNeeded(value, shell);

        // then
        assertThat(argument).isEqualTo(value);
    }

    /// Each value changes in at least one shell without quotes: expansion, word splitting, comments,
    /// redirection, or the PowerShell split of `-a.b`.
    @ParameterizedTest
    @ValueSource(
            strings = {"", "two words", "$HOME", "~/config", "a;b", "#a", "<path:0123>", "a,b", "a=b", "-a.b", "*"})
    void argumentThatAShellWouldChangeIsQuoted(String value) {
        // given
        String shell = "bash";

        // when
        String argument = ShellCommandRenderer.argumentWhereNeeded(value, shell);

        // then
        assertThat(argument).isEqualTo("'%s'", value);
    }
}
