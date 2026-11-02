package ch.fmartin.symphony.trello.setup;

import static ch.fmartin.symphony.trello.setup.InstallerScriptFixture.isWindows;
import static ch.fmartin.symphony.trello.setup.InstallerScriptFixture.run;

import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/// Preserve the raw registry value, including unexpanded %USERPROFILE% references and its value kind.
final class WindowsUserPathGuard implements BeforeAllCallback, AfterAllCallback {
    private static final String OPEN_KEY = """
            $ErrorActionPreference = 'Stop'
            $key = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey($env:SYMPHONY_TEST_PATH_KEY, $true)
            """;
    private final String key;
    private String originalPath = "";

    WindowsUserPathGuard() {
        this("Environment");
    }

    WindowsUserPathGuard(String key) {
        this.key = key;
    }

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        if (isWindows()) {
            originalPath = capture();
        }
    }

    String capture() throws IOException, InterruptedException {
        var result = run(
                Map.of("SYMPHONY_TEST_PATH_KEY", key),
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                OPEN_KEY + """
                $raw = $key.GetValue('Path', $null, [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames)
                if ($null -eq $raw) { [Console]::Write('Absent'); exit 0 }
                $kind = $key.GetValueKind('Path')
                if ($kind -notin 'String','ExpandString') { throw 'Unsupported user PATH registry type' }
                [Console]::Write([string]$kind + ':' + [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($raw)))
                """);
        result.assertSuccess();
        return result.output().strip();
    }

    @Override
    public void afterAll(ExtensionContext context) throws Exception {
        if (!originalPath.isEmpty()) {
            run(
                            Map.of("SYMPHONY_TEST_PATH_KEY", key, "SYMPHONY_TEST_USER_PATH", originalPath),
                            "powershell.exe",
                            "-NoProfile",
                            "-NonInteractive",
                            "-Command",
                            OPEN_KEY + """
                            if ($env:SYMPHONY_TEST_USER_PATH -eq 'Absent') {
                              $key.DeleteValue('Path', $false)
                            } else {
                              $kind, $encoded = $env:SYMPHONY_TEST_USER_PATH -split ':', 2
                              $raw = [Text.Encoding]::Unicode.GetString([Convert]::FromBase64String($encoded))
                              $key.SetValue('Path', $raw, [Microsoft.Win32.RegistryValueKind]$kind)
                            }
                            """)
                    .assertSuccess();
        }
    }
}
