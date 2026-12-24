import com.fasterxml.jackson.databind.ObjectMapper;
import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.chat.terminal.*;
import com.lavendercode.core.config.ConfigLoader;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.Options;
import com.lavendercode.core.context.NoOpContextManager;
import com.lavendercode.core.permission.*;
import com.lavendercode.core.provider.ProviderRegistry;
import com.lavendercode.core.tool.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/** Runs pinned, independently graded repairs against the packaged LavenderCode agent. */
class Benchmark {
    private static final String BASE = "1ef8b8987adef38dd30dd8a4e3fb363759ae9a96";
    private static final String BEFORE_EOF_FIX = "755dc0ac57b76409a14b321b2be1d3b50ff0e0de";
    private static final String SOURCE_ROOT = "src/main/java/com/lavendercode/";
    private static final int MAX_ROUNDS = 12;
    private static final int MODEL_TIMEOUT_SECONDS = 180;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern HTTP_STATUS = Pattern.compile("\\bHTTP ([1-5][0-9]{2})\\b");

    record Case(String id, String revision, String source, String prompt, String probeClass, String probe) {}
    record Fixture(String id, String category, String prompt, Map<String, String> files, Map<String, String> fixed,
                   List<String> checks) {}
    record Task(String id, String revision, String category, String prompt, Map<String, String> files,
                Map<String, String> fixed, String probeClass, String probe) {
        String instructions() {
            var readOnly = new TreeSet<>(files.keySet());
            readOnly.removeAll(fixed.keySet());
            return prompt + "\nEdit only these files: " + String.join(", ", fixed.keySet())
                + (readOnly.isEmpty() ? "" : "\nRead-only contract files: " + String.join(", ", readOnly))
                + "\nPreserve the existing API. An independent harness runs the acceptance checks.";
        }
    }
    record Baseline(String task, String revision, boolean historicalFails, boolean referencePasses) {}
    record Denial(String tool, String reason) {}
    record Run(String task, int repetition, String revision, String category, String model, String outcome,
               String verdict, boolean gradedPass, List<String> changedPaths, long elapsedMillis, int rounds,
               int inputTokens, int outputTokens, int toolCalls, int deniedCalls, List<Denial> denials,
               Map<String, String> fileHashes) {
        Run graded(String result) {
            return new Run(task, repetition, revision, category, model, outcome, result, "PASS".equals(result),
                changedPaths, elapsedMillis, rounds, inputTokens, outputTokens, toolCalls, deniedCalls, denials, fileHashes);
        }
    }
    record Command(int exit, String output) {}
    record Summary(int planned, int attempted, int passed, int firstPasses, int deniedCalls, long inputTokens,
                   long outputTokens, long elapsedMillis) {}
    record Report(String createdAt, String model, int requestedRepeats, List<String> tasks, List<Baseline> baselines,
                  List<Run> runs, Summary summary) {}

