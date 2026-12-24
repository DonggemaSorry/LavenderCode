package com.lavendercode.core.permission;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

final class SessionApprovals {
    private static final ObjectMapper JSON = new ObjectMapper();

    private record CallKey(Object agent, PermissionMode mode, String toolName,
                           String workingDirectory, JsonNode parameters) {}

    private final Set<CallKey> grants = new HashSet<>();
    private volatile boolean active = true;

    synchronized void revoke() {
        active = false;
        grants.clear();
    }

    PermissionOutcome resolve(ToolCallContext ctx, PermissionDecision.Ask ask, PermissionMode mode,
                              Object agent, HitlGate gate, AtomicBoolean cancelFlag) {
        if (!active || cancelFlag.get()) {
            return cancelled();
        }

        Path workingDirectory = realPathOrOriginal(ctx.workingDirectory());
        CallKey key = new CallKey(agent, mode, ctx.registryName(), workingDirectory.toString(),
            JSON.valueToTree(ctx.rawCall().parameters()));
        if (contains(key)) {
            return PermissionOutcome.allow();
        }

        String detail = ToolMetadata.AGENT_TOOLS.contains(ctx.registryName())
            ? ctx.matchKey() + " " + key.parameters()
            : "execute_command".equals(ctx.registryName())
            ? ctx.matchKey() + " · 工作目录 " + workingDirectory
            : ctx.matchKey();
        HitlRequest request = new HitlRequest(ctx.friendlyName(), detail, ask.triggerReason(), 0);
        HitlChoice choice = gate.awaitDecision(request, () -> !active || cancelFlag.get());
        if (!active || cancelFlag.get()) {
            return cancelled();
        }

        return switch (choice) {
            case ALLOW_ONCE -> PermissionOutcome.allow();
            case ALLOW_SESSION -> grant(key) ? PermissionOutcome.allow() : cancelled();
            case DENY -> PermissionOutcome.deny(new PermissionDecision.Deny(
                "USER", "用户拒绝本次操作", "请调整策略或请求用户授权"));
        };
    }

    private synchronized boolean contains(CallKey key) {
        return active && grants.contains(key);
    }

    private synchronized boolean grant(CallKey key) {
        if (!active) {
            return false;
        }
        grants.add(key);
        return true;
    }

    private static PermissionOutcome cancelled() {
        return PermissionOutcome.deny(new PermissionDecision.Deny("USER", "授权已取消或会话已结束", ""));
    }

    private static Path realPathOrOriginal(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path;
        }
    }
}
