package com.lavendercode.chat.terminal;

import java.util.Locale;
import java.util.regex.Pattern;

import static com.lavendercode.chat.terminal.TaskEvidence.Outcome;

/** Positive, runner-specific evidence from this invocation. A bare successful exit is insufficient. */
record TestSummary(Outcome outcome, int executed) {
    static final TestSummary UNKNOWN = new TestSummary(Outcome.NO_EVIDENCE, 0);
    static final TestSummary EMPTY = new TestSummary(Outcome.NO_TESTS, 0);
    static final TestSummary FAILED = new TestSummary(Outcome.FAILED, 0);
    private static final Pattern MAVEN = Pattern.compile(
        "Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+)");
    private static final Pattern PYTEST = Pattern.compile("(?m)^[= \\t]*(?:\\d+ \\w+, )*(\\d+) passed\\b");
    private static final Pattern CARGO = Pattern.compile("(?m)^test result: ok\\. (\\d+) passed\\b");
    private static final Pattern JS_TESTS = Pattern.compile(
        "(?im)^\\h*Tests:?\\h+(?:(?:\\d+ (?:skipped|todo|pending)),?\\h+)*(\\d+) passed\\b");
    private static final Pattern RAN = Pattern.compile("(?m)^Ran (\\d+) tests? in ");
    private static final Pattern SKIPPED = Pattern.compile("skipped=(\\d+)");
    private static final Pattern DOTNET = Pattern.compile("(?i)\\bPassed:\\s*(\\d+)");
    private static final Pattern CTEST = Pattern.compile("100% tests passed, 0 tests failed out of (\\d+)");
    private static final Pattern UNITTEST_OK = Pattern.compile("(?m)^OK(?: \\([^\\r\\n]*\\))?\\h*$");
    private static final Pattern CONFLICT = Pattern.compile(
        "(?im)^(?:--- FAIL:|FAIL(?:\\h|$)|FAILED(?:!|\\h*\\(|$)|(?:\\[INFO\\]\\h*)?BUILD FAILURE\\b)"
        + "|\\bFailed:\\h*[1-9]\\d*\\b|\\b[1-9]\\d* tests? failed\\b");
    private static final Pattern GO = Pattern.compile("(?m)^--- PASS: ");
    private static final Pattern FAILURES = Pattern.compile("(?i)\\b[1-9]\\d* (?:failed|errors?)\\b");
    private static final Pattern NO_TESTS = Pattern.compile(
        "(?i)\\b(?:no tests? (?:to run|found|collected|files)|0 tests? (?:ran|collected)|no-source)\\b");

    static TestSummary passed(int count) {
        if (count < 0) return UNKNOWN;
        return count == 0 ? EMPTY : new TestSummary(Outcome.PASSED, count);
    }

    static String executable(String command) {
        String path = command.strip().split("\\s+", 2)[0].replace('\\', '/');
        return path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT)
            .replaceFirst("\\.(cmd|bat|exe)$", "");
    }

    static TestSummary parse(String command, String output) {
        if (output == null || output.isBlank()) return UNKNOWN;
        // Some wrappers return exit 0 even after reporting failures. A passing sub-suite cannot override them.
        if (CONFLICT.matcher(output).find()) return FAILED;
        try {
            return switch (executable(command)) {
                case "mvn", "mvnw" -> maven(output);
                case "gradle", "gradlew" -> NO_TESTS.matcher(output).find() ? EMPTY : UNKNOWN;
                case "cargo" -> passedLines(CARGO, output);
                case "pytest" -> passedLines(PYTEST, output);
                case "npm", "pnpm", "yarn" -> passedLines(JS_TESTS, output);
                case "python", "python3", "py" -> command.contains("unittest")
                    ? unittest(output) : passedLines(PYTEST, output);
                case "go" -> {
                    if (output.contains("(cached)")) yield UNKNOWN;
                    int count = Math.toIntExact(GO.matcher(output).results().count());
                    yield count == 0 && !NO_TESTS.matcher(output).find() ? UNKNOWN : passed(count);
                }
                case "dotnet" -> count(DOTNET, output);
                case "ctest" -> output.contains("The following tests did not run") ? UNKNOWN : count(CTEST, output);
                default -> UNKNOWN;
            };
        } catch (NumberFormatException | ArithmeticException invalidCount) {
            return UNKNOWN;
        }
    }

    private static TestSummary count(Pattern summary, String output) {
        var match = summary.matcher(output);
        return match.find() ? passed(Integer.parseInt(match.group(1))) : UNKNOWN;
    }

    private static TestSummary maven(String text) {
        var m = MAVEN.matcher(text);
        TestSummary result = NO_TESTS.matcher(text).find() ? EMPTY : UNKNOWN;
        while (m.find()) {
            int total = Integer.parseInt(m.group(1));
            int skipped = Integer.parseInt(m.group(4));
            if (!"0".equals(m.group(2)) || !"0".equals(m.group(3))) return FAILED;
            if (total < skipped) return UNKNOWN;
            // Surefire prints per-suite counts and then a total. Never add both.
            result = passed(total - skipped);
        }
        return result;
    }

    private static TestSummary passedLines(Pattern pattern, String text) {
        if (FAILURES.matcher(text).find()) return FAILED;
        var match = pattern.matcher(text);
        int count = 0;
        boolean found = NO_TESTS.matcher(text).find();
        while (match.find()) {
            found = true;
            count = Math.addExact(count, Integer.parseInt(match.group(1)));
        }
        return found ? passed(count) : UNKNOWN;
    }

    private static TestSummary unittest(String text) {
        var ran = RAN.matcher(text);
        if (!ran.find()) return UNKNOWN;
        int total = Integer.parseInt(ran.group(1));
        if (total == 0) return EMPTY;
        if (!UNITTEST_OK.matcher(text).find(ran.end())) return UNKNOWN;
        var skipped = SKIPPED.matcher(text);
        return passed(total - (skipped.find() ? Integer.parseInt(skipped.group(1)) : 0));
    }
}
