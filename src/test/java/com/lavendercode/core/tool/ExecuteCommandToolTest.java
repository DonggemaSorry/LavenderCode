package com.lavendercode.core.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

class ExecuteCommandToolTest {
    @TempDir Path root;
    ExecuteCommandTool enabledTool = new ExecuteCommandTool(true, 30, 10000);
    ExecuteCommandTool disabledTool = new ExecuteCommandTool(false, 30, 10000);

    @Test
    void echoCommand() {
        var r = enabledTool.execute(Map.of("command", "echo hello"));
        assertThat(r.success()).isTrue();
        assertThat(r.content()).contains("hello");
    }

    @Test
    void commandDisabled() {
        var r = disabledTool.execute(Map.of("command", "echo test"));
        assertThat(r.success()).isFalse();
        assertThat(r.errorCategory()).isEqualTo("COMMAND_DISABLED");
    }

    @Test
    void invalidParameters() {
        var r = enabledTool.execute(Map.of());
        assertThat(r.errorCategory()).isEqualTo("INVALID_PARAMETER");
    }

    private String noisyCommand() {
        String text = "x".repeat(256);
        return System.getProperty("os.name").startsWith("Windows")
            ? "(for /L %i in (1,1,1024) do @echo " + text + ") 1>&2 & (for /L %i in (1,1,1024) do @echo " + text + ")"
            : "i=0; while [ $i -lt 1024 ]; do echo " + text + " >&2; echo " + text + "; i=$((i+1)); done";
    }

    @Test void drainsBothPipesEvenAfterOutputCapAndPreservesExitCode() {
        var result = new ExecuteCommandTool(true, 6, 80)
            .execute(Map.of("command", noisyCommand() + (isWindows() ? " & exit /b 7" : "; exit 7")));
        assertThat(result.errorCategory()).isEqualTo("COMMAND_FAILED");
        assertThat(result.summary()).contains("exit 7");
        assertThat(result.errorDetail()).contains("stdout:\nx", "stderr:\nx", "[truncated]").hasSizeLessThan(260);
    }

    @Test void successfulCommandCanFillStderrWithoutStalling() {
        var result = new ExecuteCommandTool(true, 6, 512)
            .execute(Map.of("command", noisyCommand() + (isWindows() ? " & exit /b 0" : "; exit 0")));
        assertThat(result.success()).as(result.toString()).isTrue();
        assertThat(result.content()).contains("x".repeat(100), "[truncated]").hasSizeLessThan(1200);
    }

    @Test void failedVerificationExposesBoundedTailDiagnosticsToTheModel() {
        String end = isWindows() ? " & echo compile-error-location & exit /b 1" : "; echo compile-error-location; exit 1";
        var result = new ExecuteCommandTool(true, 6, 128).execute(Map.of("command", noisyCommand() + end));
        assertThat(result.errorCategory()).isEqualTo("COMMAND_FAILED");
        assertThat(result.content()).contains("exit 1", "compile-error-location", "[truncated]").hasSizeLessThan(600);
        assertThat(result.errorDetail()).contains("compile-error-location");
    }

    @Test void stdinIsClosedForNonInteractiveCommands() {
        var result = new ExecuteCommandTool(true, 3, 100)
            .execute(Map.of("command", isWindows() ? "set /p ignored= & echo done" : "cat; echo done"));
        assertThat(result.content()).contains("done");
    }

    @Test void timeoutStopsChildProcessAsWellAsShell() throws Exception {
        Files.writeString(root.resolve("Wait.java"), """
            class Wait {
                public static void main(String[] args) throws Exception {
                    java.nio.file.Files.writeString(java.nio.file.Path.of("pid"), "" + ProcessHandle.current().pid());
                    Thread.sleep(30000);
                }
            }
            """);
        String java = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java").toString();
        String command = "\"" + java + "\" Wait.java" + (isWindows() ? " & echo done" : "; echo done");
        var result = new ExecuteCommandTool(true, 5, 200)
            .execute(ToolContext.empty().withCwd(root), Map.of("command", command));
        assertThat(result.errorCategory()).isEqualTo("TIMEOUT");
        var child = ProcessHandle.of(Long.parseLong(Files.readString(root.resolve("pid"))));
        if (child.isPresent()) {
            try {
                child.get().onExit().get(3, TimeUnit.SECONDS);
            } finally {
                if (child.get().isAlive()) child.get().destroyForcibly();
            }
        }
    }

    private boolean isWindows() {
        return System.getProperty("os.name").startsWith("Windows");
    }
}
