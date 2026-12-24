package com.lavendercode.core.permission;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;

public final class SandboxLayer implements PermissionLayer {

    @Override
    public Optional<PermissionDecision> evaluate(ToolCallContext ctx) {
        if (ctx.sandboxPaths().isEmpty()) {
            return Optional.empty();
        }
        Path root = ctx.projectRoot().toAbsolutePath().normalize();
        try {
            Path realRoot = root.toRealPath();
            for (Path target : ctx.sandboxPaths()) {
                Path absolute = root.resolve(target).normalize();
                if (!absolute.startsWith(root) || !nearestExistingPath(absolute).toRealPath().startsWith(realRoot)) {
                    return Optional.of(new PermissionDecision.Deny(
                        "SANDBOX",
                        "路径超出项目根目录: " + target,
                        "请使用项目内路径"));
                }
            }
        } catch (IOException | SecurityException e) {
            return Optional.of(new PermissionDecision.Deny(
                "SANDBOX", "无法确认文件路径位于项目内", "请检查路径、符号链接和目录访问权限"));
        }
        return Optional.empty();
    }

    // New files can have missing parents. Stop at a dangling link so toRealPath fails closed.
    private static Path nearestExistingPath(Path candidate) {
        while (candidate.getParent() != null && Files.notExists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            candidate = candidate.getParent();
        }
        return candidate;
    }
}