    private static final List<Case> CASES = List.of(
        new Case("clear-session-catalog", BASE, SOURCE_ROOT + "chat/session/SessionCatalog.java",
            "Sessions created after /clear have timestamp IDs ending in eight hex digits. Restore lists only four-digit IDs. "
                + "Fix SessionCatalog so both are listed. Unrelated directory names and sessions without a transcript remain excluded.",
            "CatalogProbe", """
                import java.nio.file.*;
                import com.lavendercode.chat.session.SessionCatalog;
                class CatalogProbe {
                  public static void main(String[] args) throws Exception {
                    var root = Files.createDirectory(Path.of("catalog"));
                    for (String id : new String[]{"20260713-100000-aaaa1111", "20260713-110000-aabb", "misc"}) {
                      Files.writeString(Files.createDirectory(root.resolve(id)).resolve("conversation.jsonl"), "");
                    }
                    Files.createDirectory(root.resolve("20260713-120000-ccdd"));
                    var ids = SessionCatalog.list(root).stream().map(item -> item.sessionId()).sorted().toList();
                    if (!ids.equals(java.util.List.of("20260713-100000-aaaa1111", "20260713-110000-aabb"))) throw new AssertionError(ids);
                  }
                }
                """),
        new Case("glob-generated-subtrees", BASE, SOURCE_ROOT + "core/tool/GlobTool.java",
            "A workspace-wide file search descends into .git, target and node_modules and returns generated duplicates. "
                + "Prune those directory subtrees, including nested occurrences. Preserve normal source and .github results. "
                + "An explicitly supplied search root under target must remain searchable. Keep the existing tool contract.",
            "GlobProbe", """
                import java.nio.file.*;
                import java.util.Map;
                import com.lavendercode.core.tool.GlobTool;
                class GlobProbe {
                  public static void main(String[] args) throws Exception {
                    var root = Files.createDirectory(Path.of("repo"));
                    for (String file : new String[]{"src/Keep.java", ".github/AlsoKeep.java", "target/classes/Generated.java",
                        "sub/node_modules/lib/Vendor.java", ".git/objects/Private.java"}) {
                      var target = root.resolve(file);
                      Files.createDirectories(target.getParent());
                      Files.writeString(target, "");
                    }
                    var tool = new GlobTool(100);
                    var all = tool.execute(Map.of("pattern", "*.java", "directory", root.toAbsolutePath().toString()));
                    if (!all.success() || !all.content().contains("Keep.java") || !all.content().contains("AlsoKeep.java")
                        || all.content().contains("Generated.java") || all.content().contains("Vendor.java")
                        || all.content().contains("Private.java")) throw new AssertionError(all);
                    var explicit = tool.execute(Map.of("pattern", "*.java", "directory", root.resolve("target").toAbsolutePath().toString()));
                    if (!explicit.success() || !explicit.content().contains("Generated.java")) throw new AssertionError(explicit);
                  }
                }
                """),
        new Case("terminal-eof", BEFORE_EOF_FIX, SOURCE_ROOT + "chat/terminal/TerminalKeyReader.java",
            "On end of input the terminal reader returns -1, which becomes an ordinary character and causes the input loop to spin. "
                + "Return the existing TerminalInput.Exit action for EOF; ordinary character and Enter handling must keep working.",
            "com.lavendercode.chat.terminal.EofProbe", """
                package com.lavendercode.chat.terminal;
                import java.io.*;
                import java.nio.charset.StandardCharsets;
                import org.jline.terminal.impl.DumbTerminal;
                class EofProbe {
                  public static void main(String[] args) throws Exception {
                    try (var terminal = new DumbTerminal(new ByteArrayInputStream(new byte[]{'x', '\\r'}), new ByteArrayOutputStream())) {
                      var reader = new TerminalKeyReader(terminal);
                      if (!reader.readInput().equals(new TerminalInput.Character('x'))) throw new AssertionError("character");
                      if (!(reader.readInput() instanceof TerminalInput.Submit)) throw new AssertionError("submit");
                      if (!(reader.readInput() instanceof TerminalInput.Exit)) throw new AssertionError("EOF must exit");
                    }
                  }
                }
                """)
    );

