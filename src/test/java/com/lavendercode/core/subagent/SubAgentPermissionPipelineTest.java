package com.lavendercode.core.subagent;

import com.lavendercode.core.permission.*;
import com.lavendercode.core.tool.ToolCall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;

class SubAgentPermissionPipelineTest {

    @TempDir Path root;

    @Test
    void dontAskSkipsHitlForCommand() {
        AtomicBoolean hitlCalled = new AtomicBoolean(false);
        HitlGate gate = (req, flag) -> {
            hitlCalled.set(true);
            return HitlChoice.DENY;
        };
        var pipeline = PermissionPipeline.create(PermissionConfig.empty(), () -> PermissionMode.DEFAULT, gate)
            .forSubAgent(PermissionMode.DONT_ASK, new SubAgentHitlGate(gate, "explore"));
        var ctx = ToolMetadata.from(
            new ToolCall("1", "execute_command", Map.of("command", "ls")), root);
        PermissionOutcome out = pipeline.evaluate(ctx, new AtomicBoolean(false));
        assertThat(out.denied()).isFalse();
        assertThat(hitlCalled).isFalse();
    }

    @Test
    void defaultModeDelegatesToHitlWithPrefix() {
        AtomicBoolean hitlCalled = new AtomicBoolean(false);
        String[] capturedDetail = new String[1];
        HitlGate gate = (req, flag) -> {
            hitlCalled.set(true);
            capturedDetail[0] = req.detail();
            return HitlChoice.DENY;
        };
        var pipeline = PermissionPipeline.create(PermissionConfig.empty(), () -> PermissionMode.DEFAULT, gate)
            .forSubAgent(PermissionMode.DEFAULT, new SubAgentHitlGate(gate, "explore"));
        var ctx = ToolMetadata.from(
            new ToolCall("1", "write_file", Map.of("path", "a.txt", "content", "x")), root);
        PermissionOutcome out = pipeline.evaluate(ctx, new AtomicBoolean(false));
        assertThat(out.denied()).isTrue();
        assertThat(hitlCalled).isTrue();
        assertThat(capturedDetail[0]).contains("[来自 SubAgent explore]");
    }

    @Test
    void parentAllowSkipsHitl() {
        AtomicBoolean hitlCalled = new AtomicBoolean(false);
        HitlGate gate = (req, flag) -> {
            hitlCalled.set(true);
            return HitlChoice.DENY;
        };
        var parentRules = List.of(
            PermissionRule.parse("Write(src/Foo.java)", PermissionRule.Effect.ALLOW));
        var pipeline = PermissionPipeline.create(
                new PermissionConfig(parentRules, PermissionMode.DEFAULT), () -> PermissionMode.DEFAULT, gate)
            .forSubAgent(PermissionMode.DEFAULT, new SubAgentHitlGate(gate, "explore"));
        var ctx = ToolMetadata.from(
            new ToolCall("1", "write_file", Map.of("path", "src/Foo.java", "content", "x")), root);
        PermissionOutcome out = pipeline.evaluate(ctx, new AtomicBoolean(false));
        assertThat(out.allowed()).isTrue();
        assertThat(hitlCalled).isFalse();
    }

    @Test
    void explicitParentDenialAppliesInDontAskMode() {
        var rules = List.of(PermissionRule.parse("Bash(=git status)", PermissionRule.Effect.DENY));
        HitlGate gate = (req, flag) -> HitlChoice.ALLOW_SESSION;
        var pipeline = PermissionPipeline.create(
                new PermissionConfig(rules, PermissionMode.DEFAULT), () -> PermissionMode.DEFAULT, gate)
            .forSubAgent(PermissionMode.DONT_ASK, new SubAgentHitlGate(gate, "explore"));
        var ctx = ToolMetadata.from(
            new ToolCall("1", "execute_command", Map.of("command", "git status")), root);

        assertThat(pipeline.evaluate(ctx, new AtomicBoolean()).deny().source()).isEqualTo("RULE");
    }

    @Test
    void approvalIsBoundToTheAgentAndItsConversation() {
        var prompts = new java.util.concurrent.atomic.AtomicInteger();
        HitlGate approve = (req, flag) -> {
            prompts.incrementAndGet();
            return HitlChoice.ALLOW_SESSION;
        };
        HitlGate deny = (req, flag) -> HitlChoice.DENY;
        var parent = PermissionPipeline.create(PermissionConfig.empty(), () -> PermissionMode.DEFAULT, deny);
        var worker = parent.forSubAgent(PermissionMode.DEFAULT, new SubAgentHitlGate(approve, "worker"));
        var ctx = ToolMetadata.from(
            new ToolCall("1", "execute_command", Map.of("command", "git status")), root);
        var cancel = new AtomicBoolean();

        assertThat(worker.evaluate(ctx, cancel).allowed()).isTrue();
        assertThat(worker.evaluate(ctx, cancel).allowed()).isTrue();
        assertThat(prompts.get()).isEqualTo(1);
        assertThat(parent.forSubAgent(PermissionMode.DEFAULT, new SubAgentHitlGate(deny, "worker"))
            .evaluate(ctx, cancel).denied()).isTrue();
        assertThat(parent.evaluate(ctx, cancel).denied()).isTrue();

        parent.resetSessionApprovals();

        assertThat(worker.evaluate(ctx, cancel).denied()).isTrue();
        assertThat(parent.forSubAgent(PermissionMode.DEFAULT, deny).evaluate(ctx, cancel).denied()).isTrue();
    }
}
