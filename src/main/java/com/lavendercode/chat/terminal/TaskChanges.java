package com.lavendercode.chat.terminal;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Working-tree changes observed during mutating tool calls in one persisted task. */
final class TaskChanges {
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int SNAPSHOT_LIMIT = 64 * 1024 * 1024;
    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    private static final Version UNSUPPORTED = new Version("", false);

    record Version(String hash, boolean executable) {}
    record Change(Version before, Version after) {}
    record Journal(String worktree, String head, Map<String, Change> changes, String problem) {}
    private record FileState(Version version, byte[] bytes) {}
    private record GitResult(int exit, byte[] output) {}

    private final Path storage;
    private final Path directory;
    private Map<String, FileState> before;
    private Set<String> ignoredBefore;
    private Set<Path> scopedPaths;
    private Path batchRoot;
    private String batchHead;

    TaskChanges(Path storage, Path directory) {
        this.storage = storage;
        this.directory = directory;
    }

    void beforeBatch() throws IOException {
        beforeBatch(null);
    }

    void beforeBatch(List<Path> targets) throws IOException {
        batchRoot = worktree();
        batchHead = gitHead(batchRoot);
        scopedPaths = null;
        if (targets != null) {
            scopedPaths = new HashSet<>();
            for (Path target : targets) {
                if (!target.startsWith(batchRoot) || target.equals(batchRoot)) {
                    throw new IOException("工具目标位于 Git 工作树范围之外 · " + target);
                }
                Path relative = batchRoot.relativize(target);
                safePath(batchRoot, relative.toString());
                Path existing = target;
                while (Files.notExists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
                if (!existing.toRealPath().equals(existing) || Files.isSymbolicLink(existing)) {
                    throw new IOException("无法可靠记录符号链接目标 · " + target);
                }
                scopedPaths.add(relative);
            }
        }
        ignoredBefore = names(checkedGit(batchRoot, "ls-files", "--others", "--ignored", "--exclude-standard",
            "--directory", "-z"));
        before = snapshot(batchRoot, Set.of());
    }

    TaskInputs beforeInputs() {
        // Git omits ignored files. An explicit tool target still needs a content check.
        if (scopedPaths != null && before.isEmpty()) return null;
        return inputs(before);
    }

    // Reuse the same content digests for verification and undo. Never expose the journal's bytes.
    private TaskInputs inputs(Map<String, FileState> files) {
        if (files == null || !batchRoot.equals(directory)) return null;
        return inputs(files, scopedPaths != null);
    }

    private static TaskInputs inputs(Map<String, FileState> files, boolean direct) {
        var versions = new TreeMap<String, Version>();
        files.forEach((path, state) -> {
            if (direct || TaskInputs.isInput(Path.of(path))) versions.put(path, state.version());
        });
        return new TaskInputs(versions, true);
    }

    TaskInputs currentInputs() throws IOException {
        return inputs(snapshot(directory, Set.of()), false);
    }

    TaskInputs afterBatch() throws IOException {
        if (before == null) return null;
        try {
            Journal journal = load();
            verifyWorktree(journal, batchRoot, batchHead);
            var after = snapshot(batchRoot, before.keySet());
            var paths = new TreeSet<>(before.keySet());
            paths.addAll(after.keySet());
            var changes = new TreeMap<>(journal.changes());
            String problem = journal.problem();
            for (String path : paths) {
                FileState old = before.get(path);
                FileState updated = after.get(path);
                Version from = old == null ? null : old.version();
                Version to = updated == null ? null : updated.version();
                if (java.util.Objects.equals(from, to) || (from == null && wasIgnored(path))) continue;
                if (scopedPaths == null) {
                    problem = "检测到 Shell 等工具执行期间的工作树变更，无法安全确认每项改动的来源";
                }
                if (UNSUPPORTED.equals(from) || UNSUPPORTED.equals(to)) {
                    problem = "检测到非普通文件变更 · " + path;
                    continue;
                }
                Change previous = changes.get(path);
                if (previous != null && !java.util.Objects.equals(previous.after(), from)) {
                    problem = "文件在工具调用之间发生额外改动 · " + path;
                    changes.remove(path);
                    continue;
                }
                Version original = previous == null ? from : previous.before();
                if (java.util.Objects.equals(original, to)) {
                    changes.remove(path);
                } else {
                    if (previous == null) store(old);
                    store(updated);
                    changes.put(path, new Change(original, to));
                }
            }
            if (!changes.equals(journal.changes()) || !java.util.Objects.equals(problem, journal.problem())) {
                save(new Journal(batchRoot.toString(), batchHead, changes, problem));
            }
            return inputs(after);
        } finally {
            discardSnapshot();
        }
    }

    void discardSnapshot() {
        before = null;
        ignoredBefore = null;
        scopedPaths = null;
        batchRoot = null;
        batchHead = null;
    }

    void markIncomplete(String reason) throws IOException {
        Journal journal = load();
        if (journal.problem() == null) save(new Journal(journal.worktree(), journal.head(), journal.changes(), reason));
    }

    String problem() throws IOException { return load().problem(); }

    byte[] patch() throws IOException {
        return patch(load());
    }

    Path exportPatch(String path) throws IOException {
        byte[] patch = patch();
        if (patch.length == 0) return null;
        if (path == null || path.isBlank()) {
            return Files.write(Files.createTempFile(storage, "task-", ".patch"), patch);
        }
        String name = path.strip();
        if (name.length() > 1 && name.startsWith("\"") && name.endsWith("\"")) {
            name = name.substring(1, name.length() - 1);
        }
        Path file = directory.resolve(name).normalize();
        return Files.write(file, patch, StandardOpenOption.CREATE_NEW);
    }

    int undo() throws IOException {
        Journal journal = load();
        if (journal.problem() != null) throw new IOException(journal.problem());
        if (journal.changes().isEmpty()) return 0;
        Path root = worktree();
        Path file = Files.createTempFile(storage, "undo-", ".patch");
        try {
            Files.write(file, patch(journal));
            verifyWorktree(journal, root, gitHead(root));
            checkedGit(root, "apply", "--reverse", "--check", "--whitespace=nowarn", "-p2", file.toString());
            for (var item : journal.changes().entrySet()) {
                FileState current = read(root, item.getKey(), SNAPSHOT_LIMIT);
                Version expected = item.getValue().after();
                if (!java.util.Objects.equals(expected, current == null ? null : current.version())) {
                    throw new IOException("文件在任务之后发生改动 · " + item.getKey());
                }
            }
            checkedGit(root, "apply", "--reverse", "--whitespace=nowarn", "-p2", file.toString());
            save(new Journal(root.toString(), journal.head(), Map.of(), null));
            return journal.changes().size();
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private byte[] patch(Journal journal) throws IOException {
        if (journal.changes().isEmpty()) return new byte[0];
        Path scratch = Files.createTempDirectory(storage, "patch-");
        try {
            Path old = Files.createDirectory(scratch.resolve("before"));
            Path updated = Files.createDirectory(scratch.resolve("after"));
            for (var item : journal.changes().entrySet()) {
                materialize(old, item.getKey(), item.getValue().before());
                materialize(updated, item.getKey(), item.getValue().after());
            }
            GitResult result = git(scratch, "diff", "--no-index", "--binary", "--no-renames", "--no-ext-diff",
                "--no-textconv", "--no-color", "--unified=3", "--src-prefix=a/", "--dst-prefix=b/", "--", "before", "after");
            if (result.exit() != 1 || result.output().length == 0) throw new IOException("无法生成任务补丁");
            return result.output();
        } finally {
            try (var files = Files.walk(scratch)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private Map<String, FileState> snapshot(Path root, Set<String> knownPaths) throws IOException {
        var paths = names(checkedGit(root, "ls-files", "--cached", "--others", "--exclude-standard", "-z"));
        paths.addAll(knownPaths);
        if (scopedPaths != null) paths.removeIf(path -> !scopedPaths.contains(Path.of(path)));
        var files = new TreeMap<String, FileState>();
        int remaining = SNAPSHOT_LIMIT;
        for (String path : paths) {
            if (path.equals(".lavendercode") || path.startsWith(".lavendercode/")) continue;
            FileState state = read(root, path, remaining);
            if (state != null) {
                files.put(path, state);
                remaining -= state.bytes().length;
            }
        }
        return files;
    }

    static Version readVersion(Path root, String path, int limit) throws IOException {
        FileState state = read(root, path, limit);
        return state == null ? null : state.version();
    }

    private static FileState read(Path root, String path, int limit) throws IOException {
        Path target = safePath(root, path);
        Path parent = root;
        for (Path part : root.relativize(target.getParent())) {
            parent = parent.resolve(part);
            if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                return Files.notExists(parent, LinkOption.NOFOLLOW_LINKS) ? null : new FileState(UNSUPPORTED, new byte[0]);
            }
        }
        BasicFileAttributes info;
        try {
            info = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
        if (!info.isRegularFile()) return new FileState(UNSUPPORTED, new byte[0]);
        if (info.size() > limit) throw new IOException("工作树超过任务快照的 64 MiB 上限");
        byte[] bytes;
        try (var input = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(limit + 1);
        }
        if (bytes.length > limit) throw new IOException("工作树超过任务快照的 64 MiB 上限");
        return new FileState(new Version(hash(bytes), POSIX && Files.isExecutable(target)), bytes);
    }

    private boolean wasIgnored(String path) {
        if (ignoredBefore.contains(path)) return true;
        for (int i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1)) {
            if (ignoredBefore.contains(path.substring(0, i + 1))) return true;
        }
        return false;
    }

    private static HashSet<String> names(byte[] output) {
        var names = new HashSet<>(Arrays.asList(new String(output, StandardCharsets.UTF_8).split("\u0000")));
        names.remove("");
        return names;
    }

    private void store(FileState state) throws IOException {
        if (state == null) return;
        Path file = blob(state.version());
        if (!Files.exists(file)) {
            Files.createDirectories(file.getParent());
            atomicWrite(file, state.bytes());
        }
    }

    private void materialize(Path root, String name, Version version) throws IOException {
        if (version == null) return;
        Path target = safePath(root, name);
        byte[] bytes = Files.readAllBytes(blob(version));
        if (!hash(bytes).equals(version.hash())) throw new IOException("任务文件快照已损坏 · " + name);
        Files.createDirectories(target.getParent());
        Files.write(target, bytes);
        if (version.executable() && POSIX && !target.toFile().setExecutable(true, false)) {
            throw new IOException("无法恢复补丁中的可执行权限 · " + name);
        }
    }

    private Path blob(Version version) throws IOException {
        if (!version.hash().matches("[0-9a-f]{64}")) throw new IOException("任务文件快照无效");
        return storage.resolve("files").resolve(version.hash());
    }

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path safePath(Path root, String name) throws IOException {
        Path relative = Path.of(name);
        if (name.isEmpty() || relative.getRoot() != null || !relative.equals(relative.normalize())) {
            throw new IOException("任务文件路径无效 · " + name);
        }
        for (Path part : relative) {
            if (part.toString().equalsIgnoreCase(".git") || part.toString().equals("..")) {
                throw new IOException("任务文件路径无效 · " + name);
            }
        }
        return root.resolve(relative);
    }

    private Path worktree() throws IOException {
        return Path.of(new String(checkedGit(directory, "rev-parse", "--show-toplevel"), StandardCharsets.UTF_8)
            .stripTrailing()).toRealPath();
    }

    private static void verifyWorktree(Journal journal, Path root, String head) throws IOException {
        if (journal.worktree() != null && !Path.of(journal.worktree()).equals(root)) {
            throw new IOException("当前 Git 工作树与任务记录不一致");
        }
        if (journal.head() != null && !journal.head().equals(head)) {
            throw new IOException("当前 Git 分支或提交与任务记录不一致");
        }
    }

    private static String gitHead(Path root) throws IOException {
        GitResult ref = git(root, "symbolic-ref", "--quiet", "HEAD");
        GitResult commit = git(root, "rev-parse", "--quiet", "--verify", "HEAD");
        if (ref.exit() > 1 || commit.exit() > 1 || (ref.exit() == 1 && commit.exit() == 1)) {
            throw new IOException("无法识别当前 Git 分支和提交");
        }
        return new String(ref.output(), StandardCharsets.UTF_8).strip() + ":"
            + new String(commit.output(), StandardCharsets.UTF_8).strip();
    }

    private Journal load() throws IOException {
        Path file = storage.resolve("changes.json");
        return Files.exists(file) ? JSON.readValue(file.toFile(), Journal.class) : new Journal(null, null, Map.of(), null);
    }

    private void save(Journal journal) throws IOException {
        Files.createDirectories(storage);
        atomicWrite(storage.resolve("changes.json"), JSON.writeValueAsBytes(journal));
    }

    private static void atomicWrite(Path file, byte[] bytes) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), ".write-", ".tmp");
        try {
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static byte[] checkedGit(Path cwd, String... args) throws IOException {
        GitResult result = git(cwd, args);
        if (result.exit() != 0) throw new IOException("Git " + args[0] + " 执行失败（退出码 " + result.exit() + "）");
        return result.output();
    }

    private static GitResult git(Path cwd, String... args) throws IOException {
        var command = new ArrayList<>(List.of("git", "-c", "core.autocrlf=false"));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).directory(cwd.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        for (String key : List.of("GIT_DIR", "GIT_COMMON_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_EXTERNAL_DIFF")) {
            builder.environment().remove(key);
        }
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process process = builder.start();
        process.getOutputStream().close();
        var output = new FutureTask<>(() -> {
            try (var input = process.getInputStream()) { return input.readAllBytes(); }
        });
        Thread.startVirtualThread(output);
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS)) throw new IOException("Git " + args[0] + " 执行超时");
            return new GitResult(process.exitValue(), output.get());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Git 操作已中断", e);
        } catch (ExecutionException e) {
            throw new IOException("读取 Git 输出失败", e.getCause());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