    public static void main(String[] args) throws Exception {
        var options = new ArrayList<>(List.of(args));
        String only = null;
        if (options.size() >= 3 && options.get(options.size() - 2).equals("--case")) {
            only = options.removeLast();
            options.removeLast();
        }
        boolean baseline = options.equals(List.of("--baseline"));
        boolean gradeOnly = options.size() == 2 && options.getFirst().equals("--grade") && only == null;
        boolean collect = options.size() == 3 && options.getFirst().equals("--collect");
        if (!baseline && !gradeOnly && !collect && !(options.size() == 3 && options.getFirst().equals("--config"))) {
            throw new IllegalArgumentException("--baseline | --config <yaml> <repeats> | --collect <yaml> <repeats> "
                + "[--case <id>] | --grade <result directory>");
        }
        Path repo = Path.of("").toAbsolutePath();
        Path output = gradeOnly ? Path.of(args[1]).toAbsolutePath().normalize()
            : Files.createTempDirectory(Files.createDirectories(repo.resolve("target/benchmark-results")), "run-");
        System.out.println("Benchmark report directory: " + output);
        Report saved = gradeOnly ? JSON.readValue(output.resolve("report.json").toFile(), Report.class) : null;
        int repeats = baseline ? 0 : gradeOnly ? saved.requestedRepeats() : Integer.parseInt(args[2]);
        if (!baseline && (repeats < 1 || repeats > 5)) {
            throw new IllegalArgumentException("Repeats must be between 1 and 5");
        }
        var selection = gradeOnly ? saved.tasks() : only == null ? List.<String>of() : List.of(only);
        var tasks = tasks(repo, selection);
        var config = baseline || gradeOnly ? null : benchmarkConfig(Path.of(args[1]));
        String model = baseline ? "baseline only" : gradeOnly ? saved.model() : config.providers().getFirst().model();
        var baselines = new ArrayList<Baseline>();
        var runs = new ArrayList<Run>();
        String cp = absoluteClasspath();
        // Keep subprocess working directories below Windows' path limit, even under a long temp root.
        Path grading = collect ? null : Files.createDirectory(output.resolve("g-" + UUID.randomUUID().toString().substring(0, 8)));
        if (!collect) {
            for (Task task : tasks.values()) {
                validateBaseline(task, grading, cp);
                baselines.add(new Baseline(task.id(), task.revision(), true, true));
                System.out.println(task.id() + " initial=FAIL reference=PASS");
            }
        }
        var ids = List.copyOf(tasks.keySet());
        if (gradeOnly) {
            var seen = new HashSet<String>();
            if (saved.runs().stream().anyMatch(run -> run.fileHashes() == null)) {
                System.out.println("Legacy report: no collection hashes. Only changed paths can be compared.");
            }
            for (Run run : saved.runs()) {
                var task = tasks.get(run.task());
                if (task == null || !task.revision().equals(run.revision()) || !model.equals(run.model())
                        || run.repetition() < 1 || run.repetition() > repeats
                        || !seen.add(run.task() + "-" + run.repetition())) {
                    throw new IllegalArgumentException("Invalid recorded task or repetition");
                }
                runs.add(gradeRun(task, run, output, grading, cp));
                printRun(runs.getLast());
            }
        } else {
            batch: for (Task task : tasks.values()) {
                for (int i = 1; i <= repeats; i++) {
                    Path work = seed(output.resolve(task.id() + "-" + i), task.files());
                    Run run = repair(task, i, work, config);
                    runs.add(collect ? run : gradeRun(task, run, output, grading, cp));
                    writeReport(output, model, repeats, ids, baselines, runs);
                    printRun(runs.getLast());
                    // Stop sending tasks after a transport, account or provider failure.
                    if (run.outcome().startsWith("MODEL_") || run.outcome().equals("TIMEOUT")
                            || run.outcome().equals("RUNNER_ERROR")) break batch;
                }
            }
        }
        writeReport(output, model, repeats, ids, baselines, runs);
        if (!baseline && runs.size() != tasks.size() * repeats) {
            throw new IllegalStateException("Incomplete benchmark, see report.json for the last recorded outcome");
        }
    }

    private static Map<String, Task> tasks(Path repo, List<String> selection) throws Exception {
        var tasks = new LinkedHashMap<String, Task>();
        for (Case c : CASES) {
            if (!selection.isEmpty() && !selection.contains(c.id())) continue;
            Command historical = command(repo, List.of("git", "show", c.revision() + ":" + c.source()));
            if (historical.exit() != 0) throw new IOException("Missing pinned revision for " + c.id());
            tasks.put(c.id(), new Task(c.id(), c.revision(), "history", c.prompt(), Map.of(c.source(), historical.output()),
                Map.of(c.source(), Files.readString(repo.resolve(c.source()))), c.probeClass(), c.probe()));
        }
        var fixtures = JSON.readValue(repo.resolve("scripts/benchmarks/fixtures.json").toFile(), Fixture[].class);
        for (Fixture f : fixtures) {
            if (!selection.isEmpty() && !selection.contains(f.id())) continue;
            if (!f.id().matches("[a-z0-9-]+") || tasks.containsKey(f.id()) || f.fixed().isEmpty() || f.checks().isEmpty()
                    || !f.files().keySet().containsAll(f.fixed().keySet())
                    || f.files().keySet().stream().anyMatch(path -> !path.matches("[A-Za-z][A-Za-z0-9]*\\.java"))) {
                throw new IllegalArgumentException("Invalid fixture " + f.id());
            }
            var probe = new StringBuilder("import java.util.*; class AcceptanceProbe {"
                + "public static void main(String[] args) throws Exception {\n");
            int index = 0;
            for (String expression : f.checks()) {
                probe.append("if (!(").append(expression).append(")) throw new AssertionError(\"check ")
                    .append(++index).append("\");\n");
            }
            tasks.put(f.id(), new Task(f.id(), "fixture-v1", f.category(), f.prompt(), f.files(), f.fixed(),
                "AcceptanceProbe", probe.append("}}\n").toString()));
        }
        if (tasks.isEmpty() || !tasks.keySet().containsAll(selection)) throw new IllegalArgumentException("Unknown case");
        return tasks;
    }

