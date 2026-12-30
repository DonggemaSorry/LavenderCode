package com.lavendercode.chat.terminal;

import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.VerificationCommand;
import com.lavendercode.core.tool.ToolContext;
import com.lavendercode.core.tool.ToolResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.InvalidPathException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class TaskEvidence {
    record Check(String command, String directory, Outcome outcome, boolean inWorkspace, int executed,
                 String inputId, String reportId) {}

    enum Outcome {
        PASSED("退出成功"), FAILED("退出失败或测试失败"), UNCONFIRMED("执行结果未确认"),
        NO_TESTS("退出成功，未确认测试通过，执行 0 项或全部跳过"),
        NO_EVIDENCE("退出成功，未确认测试实际执行"),
        UNRELATED("退出成功，未确认测试覆盖改动所在模块"),
        CHANGED("退出成功，验证期间输入文件发生变更");

        final String label;

        Outcome(String label) { this.label = label; }
    }

    record Snapshot(List<String> files, List<Check> checks, int checksBeforeLastEdit) {}

    enum Acceptance { NOT_REQUIRED, REQUIRED, FAILED, VERIFIED }

    Acceptance acceptance(String requiredCommand) {
        if (files.isEmpty() && checks.isEmpty()) return Acceptance.NOT_REQUIRED;
        if (requiredCommand == null && documentsReviewed()) return Acceptance.VERIFIED;
        for (int i = checks.size() - 1; i >= checksBeforeLastEdit; i--) {
            Check check = checks.get(i);
            if (!check.inWorkspace()) continue;
            if (check.outcome() == Outcome.FAILED) return Acceptance.FAILED;
            if (check.outcome() != Outcome.PASSED) return Acceptance.REQUIRED;
            if (requiredCommand == null || (requiredCommand.equals(check.command()) && ".".equals(check.directory()))) {
                return Acceptance.VERIFIED;
            }
        }
        return Acceptance.REQUIRED;
    }

    private final ToolContext paths;
    private final Set<String> files = new LinkedHashSet<>();
    private final List<Check> checks = new ArrayList<>();
    private int checksBeforeLastEdit;
    private boolean editedThisBatch;
    private TaskInputs lastInputs;
    private final Map<String, TaskChanges.Version> reviewed = new HashMap<>();

    TaskEvidence(Path directory) {
        paths = ToolContext.empty().withCwd(directory);
    }

    TaskEvidence(Path directory, Snapshot snapshot) {
        this(directory);
        files.addAll(snapshot.files());
        checks.addAll(snapshot.checks());
        checksBeforeLastEdit = snapshot.checksBeforeLastEdit();
        if (checksBeforeLastEdit < 0 || checksBeforeLastEdit > checks.size()) {
            throw new IllegalArgumentException("任务验证位置超出范围");
        }
    }

    void markPriorChecks() {
        checksBeforeLastEdit = checks.size();
        reviewed.clear();
    }

    // An explicit verification policy always takes precedence over a Markdown read-back.
    private void recordReadBack(ToolCall call, ToolResult result) {
        if (!"read_file".equals(call.name()) || !result.success() || result.truncationInfo() != null
                || call.parameters() == null || !(call.parameters().get("path") instanceof String path)
                || !(call.parameters().getOrDefault("offset", 1) instanceof Number offset) || offset.intValue() != 1
                || !path.toLowerCase(Locale.ROOT).endsWith(".md")) return;
        try {
            Path root = paths.resolvePath("");
            Path target = paths.resolvePath(path);
            String key = displayPath(target);
            if (!target.startsWith(root) || !files.contains(key)) return;
            var version = TaskChanges.readVersion(root, key, TaskChanges.SNAPSHOT_LIMIT);
            if (version != null && !version.hash().isEmpty()) reviewed.put(key, version);
        } catch (IOException | InvalidPathException | SecurityException unavailable) {
            // A partial or unverifiable read cannot establish the reviewed version.
        }
    }

    private boolean documentsReviewed() {
        if (files.isEmpty() || !checks.isEmpty() || !reviewed.keySet().containsAll(files)) return false;
        try {
            for (String key : files) {
                var current = TaskChanges.readVersion(paths.resolvePath(""), key, TaskChanges.SNAPSHOT_LIMIT);
                if (!reviewed.get(key).equals(current)) return false;
            }
            return true;
        } catch (IOException | SecurityException unavailable) {
            return false;
        }
    }

    // Only compare whole-workspace observations. A direct write snapshots just its own file.
    void observeInputs(TaskInputs current) {
        if (lastInputs != null && !lastInputs.equals(current)) {
            files.addAll(lastInputs.differences(current));
            markPriorChecks();
        }
        lastInputs = current;
    }

    void inputsUnavailable() {
        files.add(".");
        markPriorChecks();
        lastInputs = null;
    }

    void recordBatch(List<ToolCall> calls, List<ToolResult> results) {
        recordBatch(calls, results, Map.of());
    }

    List<ToolResult> recordBatch(List<ToolCall> calls, List<ToolResult> results,
                                 Map<ToolCall, ToolObservation.Result> observed) {
        var feedback = new ArrayList<>(results);
        editedThisBatch = false;
        for (int i = 0; i < calls.size(); i++) {
            ToolCall call = calls.get(i);
            ToolResult result = results.get(i);
            var observation = observed.get(call);
            recordReadBack(call, result);
            String command = verificationCommand(call);
            if (result.requiresReview(call)) markPriorChecks();
            if (observation != null && observation.after() != null && !TaskProgress.isDirectFileWrite(call)) {
                observeInputs(observation.after());
            }

            if (observation != null && !observation.changes().isEmpty()) {
                files.addAll(observation.changes());
                markPriorChecks();
                editedThisBatch = command == null;
            } else if (result.success() && command == null && (observation == null || observation.after() == null)) {
                // Legacy tool records and incomplete snapshots cannot establish that inputs stayed unchanged.
                if (("write_file".equals(call.name()) || "edit_file".equals(call.name()))
                        && call.parameters().get("path") instanceof String path) {
                    files.add(displayPath(paths.resolvePath(path)));
                    markPriorChecks();
                    editedThisBatch = true;
                } else if (observation != null || "Agent".equals(call.name()) || "execute_command".equals(call.name())) {
                    inputsUnavailable();
                }
            }

            if (command != null) {
                editedThisBatch = false; // A check, even an inconclusive one, must not trigger another automatically.
                var check = recordCommand(call, result, command, observation);
                if (result.success() && check.outcome() != Outcome.PASSED) {
                    String detail = "\n[验收] " + check.outcome().label + "，请检查测试范围和报告。";
                    feedback.set(i, ToolResult.success(result.summary(),
                        Objects.toString(result.content(), "") + detail, result.truncationInfo()));
                }
            }
        }
        return List.copyOf(feedback);
    }

    static String verificationCommand(ToolCall call) {
        return "execute_command".equals(call.name()) && call.parameters() != null
            && call.parameters().get("command") instanceof String command && isVerification(command)
            ? command.strip() : null;
    }

    private Check recordCommand(ToolCall call, ToolResult result, String command, ToolObservation.Result observation) {
        String directory = call.parameters().get("working_dir") instanceof String dir ? dir : "";
        Path workspace = paths.resolvePath("");
        Path resolved = null;
        boolean inWorkspace = false;
        try {
            resolved = paths.resolvePath(directory);
            directory = displayPath(resolved);
            inWorkspace = resolved.startsWith(workspace) && resolved.toRealPath().startsWith(workspace.toRealPath());
        } catch (InvalidPathException | IOException | SecurityException e) {
            if (resolved == null) directory = "无效目录";
        }
        var summary = result.success() ? evaluate(command, result.content(), inWorkspace ? resolved : null, observation)
            : "COMMAND_FAILED".equals(result.errorCategory()) ? TestSummary.FAILED
            : new TestSummary(Outcome.UNCONFIRMED, 0);
        String inputId = observation == null || observation.after() == null ? null : observation.after().id();
        String reportId = observation != null && observation.tests() != null ? observation.tests().reportId()
            : result.content() == null ? null : TaskChanges.hash(result.content().getBytes(StandardCharsets.UTF_8));
        var check = new Check(command, directory, summary.outcome(), inWorkspace, summary.executed(), inputId, reportId);
        checks.add(check);
        return check;
    }

    private TestSummary evaluate(String command, String output, Path directory, ToolObservation.Result observation) {
        if (directory == null) return TestSummary.UNKNOWN;
        if (observation != null) {
            if (observation.after() == null) return TestSummary.UNKNOWN;
            if (!observation.changes().isEmpty()) return new TestSummary(Outcome.CHANGED, 0);
        }
        var run = observation == null ? null : observation.tests();
        var summary = run == null ? TestSummary.parse(command, output) : run.summary();
        if (summary.outcome() != Outcome.PASSED) return summary;
        for (String file : files) {
            if (file.equals(".")) continue;
            Path path = paths.resolvePath(file);
            if (!path.startsWith(directory) || (run != null && !run.covers(path))) {
                return new TestSummary(Outcome.UNRELATED, 0);
            }
        }
        return summary;
    }

    boolean editedThisBatch() { return editedThisBatch; }
    TaskInputs lastInputs() { return lastInputs; }

    private String displayPath(Path path) {
        Path root = paths.resolvePath("");
        if (path.equals(root)) {
            return ".";
        }
        return (path.startsWith(root) ? root.relativize(path) : path).toString().replace('\\', '/');
    }

    static boolean isVerification(String command) {
        return VerificationCommand.isVerification(command);
    }

    Snapshot snapshot() {
        return new Snapshot(List.copyOf(files), List.copyOf(checks), checksBeforeLastEdit);
    }

    String report() {
        if (files.isEmpty() && checks.isEmpty()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        lines.add("[任务证据]");
        if (!files.isEmpty()) {
            lines.add("工作区变更 · " + String.join("、", files));
        }
        for (int i = 0; i < checks.size(); i++) {
            Check check = checks.get(i);
            String stale = i < checksBeforeLastEdit ? " · 早于后续修改或任务恢复" : "";
            String location = check.inWorkspace() ? "" : " · 工作区外或目录无效";
            lines.add("验证命令 · " + check.command() + " · " + check.outcome().label
                + (check.executed() > 0 ? " · 执行 " + check.executed() + " 项" : "")
                + " · 目录 " + check.directory() + stale + location);
        }
        if (documentsReviewed()) {
            lines.add("文档已完整回读 · 未执行代码测试");
        } else if (!files.isEmpty()) {
            var current = checks.subList(checksBeforeLastEdit, checks.size()).stream().filter(Check::inWorkspace).toList();
            if (current.stream().noneMatch(check -> check.outcome() != Outcome.UNCONFIRMED)) {
                lines.add("待确认 · 最近一次文件修改后尚未验证");
            } else if (current.getLast().outcome() != Outcome.PASSED) {
                lines.add("待确认 · 最近一次验证未成功");
            }
        }
        return String.join("\n", lines);
    }
}
