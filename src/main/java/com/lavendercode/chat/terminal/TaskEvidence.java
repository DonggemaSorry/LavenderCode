package com.lavendercode.chat.terminal;

import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolContext;
import com.lavendercode.core.tool.ToolResult;

import java.nio.file.Path;
import java.nio.file.InvalidPathException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

final class TaskEvidence {
    private static final Pattern SHELL_SYNTAX = Pattern.compile("[;&|<>`$%\r\n]");
    private static final Set<String> MAVEN_OPTIONS_WITH_VALUES = Set.of(
        "-f", "--file", "-s", "--settings", "-pl", "--projects", "-P", "--activate-profiles");
    private static final Set<String> NO_TEST_OPTIONS = Set.of(
        "-h", "--help", "--version", "--dry-run", "--dryrun", "--collect-only", "--collectonly",
        "--co", "--fixtures", "--fixtures-per-test", "--markers", "--no-run", "--list",
        "--list-tests", "--show-only", "--if-present", "--skip", "-Dtest=none");

    record Check(String command, String directory, Outcome outcome, boolean inWorkspace) {}

    enum Outcome {
        PASSED("退出成功"), FAILED("退出失败"), UNCONFIRMED("执行结果未确认");

        final String label;

        Outcome(String label) { this.label = label; }
    }

    record Snapshot(List<String> files, List<Check> checks, int checksBeforeLastEdit) {}

    enum Acceptance { NOT_REQUIRED, REQUIRED, FAILED, VERIFIED }

    Acceptance acceptance(String requiredCommand) {
        if (files.isEmpty() && checks.isEmpty()) return Acceptance.NOT_REQUIRED;
        for (int i = checks.size() - 1; i >= checksBeforeLastEdit; i--) {
            Check check = checks.get(i);
            if (!check.inWorkspace()) continue;
            if (check.outcome() == Outcome.FAILED) return Acceptance.FAILED;
            if (check.outcome() == Outcome.UNCONFIRMED) return Acceptance.REQUIRED;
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
    }

    void recordBatch(List<ToolCall> calls, List<ToolResult> results) {
        for (int i = 0; i < calls.size(); i++) {
            ToolCall call = calls.get(i);
            ToolResult result = results.get(i);
            if (result.requiresReview(call)) markPriorChecks();
            switch (call.name()) {
                case "write_file", "edit_file" -> {
                    if (result.success() && call.parameters().get("path") instanceof String path) {
                        files.add(displayPath(paths.resolvePath(path)));
                        checksBeforeLastEdit = checks.size();
                    }
                }
                case "execute_command" -> recordCommand(call, result);
                default -> { }
            }
        }
    }

    private void recordCommand(ToolCall call, ToolResult result) {
        if (!(call.parameters().get("command") instanceof String command) || !isVerification(command)) {
            return;
        }
        Outcome outcome = Outcome.UNCONFIRMED;
        if (result.success()) {
            outcome = Outcome.PASSED;
        } else if ("COMMAND_FAILED".equals(result.errorCategory())) {
            outcome = Outcome.FAILED;
        }
        String directory = call.parameters().get("working_dir") instanceof String dir ? dir : "";
        boolean inWorkspace = false;
        try {
            Path resolved = paths.resolvePath(directory);
            inWorkspace = resolved.startsWith(paths.resolvePath(""));
            directory = displayPath(resolved);
        } catch (InvalidPathException e) {
            directory = "无效目录";
        }
        checks.add(new Check(command.strip(), directory, outcome, inWorkspace));
    }

    private String displayPath(Path path) {
        Path root = paths.resolvePath("");
        if (path.equals(root)) {
            return ".";
        }
        return (path.startsWith(root) ? root.relativize(path) : path).toString().replace('\\', '/');
    }

    static boolean isVerification(String command) {
        if (command == null || command.isBlank() || SHELL_SYNTAX.matcher(command).find()) {
            return false;
        }
        String[] words = command.strip().split("\\s+");
        String executable = words[0].replace('\\', '/').toLowerCase(Locale.ROOT);
        String name = executable.substring(executable.lastIndexOf('/') + 1)
            .replaceFirst("\\.(cmd|bat|exe)$", "");
        List<String> args = Arrays.asList(words).subList(1, words.length);
        if (args.stream().anyMatch(NO_TEST_OPTIONS::contains)) return false;
        String action = args.isEmpty() ? "" : args.getFirst();
        return switch (name) {
            case "mvn", "mvnw" -> hasMavenTestGoal(args);
            case "gradle", "gradlew" -> (action.equals("test") || action.equals("check"))
                && args.stream().noneMatch(a -> a.equals("-m") || a.equals("-x") || a.startsWith("--exclude-task"));
            case "npm", "pnpm", "yarn" -> action.equals("test")
                || (args.size() >= 2 && action.equals("run") && args.get(1).equals("test"));
            case "go" -> action.equals("test") && args.stream().noneMatch(a ->
                a.equals("-c") || a.equals("-n") || a.equals("-list") || a.startsWith("-list="));
            case "cargo", "dotnet" -> action.equals("test");
            case "python", "python3", "py" -> args.size() >= 2 && action.equals("-m")
                && (args.get(1).equals("pytest") || args.get(1).equals("unittest"));
            case "pytest" -> true;
            case "ctest" -> args.stream().noneMatch(a -> a.equals("-N") || a.startsWith("--show-only="));
            default -> false;
        };
    }

    private static boolean hasMavenTestGoal(List<String> args) {
        boolean goal = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.matches("(?i)-D(skipTests|maven\\.test\\.skip|maven\\.test\\.failure\\.ignore)(?![=]false$).*")
                    || arg.equals("-v") || arg.equals("--fail-never") || arg.equals("-fn")) {
                return false;
            }
            if (MAVEN_OPTIONS_WITH_VALUES.contains(arg)) {
                i++;
            } else if (arg.equals("test") || arg.equals("verify")) {
                goal = true;
            }
        }
        return goal;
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
            lines.add("文件工具确认写入 · " + String.join("、", files));
        }
        for (int i = 0; i < checks.size(); i++) {
            Check check = checks.get(i);
            String stale = i < checksBeforeLastEdit ? " · 早于后续修改或任务恢复" : "";
            String location = check.inWorkspace() ? "" : " · 工作区外或目录无效";
            lines.add("验证命令 · " + check.command() + " · " + check.outcome().label
                + " · 目录 " + check.directory() + stale + location);
        }
        if (!files.isEmpty()) {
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
