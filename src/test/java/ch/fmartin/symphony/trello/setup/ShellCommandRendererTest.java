package ch.fmartin.symphony.trello.setup;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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
}
