package com.lavendercode.core.tool;

import java.io.InputStreamReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;

public class ExecuteCommandTool implements Tool {
    private final boolean enabled;
    private final long timeoutSeconds;
    private final int maxOutputChars;

    public ExecuteCommandTool(boolean enabled, long timeoutSeconds, int maxOutputChars) {
        this.enabled = enabled;
        this.timeoutSeconds = timeoutSeconds;
        this.maxOutputChars = Math.max(0, maxOutputChars);
    }

    @Override
    public String name() {
        return "execute_command";
    }

    @Override
    public String description() {
        return "Executes a shell command in the working directory. Returns stdout, stderr, and exit code.";
    }

    @Override
    public ToolParameterSchema parameters() {
        return new ToolParameterSchema("object",
            Map.of(
                "command", new ToolParameterSchema.PropertyDef("string", "Shell 命令", null, null),
                "working_dir", new ToolParameterSchema.PropertyDef("string", "工作目录", null, null)
            ), List.of("command"));
    }

    @Override
    public ToolResult execute(Map<String, Object> params) {
        return execute(ToolContext.empty(), params);
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> params) {
        if (!enabled) {
            return ToolResult.error("COMMAND_DISABLED", "命令执行已禁用", "Command execution is disabled in configuration");
        }

        String command = (String) params.get("command");
        if (command == null || command.isBlank()) {
            return ToolResult.error("INVALID_PARAMETER", "命令为空", "command is null or blank");
        }

        String workingDir = (String) params.get("working_dir");
        File dir = workingDir != null
            ? ctx.resolvePath(workingDir).toFile()
            : ctx.resolvePath("").toFile();

        try {
            ProcessBuilder pb = new ProcessBuilder();
            boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
            if (isWindows) {
                pb.command("cmd.exe", "/c", command);
            } else {
                pb.command("sh", "-c", command);
            }
            pb.directory(dir);
            pb.redirectErrorStream(false);

            ctx.checkActive();
            return runCommand(pb.start());
        } catch (IOException e) {
            return ToolResult.error("TOOL_ERROR", "命令执行失败", e.getMessage());
        }
    }

    private ToolResult runCommand(Process process) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        // Native pipe reads can block a virtual-thread carrier on JDK 21. Each pipe needs its own reader.
        var out = drain(process.getInputStream(), "stdout");
        var err = drain(process.getErrorStream(), "stderr");
        boolean completed = false;
        try {
            process.getOutputStream().close();
            if (!process.waitFor(remaining(deadline), TimeUnit.NANOSECONDS)) throw new TimeoutException();
            String stdout = out.get(remaining(deadline), TimeUnit.NANOSECONDS);
            String stderr = err.get(remaining(deadline), TimeUnit.NANOSECONDS);
            completed = true;
            int exitCode = process.exitValue();
            if (exitCode == 0) {
                String text = stderr.isEmpty() ? stdout : stdout + "\nstderr:\n" + stderr;
                return ToolResult.success("0·" + text.lines().count() + "行", text);
            }
            String first = stderr.lines().findFirst().orElse("");
            String summary = "失败 (exit " + exitCode + ")·" + first.substring(0, Math.min(first.length(), 200));
            String detail = "stdout:\n" + stdout + "\nstderr:\n" + stderr;
            // Providers send content or summary, never errorDetail. Keep the bounded diagnostics visible.
            return new ToolResult(false, summary, summary + "\n" + detail, "COMMAND_FAILED", detail, null);
        } catch (TimeoutException timeout) {
            return ToolResult.error("TIMEOUT", "超时 (" + timeoutSeconds + "s)·" + name() + "，结果待核查",
                "命令或输出读取超时，请检查实际影响后再试");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return ToolResult.error("CANCELLED_UNCERTAIN", "命令已中断，结果待核查", "请检查实际影响后再试");
        } catch (IOException | ExecutionException failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            return ToolResult.error("TOOL_ERROR", "命令输入输出失败", cause.getMessage());
        } finally {
            if (!completed) {
                try {
                    process.descendants().toList().reversed().forEach(ProcessHandle::destroyForcibly);
                } finally {
                    if (process.isAlive()) process.destroyForcibly();
                    out.cancel(true);
                    err.cancel(true);
                }
            }
        }
    }

    private static long remaining(long deadline) {
        return Math.max(0, deadline - System.nanoTime());
    }

    private FutureTask<String> drain(InputStream stream, String channel) {
        var reader = new FutureTask<>(() -> readStream(stream));
        Thread.ofPlatform().daemon().name("command-" + channel).start(reader);
        return reader;
    }

    private String readStream(InputStream stream) throws IOException {
        try (var reader = new InputStreamReader(stream)) {
            StringBuilder text = new StringBuilder();
            char[] buffer = new char[8192];
            boolean truncated = false;
            int head = (maxOutputChars + 1) / 2;
            int tail = maxOutputChars - head;
            int count;
            while ((count = reader.read(buffer)) != -1) {
                text.append(buffer, 0, count);
                if (text.length() > maxOutputChars) {
                    // Build and test failures tend to be at the end of an otherwise long log.
                    text.delete(head, text.length() - tail);
                    truncated = true;
                }
            }
            if (truncated) {
                int left = head > 0 && Character.isHighSurrogate(text.charAt(head - 1)) ? head - 1 : head;
                int right = tail > 0 && Character.isLowSurrogate(text.charAt(head)) ? head + 1 : head;
                text.replace(left, right, "\n...[truncated]\n");
            }
            return text.toString();
        }
    }
}
