package ch.fmartin.symphony.trello.setup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.spi.FileSystemProvider;
import org.junit.jupiter.api.Test;

final class CliInputValidationTest {
    /// The macOS sandbox answers like this for a denied directory: it exists, but its type is hidden.
    @Test
    void acceptsAnExistingPathWhoseTypeTheSandboxHides() throws Exception {
        // given
        var provider = mock(FileSystemProvider.class);
        var fileSystem = mock(FileSystem.class);
        var denied = mock(Path.class);
        when(denied.getFileSystem()).thenReturn(fileSystem);
        when(fileSystem.provider()).thenReturn(provider);
        when(provider.exists(eq(denied), any(LinkOption[].class))).thenReturn(true);
        var hidden = new FileSystemException("denied", null, "Operation not permitted");
        when(provider.readAttributes(eq(denied), eq(BasicFileAttributes.class), any(LinkOption[].class)))
                .thenThrow(hidden);
        when(provider.readAttributesIfExists(eq(denied), eq(BasicFileAttributes.class), any(LinkOption[].class)))
                .thenThrow(hidden);

        // when
        Throwable failure =
                catchThrowable(() -> CliInputValidation.rejectExistingNonDirectoryPath("--config-dir", denied));

        // then
        assertThat(failure).isNull();
    }
}