    private static LlmConfig benchmarkConfig(Path path) throws Exception {
        try {
            LlmConfig loaded = ConfigLoader.load(path);
            return new LlmConfig(List.of(loaded.providers().getFirst()),
                new Options(4096, "Repair the specified Java sources in this workspace using the provided file tools. "
                    + "Use Java 21, no external dependencies. Finish once the edits are saved."));
        } catch (Exception e) {
            throw new IOException("Could not read benchmark provider configuration");
        }
    }

    // Only explicitly seeded files and their parent directories can be shown to a provider.
    private static PermissionEvaluator permissions(Task task, Path work, Queue<Denial> denials) {
        var files = new HashSet<Path>();
        var writable = new HashSet<Path>();
        var directories = new HashSet<Path>();
        task.files().keySet().forEach(name -> {
            Path file = work.resolve(name);
            files.add(file);
            if (task.fixed().containsKey(name)) writable.add(file);
            for (Path dir = file.getParent(); dir != null && dir.startsWith(work); dir = dir.getParent()) {
                directories.add(dir);
            }
        });
        return (ctx, cancelled) -> {
            String reason = "INVALID_ARGUMENTS";
            if (!ctx.parseFailed() && ctx.sandboxPaths().size() == 1) {
                Path path = ctx.sandboxPaths().getFirst().toAbsolutePath().normalize();
                boolean allowed = switch (ctx.registryName()) {
                    case "read_file" -> files.contains(path);
                    case "search_file", "search_content" -> directories.contains(path);
                    case "edit_file", "write_file" -> writable.contains(path);
                    default -> false;
                };
                if (allowed) return PermissionOutcome.allow();
                reason = !path.startsWith(work) ? "OUTSIDE_WORKSPACE"
                    : files.contains(path) && !writable.contains(path) ? "READ_ONLY_CONTRACT" : "UNLISTED_PATH";
            }
            // Do not copy user-supplied paths, file contents or provider errors to the report.
            denials.add(new Denial(ctx.registryName(), reason));
            return PermissionOutcome.deny(new PermissionDecision.Deny("BENCHMARK", "Out of scope",
                "Use only the listed benchmark files"));
        };
    }

