package com.lavendercode.chat.terminal;

import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TaskEvidenceTest {
    @TempDir Path workspace;

    @Test
    void reportsOnlyActualVerificationAndMarksChecksBeforeAnEdit() {
        var evidence = new TaskEvidence(workspace);
        evidence.recordBatch(List.of(
            new ToolCall("1", "execute_command", Map.of("command", "mvn -q test")),
            new ToolCall("2", "edit_file", Map.of("path", "src/main.txt")),
            new ToolCall("3", "execute_command", Map.of("command", "echo mvn test")),
            new ToolCall("4", "execute_command", Map.of("command", "mvn test -DskipTests"))),
            List.of(ok(), ok(), ok(), ok()));

        assertThat(evidence.report()).contains("src/main.txt", "mvn -q test", "早于后续修改", "尚未验证")
            .doesNotContain("echo", "skipTests");

        evidence.recordBatch(List.of(new ToolCall("5", "execute_command", Map.of("command", "mvn test"))),
            List.of(ToolResult.error("COMMAND_FAILED", "exit 1", "")));
        assertThat(evidence.report()).contains("mvn test · 退出失败", "最近一次验证未成功")
            .doesNotContain("尚未验证");
    }

    @Test
    void declinedCommandAndFailedWriteDoNotCountAsCompletedWork() {
        var evidence = new TaskEvidence(workspace);
        var denied = ToolResult.error("PERMISSION_DENIED", "denied", "");
        evidence.recordBatch(List.of(
            new ToolCall("1", "write_file", Map.of("path", "absent.txt")),
            new ToolCall("2", "execute_command", Map.of("command", "./mvnw test", "working_dir", "module"))),
            List.of(denied, denied));

        assertThat(evidence.report()).contains("执行结果未确认", "目录 module").doesNotContain("absent.txt");
    }

    @Test
    void timedOutMutationInvalidatesEarlierTestsWithoutClaimingAWrite() {
        var evidence = new TaskEvidence(workspace);
        evidence.recordBatch(List.of(
            new ToolCall("1", "write_file", Map.of("path", "first.txt")),
            new ToolCall("2", "execute_command", Map.of("command", "mvn test")),
            new ToolCall("3", "edit_file", Map.of("path", "unknown.txt"))),
            List.of(ok(), ok(), ToolResult.error("TIMEOUT", "timeout", "")));
        assertThat(evidence.report()).contains("早于后续修改", "尚未验证").doesNotContain("unknown.txt");
    }

    @Test
    void aCheckOutsideTheActiveWorkspaceDoesNotVerifyItsEdits() {
        var evidence = new TaskEvidence(workspace);
        evidence.recordBatch(List.of(
            new ToolCall("1", "write_file", Map.of("path", "result.txt")),
            new ToolCall("2", "execute_command", Map.of("command", "mvn test", "working_dir", "../other"))),
            List.of(ok(), ok()));

        assertThat(evidence.report()).contains("退出成功", "工作区外", "尚未验证");
    }

    private static ToolResult ok() { return ToolResult.success("ok", ""); }
}
