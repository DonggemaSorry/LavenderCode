package com.lavendercode.chat.terminal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Transient content versions for a single task. Never persist source data or use mtimes as proof. */
record TaskInputs(Map<String, TaskChanges.Version> files, boolean git) {
    private static final Set<String> EXCLUDED = Set.of(".git", ".lavendercode", ".worktrees", ".gradle",
        ".venv", ".pytest_cache", "__pycache__", "node_modules");
    private static final Set<String> OUTPUT_DIRS = Set.of("target", "build", "dist", "coverage");

    static boolean isInput(Path relative) {
        boolean source = false;
        for (Path part : relative) {
            String name = part.toString();
            if (name.equals("src")) source = true;
            if (EXCLUDED.contains(name) || (!source && OUTPUT_DIRS.contains(name))) return false;
        }
        return !relative.getFileName().toString().endsWith(".log");
    }

    /** Used outside a recorded Git worktree, or for a single file write. Never follow links. */
    static TaskInputs scan(Path root, Path session, Path target) throws IOException {
        var versions = new TreeMap<String, TaskChanges.Version>();
        if (target != null) {
            if (!target.startsWith(root) || root.equals(target)) throw new IOException("目标不在当前工作区");
            String key = name(root.relativize(target));
            var version = TaskChanges.readVersion(root, key, TaskChanges.SNAPSHOT_LIMIT);
            if (version != null) versions.put(key, version);
        } else {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                private int remaining = TaskChanges.SNAPSHOT_LIMIT;

                @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) {
                    if (!path.equals(root) && (path.equals(session) || !isInput(root.relativize(path)))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                    Path relative = root.relativize(path);
                    if (!attrs.isRegularFile() || !isInput(relative)
                            || (session != null && path.equals(session.resolve("task-progress.json")))) {
                        return FileVisitResult.CONTINUE;
                    }
                    String key = name(relative);
                    var version = TaskChanges.readVersion(root, key, remaining);
                    if (version == null) throw new IOException("扫描期间文件发生变化");
                    remaining -= Math.toIntExact(attrs.size());
                    versions.put(key, version);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        return new TaskInputs(versions, false);
    }

    /** Fingerprint the ordered path/version pairs, never the source text, in the checkpoint. */
    String id() {
        var manifest = new StringBuilder();
        files.forEach((path, version) -> manifest.append(path).append('\0')
            .append(version.hash()).append('\0').append(version.executable()).append('\n'));
        return TaskChanges.hash(manifest.toString().getBytes(StandardCharsets.UTF_8));
    }

    Set<String> differences(TaskInputs after) {
        var changed = new TreeSet<>(files.keySet());
        changed.addAll(after.files.keySet());
        changed.removeIf(path -> Objects.equals(files.get(path), after.files.get(path)));
        return changed;
    }

    private static String name(Path relative) {
        return relative.toString().replace('\\', '/');
    }
}