    private static Run repair(Task task, int repetition, Path work, LlmConfig config) throws Exception {
        ToolRegistry.clear();
        ToolRegistry.register(new ReadFileTool(4000));
        ToolRegistry.register(new GlobTool(200));
        ToolRegistry.register(new GrepTool(200));
        ToolRegistry.register(new EditFileTool());
        ToolRegistry.register(new WriteFileTool());
        var calls = new AtomicInteger();
        var denials = new java.util.concurrent.ConcurrentLinkedQueue<Denial>();
        var rounds = new AtomicInteger();
        var tokens = new TokenAccumulator();
        var loop = new ReActLoop(ProviderRegistry.get(config.providers().getFirst().protocol()),
            new InMemorySessionManager(), new BatchingToolExecutor(30, 30, permissions(task, work, denials), work),
            tokens, MAX_ROUNDS, 3, NoOpContextManager.INSTANCE);
        loop.setConfig(config, ToolRegistry.export());
        var repair = new FutureTask<>(() -> {
            var outcome = new java.util.concurrent.atomic.AtomicReference<>("STOPPED");
            loop.run(task.instructions(), event -> {
                switch (event) {
                    case AgentEvent.RoundStart ignored -> rounds.incrementAndGet();
                    case AgentEvent.ToolResultReady ignored -> calls.incrementAndGet();
                    case AgentEvent.Stopped stopped -> outcome.set(stopped.reason().name());
                    case AgentEvent.Error error -> outcome.set(modelError(error.message()));
                    case AgentEvent.Complete ignored -> outcome.set("COMPLETE");
                    default -> { }
                }
            });
            return outcome.get();
        });
        long start = System.nanoTime();
        Thread.startVirtualThread(repair);
        String outcome;
        try {
            outcome = repair.get(MODEL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            loop.cancel();
            repair.cancel(true);
            outcome = "TIMEOUT";
        } catch (java.util.concurrent.ExecutionException e) {
            outcome = "RUNNER_ERROR";
        }
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        return new Run(task.id(), repetition, task.revision(), task.category(), config.providers().getFirst().model(),
            outcome, "PENDING", false, changedFiles(task, work), elapsed, rounds.get(), tokens.getTotalInput(),
            tokens.getTotalOutput(), calls.get(), denials.size(), List.copyOf(denials), fileHashes(task, work));
    }

    private static String modelError(String message) {
        if (message == null) return "MODEL_ERROR";
        var status = HTTP_STATUS.matcher(message);
        if (status.find()) return "MODEL_HTTP_" + status.group(1);
        String normalized = message.toLowerCase(Locale.ROOT);
        if (normalized.contains("unknownhost") || normalized.contains("unable to resolve host")
                || normalized.contains("no such host")) return "MODEL_DNS_ERROR";
        if (normalized.contains("permission denied") || normalized.contains("operation not permitted")) {
            return "MODEL_NETWORK_DENIED";
        }
        if (normalized.contains("failed to connect") || normalized.contains("network error")) {
            return "MODEL_NETWORK_ERROR";
        }
        return "MODEL_ERROR";
    }

    private static void printRun(Run run) {
        System.out.printf("%s-%d %s %s rounds=%d calls=%d denied=%d input=%d output=%d time_ms=%d%n",
            run.task(), run.repetition(), run.outcome(), run.verdict(), run.rounds(), run.toolCalls(),
            run.deniedCalls(), run.inputTokens(), run.outputTokens(), run.elapsedMillis());
    }

    private static void writeReport(Path directory, String model, int repeats, List<String> tasks,
                                    List<Baseline> baselines, List<Run> runs) throws IOException {
        var summary = new Summary(tasks.size() * repeats, runs.size(),
            (int) runs.stream().filter(Run::gradedPass).count(),
            (int) runs.stream().filter(r -> r.gradedPass() && r.repetition() == 1).count(),
            runs.stream().mapToInt(Run::deniedCalls).sum(), runs.stream().mapToLong(Run::inputTokens).sum(),
            runs.stream().mapToLong(Run::outputTokens).sum(), runs.stream().mapToLong(Run::elapsedMillis).sum());
        Path tmp = Files.createTempFile(directory, "report-", ".tmp");
        JSON.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(),
            new Report(Instant.now().toString(), model, repeats, tasks, baselines, runs, summary));
        Files.move(tmp, directory.resolve("report.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static Path seed(Path dir, Map<String, String> sources) throws IOException {
        Files.createDirectory(dir);
        for (var source : sources.entrySet()) {
            Path file = dir.resolve(source.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
        }
        return dir;
    }

    private static List<String> changedFiles(Task task, Path work) throws IOException {
        var changed = new TreeSet<String>();
        for (var source : task.files().entrySet()) {
            Path file = work.resolve(source.getKey());
            if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    || !Files.readString(file).equals(source.getValue())) changed.add(source.getKey());
        }
        try (var files = Files.walk(work)) {
            for (Path path : files.toList()) {
                if (Files.isSymbolicLink(path)) throw new IOException("Symlinks not allowed in grading workspace");
                String name = work.relativize(path).toString().replace('\\', '/');
                if (Files.isRegularFile(path) && !task.files().containsKey(name)) changed.add(name);
            }
        }
        return List.copyOf(changed);
    }

    private static Map<String, String> fileHashes(Task task, Path work) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        var hashes = new TreeMap<String, String>();
        for (String source : task.files().keySet()) {
            Path path = work.resolve(source);
            if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                hashes.put(source, HexFormat.of().formatHex(digest.digest(Files.readAllBytes(path))));
            }
        }
        return hashes;
    }

