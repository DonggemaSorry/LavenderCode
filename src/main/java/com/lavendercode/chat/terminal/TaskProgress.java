package com.lavendercode.chat.terminal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolContext;
import com.lavendercode.core.tool.ToolRegistry;
import com.lavendercode.core.tool.ToolResult;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

final class TaskProgress {
    private static final String CHECKPOINT_FILENAME = "task-progress.json";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> NO_SIDE_EFFECT_FAILURES = Set.of(
        "CANCELLED", "HOOK_BLOCKED", "TOOL_NOT_FOUND", "PERMISSION_DENIED", "SKIPPED_AFTER_UNCERTAIN",
        "COMMAND_DISABLED", "INVALID_PARAMETER", "FILE_NOT_FOUND", "FILE_NOT_READABLE", "NO_MATCH", "MULTIPLE_MATCHES");

    record Checkpoint(String request, String directory, boolean finished, int completedBatches,
                      List<String> completed, List<String> pending, List<String> uncertain, List<String> inspected,
                      TaskEvidence.Snapshot evidence, String changesId, String changesFailure) {}

    private final Path checkpointFile;
    private final String request;
    private final Path directory;
    private final TaskEvidence evidence;
    private final String changesId;
    private final TaskChanges changes;
    private final List<String> completed = new ArrayList<>();
    private final Set<String> uncertain = new LinkedHashSet<>();
    private final Set<String> inspected = new LinkedHashSet<>();
    private List<String> pending = List.of();
    private int completedBatches;
    private boolean finished;
    private String changesFailure;

    TaskProgress(Path sessionDirectory, String request, Path directory) {
        this.checkpointFile = sessionDirectory == null ? null : sessionDirectory.resolve(CHECKPOINT_FILENAME);
        this.request = request;
        this.directory = directory;
        this.evidence = new TaskEvidence(directory);
        this.changesId = sessionDirectory == null ? null : UUID.randomUUID().toString();
        this.changes = changes(sessionDirectory, directory, changesId);
    }

    private TaskProgress(Path file, Checkpoint checkpoint) {
        checkpointFile = file;
        request = checkpoint.request();
        directory = Path.of(checkpoint.directory()).normalize();
        if (request == null || !directory.isAbsolute() || checkpoint.completedBatches() < 0) {
            throw new IllegalArgumentException("无效的任务检查点");
        }
        evidence = new TaskEvidence(directory, checkpoint.evidence());
        changesId = checkpoint.changesId();
        changes = changes(file.getParent(), directory, changesId);
        changesFailure = checkpoint.changesFailure();
        finished = checkpoint.finished();
        completedBatches = checkpoint.completedBatches();
        completed.addAll(List.copyOf(checkpoint.completed()));
        pending = List.copyOf(checkpoint.pending());
        uncertain.addAll(List.copyOf(checkpoint.uncertain()));
        if (checkpoint.inspected() != null) {
            inspected.addAll(List.copyOf(checkpoint.inspected()));
        }
    }

    static TaskProgress load(Path sessionDirectory) throws IOException {
        Path file = sessionDirectory.resolve(CHECKPOINT_FILENAME);
        if (!Files.exists(file)) {
            return null;
        }
        try {
            return new TaskProgress(file, MAPPER.readValue(file.toFile(), Checkpoint.class));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IOException("无效的任务检查点", e);
        }
    }

    void begin(boolean continuing) {
        if (continuing) {
            if (!unconfirmedOperations().isEmpty()) {
                disableChangeTracking("任务恢复前有结果待核查的操作");
            }
            inspected.addAll(unconfirmedOperations());
            pending = List.of();
            uncertain.clear();
            evidence.markPriorChecks();
        }
        save();
    }

    void beforeBatch(List<ToolCall> calls) {
        pending = calls.stream().filter(TaskProgress::mayChangeState).map(TaskProgress::describe).toList();
        if (!pending.isEmpty()) {
            save();
        }
    }

    boolean beforeTool(ToolCall call) {
        if (changes == null || changesFailure != null || !mayChangeState(call)) return false;
        try {
            if (isDirectFileWrite(call)) {
                var path = ToolContext.empty().withCwd(directory).resolvePath((String) call.parameters().get("path"));
                changes.beforeBatch(List.of(path));
            } else {
                changes.beforeBatch();
            }
            return true;
        } catch (IOException | InvalidPathException e) {
            disableChangeTracking(e.getMessage());
            return false;
        }
    }

    void afterTool(ToolResult result) {
        if (result != null && !result.success() && result.errorCategory() != null
                && NO_SIDE_EFFECT_FAILURES.contains(result.errorCategory())) {
            changes.discardSnapshot();
            return;
        }
        try {
            changes.afterBatch();
        } catch (IOException e) {
            disableChangeTracking(e.getMessage());
        }
    }

    void afterBatch(List<ToolCall> calls, List<ToolResult> results) {
        evidence.recordBatch(calls, results);
        for (int i = 0; i < calls.size(); i++) {
            ToolCall call = calls.get(i);
            ToolResult result = results.get(i);
            String step = describe(call);
            if (result.success()) {
                completed.add(step + " · 成功");
            } else if (hasUncertainSideEffect(call, result)) {
                uncertain.add(step);
            }
        }
        pending = List.of();
        completedBatches++;
        save();
    }

