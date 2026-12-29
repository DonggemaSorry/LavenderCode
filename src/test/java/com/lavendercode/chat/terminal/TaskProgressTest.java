package com.lavendercode.chat.terminal;

import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolRegistry;
import com.lavendercode.core.tool.ToolResult;
import com.lavendercode.core.tool.WriteFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TaskProgressTest {
    @TempDir Path workspace;

    @Test
    void checkpointDistinguishesAnInFlightWriteFromACompletedWrite() throws Exception {
        Path session = Files.createDirectory(workspace.resolve("session"));
        var write = new WriteFileTool();
        var previous = ToolRegistry.get(write.name());
        ToolRegistry.register(write);
        try {
            var progress = new TaskProgress(session, "finish the fix", workspace);
            progress.begin(false);
            var calls = List.of(new ToolCall("write", write.name(), Map.of("path", "result.txt")));
            progress.beforeBatch(calls);

            var interrupted = TaskProgress.load(session);
            assertThat(interrupted.finished()).isFalse();
            assertThat(interrupted.unconfirmedOperations()).containsExactly("write_file result.txt");

            interrupted.begin(true);
            var checked = TaskProgress.load(session);
            assertThat(checked.unconfirmedOperations()).isEmpty();
            assertThat(checked.continuationPrompt()).contains("用户已核查", "write_file result.txt");

            progress.afterBatch(calls, List.of(ToolResult.success("written", "")));
            var saved = TaskProgress.load(session);
            assertThat(saved.unconfirmedOperations()).isEmpty();
            assertThat(saved.continuationPrompt()).contains("write_file result.txt · 成功", "尚未验证");

            progress.complete();
            assertThat(TaskProgress.load(session).finished()).isFalse();
            progress.afterBatch(List.of(new ToolCall("test","execute_command",Map.of("command","mvn test"))),
                List.of(ToolResult.success("verified", "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0")));
            progress.complete();
            assertThat(TaskProgress.load(session).finished()).isTrue();
        } finally {
            if (previous == null) ToolRegistry.unregister(write.name());
            else ToolRegistry.register(previous);
        }
    }
}