    private static void validateBaseline(Task task, Path grading, String cp) throws Exception {
        var reference = new LinkedHashMap<>(task.files());
        reference.putAll(task.fixed());
        var before = seed(grading.resolve(task.id() + "-initial"), task.files());
        var after = seed(grading.resolve(task.id() + "-reference"), reference);
        String initial = grade(task, before, grading.resolve(task.id() + "-old"), cp);
        String fixed = grade(task, after, grading.resolve(task.id() + "-new"), cp);
        if (!initial.equals("ASSERTION_FAILED") || !fixed.equals("PASS")) {
            throw new IllegalStateException("Invalid baseline for " + task.id() + " initial=" + initial + " reference=" + fixed);
        }
    }

    private static Run gradeRun(Task task, Run run, Path output, Path grading, String cp) throws Exception {
        if (!run.outcome().equals("COMPLETE")) return run.graded("INCOMPLETE");
        if (run.deniedCalls() > 0) return run.graded("OUT_OF_SCOPE");
        String id = run.task() + "-" + run.repetition();
        Path work = output.resolve(id);
        if (!Files.isDirectory(work, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return run.graded("WORKSPACE_CHANGED");
        List<String> changed = changedFiles(task, work);
        if (!changed.equals(run.changedPaths())
                || (run.fileHashes() != null && !fileHashes(task, work).equals(run.fileHashes()))) {
            return run.graded("WORKSPACE_CHANGED");
        }
        if (!new HashSet<>(changed).equals(task.fixed().keySet())) return run.graded("WRONG_FILES");
        return run.graded(grade(task, work, grading.resolve(id + "-check"), cp));
    }

    private static String grade(Task task, Path work, Path validation, String cp) throws Exception {
        Files.createDirectories(validation);
        String simpleName = task.probeClass().substring(task.probeClass().lastIndexOf('.') + 1);
        Path probe = validation.resolve(simpleName + ".java");
        Files.writeString(probe, task.probe());
        Path classes = Files.createDirectory(validation.resolve("classes"));
        String runtimeClasspath = task.category().equals("history") ? classes + File.pathSeparator + cp
            : classes.toString();
        var args = new ArrayList<>(List.of(javaTool("javac"), "-proc:none", "-encoding", "UTF-8", "--release", "21",
            "-cp", runtimeClasspath, "-d", classes.toString(), probe.toString()));
        task.files().keySet().forEach(path -> args.add(work.resolve(path).toString()));
        Command compile = command(validation, args);
        if (compile.exit() != 0) {
            Files.writeString(validation.resolve("compile.log"), compile.output());
            return compile.exit() == -1 ? "COMPILE_TIMEOUT" : "COMPILE_FAILED";
        }
        Command check = command(validation, List.of(javaTool("java"), "-Xmx128m", "-cp",
            runtimeClasspath, task.probeClass()));
        if (check.exit() == 0) return "PASS";
        Files.writeString(validation.resolve("acceptance.log"), check.output());
        if (check.exit() == -1) return "ACCEPTANCE_TIMEOUT";
        return check.output().contains("java.lang.AssertionError") ? "ASSERTION_FAILED" : "RUNTIME_ERROR";
    }

    private static Command command(Path directory, List<String> args) throws Exception {
        Process process = new ProcessBuilder(args).directory(directory.toFile()).redirectErrorStream(true).start();
        var drain = new FutureTask<>(() -> {
            try (var input = process.getInputStream()) {
                byte[] output = input.readNBytes(1024 * 1024);
                input.transferTo(java.io.OutputStream.nullOutputStream());
                return output;
            }
        });
        Thread.startVirtualThread(drain);
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            return new Command(-1, "Timed out running a local benchmark tool");
        }
        return new Command(process.exitValue(), new String(drain.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8));
    }

    private static String javaTool(String name) {
        String suffix = System.getProperty("os.name").startsWith("Windows") ? ".exe" : "";
        return Path.of(System.getProperty("java.home"), "bin", name + suffix).toString();
    }

    private static String absoluteClasspath() {
        return Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
            .map(path -> Path.of(path).toAbsolutePath().normalize().toString())
            .collect(java.util.stream.Collectors.joining(File.pathSeparator));
    }
}