    boolean hasUncertainSideEffect(ToolCall call, ToolResult result) {
        if (result.success() || !pending.contains(describe(call))) {
            return false;
        }
        String category = result.errorCategory();
        if (category != null && NO_SIDE_EFFECT_FAILURES.contains(category)) {
            return false;
        }
        return !("COMMAND_FAILED".equals(category) && "execute_command".equals(call.name())
            && call.parameters().get("command") instanceof String command && TaskEvidence.isVerification(command));
    }

    TaskEvidence.Acceptance acceptance(String requiredCommand) {
        return evidence.acceptance(requiredCommand);
    }

    void complete() {
        var state = acceptance(null);
        if (state == TaskEvidence.Acceptance.FAILED || state == TaskEvidence.Acceptance.REQUIRED
                || !unconfirmedOperations().isEmpty()) return;
        closeCheckpoint();
    }

    private void closeCheckpoint() {
        finished = true;
        try {
            save();
        } catch (UncheckedIOException e) {
            finished = false;
            throw e;
        }
    }

    boolean finished() { return finished; }
    Path directory() { return directory; }
    String request() { return request; }
    TaskChanges changes() { return changes; }

    String changeProblem() throws IOException {
        return changesFailure != null ? changesFailure : changes.problem();
    }

    void markUndone() {
        evidence.markPriorChecks();
        closeCheckpoint();
    }

    private static TaskChanges changes(Path sessionDirectory, Path directory, String id) {
        if (id == null) return null;
        if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("无效的任务变更编号");
        return new TaskChanges(sessionDirectory.resolve("task-changes").resolve(id), directory);
    }

    private void disableChangeTracking(String reason) {
        if (changes == null || changesFailure != null) return;
        changesFailure = reason == null ? "变更记录失败" : reason;
        try {
            changes.markIncomplete(changesFailure);
        } catch (IOException e) {
            changesFailure += " · 无法写入变更记录";
        }
    }

    List<String> unconfirmedOperations() {
        var unresolved = new LinkedHashSet<>(uncertain);
        unresolved.addAll(pending);
        return List.copyOf(unresolved);
    }

    String report() {
        String verification = evidence.report();
        List<String> unresolved = unconfirmedOperations();
        if (unresolved.isEmpty()) {
            return verification;
        }
        String notice = "结果待核查 · " + String.join("、", unresolved);
        return verification.isEmpty() ? notice : verification + "\n" + notice;
    }

    String resumeNotice() {
        String next = unconfirmedOperations().isEmpty() ? "输入 /continue 继续"
            : "先核查结果待确认的操作，再输入 /continue --checked 继续";
        String report = report();
        return "[有未完成的任务] " + request.lines().findFirst().orElse("")
            + "\n已记录 " + completedBatches + " 批工具结果。" + next + "。"
            + (report.isEmpty() ? "" : "\n" + report);
    }

    String continuationPrompt() {
        List<String> recent = completed.subList(Math.max(0, completed.size() - 12), completed.size());
        return "继续上一次被中断的任务。先核对当前文件和工作目录，再执行剩余步骤。"
            + "已有成功记录的步骤应根据当前状态判断，无需直接重跑。结果待核查的操作须先确认实际影响。"
            + "恢复前的验证数据属于此前的工作状态，请按需重新验证。\n原任务\n" + request
            + "\n最近成功步骤\n" + String.join("\n", recent)
            + (inspected.isEmpty() ? "" : "\n用户已核查的操作\n" + String.join("\n", inspected))
            + "\n" + report();
    }

    private static boolean mayChangeState(ToolCall call) {
        var tool = ToolRegistry.get(call.name());
        return call.parseError() == null && tool != null && !tool.isReadOnly();
    }

    private static boolean isDirectFileWrite(ToolCall call) {
        return (call.name().equals("edit_file") || call.name().equals("write_file"))
            && call.parameters() != null && call.parameters().get("path") instanceof String path && !path.isBlank();
    }

    private static String describe(ToolCall call) {
        if (call.parameters() == null) {
            return call.name();
        }
        String key = "execute_command".equals(call.name()) ? "command" : "path";
        Object detail = call.parameters().get(key);
        String description = detail instanceof String value ? call.name() + " " + value : call.name();
        if ("execute_command".equals(call.name()) && call.parameters().get("working_dir") instanceof String dir) {
            description += " · 目录 " + dir;
        }
        return description;
    }

    private void save() {
        if (checkpointFile == null) {
            return;
        }
        var checkpoint = new Checkpoint(request, directory.toString(), finished, completedBatches,
            List.copyOf(completed), pending, List.copyOf(uncertain), List.copyOf(inspected), evidence.snapshot(),
            changesId, changesFailure);
        try {
            Path temp = Files.createTempFile(checkpointFile.getParent(), ".task-progress-", ".tmp");
            try {
                MAPPER.writeValue(temp.toFile(), checkpoint);
                try {
                    Files.move(temp, checkpointFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, checkpointFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("任务检查点写入失败", e);
        }
    }
}
