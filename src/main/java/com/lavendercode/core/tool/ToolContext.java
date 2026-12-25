package com.lavendercode.core.tool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

public final class ToolContext {
    private final Path cwd;
    private final ToolExecution execution;

    private ToolContext(Path cwd, ToolExecution execution) {
        this.cwd = cwd;
        this.execution = execution;
    }

    public static ToolContext empty() {
        return new ToolContext(null, null);
    }

    public ToolContext withCwd(Path dir) {
        return new ToolContext(dir == null ? null : dir.toAbsolutePath().normalize(), execution);
    }

    ToolContext withExecution(ToolExecution execution) {
        return new ToolContext(cwd, execution);
    }

    public void checkActive() {
        if (execution != null) execution.checkActive();
        else if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
    }

    void writeString(Path path, String content, boolean createParents) throws IOException {
        if (execution != null) execution.beginCommit();
        try {
            checkActive();
            if (createParents && path.getParent() != null && !Files.exists(path.getParent())) {
                Files.createDirectories(path.getParent());
            }
            checkActive();
            Files.writeString(path, content);
        } finally {
            if (execution != null) execution.endCommit();
        }
    }

    public Optional<Path> cwd() {
        return Optional.ofNullable(cwd);
    }

    public Path resolvePath(String p) {
        if (p == null || p.isBlank() || ".".equals(p)) {
            return cwd != null ? cwd : Path.of("").toAbsolutePath().normalize();
        }
        Path path = Path.of(p);
        if (path.isAbsolute()) {
            return path.normalize();
        }
        Path base = cwd != null ? cwd : Path.of("").toAbsolutePath();
        return base.resolve(path).normalize();
    }
}
