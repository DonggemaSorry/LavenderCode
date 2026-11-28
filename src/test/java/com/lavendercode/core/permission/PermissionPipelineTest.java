package com.lavendercode.core.permission;

import com.lavendercode.core.tool.ToolCall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;

class PermissionPipelineTest {
    @TempDir Path root;

    @Test
    void blacklistShortCircuitsBeforeSandbox() {
        var mode = new AtomicReference<>(PermissionMode.BYPASS_PERMISSIONS);
        var pipeline = PermissionPipeline.create(
            PermissionConfig.empty(), mode::get, (req, f) -> HitlChoice.ALLOW_ONCE);
        var ctx = ToolMetadata.from(new ToolCall("1", "execute_command", Map.of("command", "rm -rf /")), root);
        var outcome = pipeline.evaluate(ctx, new AtomicBoolean(false));
        assertThat(outcome.denied()).isTrue();
        assertThat(outcome.deny().source()).isEqualTo("BLACKLIST");
    }

    @Test
    void allowRuleSkipsModeFallback() {
        var rules = List.of(PermissionRule.parse("Read(*)", PermissionRule.Effect.ALLOW));
        var cfg = new PermissionConfig(rules, PermissionMode.DEFAULT);
        var pipeline = PermissionPipeline.create(cfg, () -> PermissionMode.DEFAULT,
            (req, f) -> HitlChoice.DENY);
        var ctx = ToolMetadata.from(new ToolCall("1", "read_file", Map.of("path", "x")), root);
        assertThat(pipeline.evaluate(ctx, new AtomicBoolean(false)).allowed()).isTrue();
    }

    @Test
    void askDelegatesToHitlGate() {
        var pipeline = PermissionPipeline.create(
            PermissionConfig.empty(), () -> PermissionMode.DEFAULT,
            (req, f) -> HitlChoice.DENY);
        var ctx = ToolMetadata.from(
            new ToolCall("1", "write_file", Map.of("path", "a.txt", "content", "x")), root);
        var outcome = pipeline.evaluate(ctx, new AtomicBoolean(false));
        assertThat(outcome.denied()).isTrue();
        assertThat(outcome.deny().source()).isEqualTo("USER");
    }

    @Test
    void parseFailedDeniesAtStart() {
        var pipeline = PermissionPipeline.create(
            PermissionConfig.empty(), () -> PermissionMode.BYPASS_PERMISSIONS,
            (req, f) -> HitlChoice.ALLOW_ONCE);
        var ctx = ToolMetadata.from(new ToolCall("1", "read_file", Map.of(), "bad json"), root);
        var outcome = pipeline.evaluate(ctx, new AtomicBoolean(false));
        assertThat(outcome.denied()).isTrue();
        assertThat(outcome.deny().source()).isEqualTo("PARSE");
    }

    @Test
    void sessionApprovalReusesAnExactCallWithoutWritingProjectRules() {
        var prompts = new AtomicInteger();
        var pipeline = PermissionPipeline.create(
            PermissionConfig.empty(), () -> PermissionMode.DEFAULT,
            (req, f) -> prompts.getAndIncrement() == 0 ? HitlChoice.ALLOW_SESSION : HitlChoice.DENY);
        var params = Map.<String, Object>of("command", "git status");
        var cancel = new AtomicBoolean();

        assertThat(pipeline.evaluate(ToolMetadata.from(new ToolCall("1", "execute_command", params), root), cancel)
            .allowed()).isTrue();
        assertThat(pipeline.evaluate(ToolMetadata.from(new ToolCall("2", "execute_command", params), root), cancel)
            .allowed()).isTrue();
        assertThat(prompts.get()).isEqualTo(1);
        assertThat(root.resolve(".lavendercode/permissions.local.yaml")).doesNotExist();

        pipeline.resetSessionApprovals();

        assertThat(pipeline.evaluate(ToolMetadata.from(new ToolCall("3", "execute_command", params), root), cancel)
            .denied()).isTrue();
        assertThat(prompts.get()).isEqualTo(2);
    }

    @Test
    void singleApprovalAndDenialDoNotAuthorizeLaterCalls() {
        var prompts = new AtomicInteger();
        var pipeline = PermissionPipeline.create(
            PermissionConfig.empty(), () -> PermissionMode.DEFAULT,
            (req, f) -> prompts.getAndIncrement() == 0 ? HitlChoice.ALLOW_ONCE : HitlChoice.DENY);
        var ctx = ToolMetadata.from(
            new ToolCall("1", "execute_command", Map.of("command", "git status")), root);
        var cancel = new AtomicBoolean();

        assertThat(pipeline.evaluate(ctx, cancel).allowed()).isTrue();
        assertThat(pipeline.evaluate(ctx, cancel).denied()).isTrue();
        assertThat(pipeline.evaluate(ctx, cancel).denied()).isTrue();
        assertThat(prompts.get()).isEqualTo(3);
    }

    @Test
    void differentArgumentsOrPermissionModeRequireASeparateApproval() {
        var mode = new AtomicReference<>(PermissionMode.DEFAULT);
        var prompts = new AtomicInteger();
        var pipeline = PermissionPipeline.create(PermissionConfig.empty(), mode::get,
            (req, f) -> prompts.getAndIncrement() == 0 ? HitlChoice.ALLOW_SESSION : HitlChoice.DENY);
        var readBranch = ToolMetadata.from(
            new ToolCall("1", "mcp__test__tool", Map.of("query", Map.of("branch", "main"))), root);
        var otherBranch = ToolMetadata.from(
            new ToolCall("2", "mcp__test__tool", Map.of("query", Map.of("branch", "dev"))), root);
        var cancel = new AtomicBoolean();

        assertThat(pipeline.evaluate(readBranch, cancel).allowed()).isTrue();
        assertThat(pipeline.evaluate(otherBranch, cancel).denied()).isTrue();
        mode.set(PermissionMode.PLAN);
        assertThat(pipeline.evaluate(readBranch, cancel).denied()).isTrue();
        assertThat(prompts.get()).isEqualTo(3);
    }

    @Test
    void approvalArrivingAfterSessionResetCannotAuthorizeEitherConversation() {
        var parent = new AtomicReference<PermissionPipeline>();
        var prompts = new AtomicInteger();
        parent.set(PermissionPipeline.create(PermissionConfig.empty(), () -> PermissionMode.DEFAULT, (req, f) -> {
            if (prompts.getAndIncrement() == 0) {
                parent.get().resetSessionApprovals();
                return HitlChoice.ALLOW_SESSION;
            }
            return HitlChoice.DENY;
        }));
        var ctx = ToolMetadata.from(
            new ToolCall("1", "execute_command", Map.of("command", "git status")), root);
        var cancel = new AtomicBoolean();

        assertThat(parent.get().evaluate(ctx, cancel).denied()).isTrue();
        assertThat(parent.get().evaluate(ctx, cancel).denied()).isTrue();
        assertThat(prompts.get()).isEqualTo(2);
    }
}
