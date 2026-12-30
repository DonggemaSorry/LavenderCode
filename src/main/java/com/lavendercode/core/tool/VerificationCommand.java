package com.lavendercode.core.tool;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Identical classification for task evidence and the execution barrier used by child agents. */
public final class VerificationCommand {
    private VerificationCommand() {}

    private static final Pattern SHELL_SYNTAX = Pattern.compile("[;&|<>`$%\r\n]");
    private static final Set<String> MAVEN_OPTIONS_WITH_VALUES = Set.of(
        "-f", "--file", "-s", "--settings", "-pl", "--projects", "-P", "--activate-profiles");
    private static final Set<String> NO_TEST_OPTIONS = Set.of(
        "-h", "--help", "--version", "--dry-run", "--dryrun", "--collect-only", "--collectonly",
        "--co", "--fixtures", "--fixtures-per-test", "--markers", "--no-run", "--list",
        "--list-tests", "--show-only", "--if-present", "--skip", "-Dtest=none");

    public static boolean isVerification(String command) {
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
}
