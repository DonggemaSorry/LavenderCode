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
    private static final int MAX_ROUNDS = 120;
    private static final int MODEL_TIMEOUT_SECONDS = 180;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern HTTP_STATUS = Pattern.compile("\\bHTTP ([1-5][0-9]{2})\\b");

    record Case(String id, String revision, String source, String prompt, String probeClass, String probe) {}
    record Grade(boolean compiled, boolean passed) {}
    record Baseline(String task, String revision, boolean historicalFails, boolean referencePasses) {}
    record Run(String task, int repetition, String revision, String model, String outcome, boolean gradedPass,
               List<String> changedPaths, long elapsedMillis, int rounds, int inputTokens, int outputTokens,
               int approvalRequests) {}
    record Command(int exit, String output) {}
    record Report(String createdAt, String model, int requestedRepeats, List<Baseline> baselines, List<Run> runs) {}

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
        boolean baselineOnly = args.length == 1 && args[0].equals("--baseline");
        if (!baselineOnly && (args.length != 3 || !args[0].equals("--config"))) {
            throw new IllegalArgumentException("Use --baseline or --config <config.yaml> <repeats>");
        }
        int repeats = baselineOnly ? 0 : Integer.parseInt(args[2]);
        if (!baselineOnly && (repeats < 1 || repeats > 5)) {
            throw new IllegalArgumentException("Repeats must be between 1 and 5");
        }
        Path repo = Path.of("").toAbsolutePath();
        String classpath = absoluteClasspath();
        Path output = Files.createDirectories(repo.resolve("target/benchmark-results"))
            .resolve(Instant.now().toString().replace(':', '-') + "-" + UUID.randomUUID().toString().substring(0, 8));
        Files.createDirectory(output);
        System.out.println("Benchmark report directory: " + output);
        LlmConfig config = baselineOnly ? null : benchmarkConfig(Path.of(args[1]));
        String model = config == null ? "baseline only" : config.providers().getFirst().model();
        List<Baseline> baselines = new ArrayList<>();
        List<Run> runs = new ArrayList<>();
        Map<Case, String> initialSources = new LinkedHashMap<>();
        for (Case task : CASES) {
            Command historic = command(repo, List.of("git", "show", task.revision() + ":" + task.source()));
            if (historic.exit() != 0) throw new IOException("Missing pinned revision for " + task.id());
            initialSources.put(task, historic.output());
            Path baseline = seed(output.resolve(task.id() + "-historic"), task, historic.output());
            Grade old = grade(task, baseline, output.resolve(task.id() + "-grade-historic"), classpath);
            Grade reference = grade(task, repo, output.resolve(task.id() + "-grade-reference"), classpath);
            if (!old.compiled() || old.passed() || !reference.passed()) {
                throw new IllegalStateException("Invalid grading baseline for " + task.id()
                    + " historic=" + old + " reference=" + reference);
            }
            baselines.add(new Baseline(task.id(), task.revision(), true, true));
            writeReport(output, model, repeats, baselines, runs);
            System.out.println(task.id() + " historical=FAIL reference=PASS");
        }
        boolean reachedModel = baselineOnly;
        for (var entry : initialSources.entrySet()) {
            Case task = entry.getKey();
            for (int i = 1; i <= repeats; i++) {
                String runId = task.id() + "-" + i;
                Path work = seed(output.resolve(runId), task, entry.getValue());
                Run run = repair(task, i, work, output.resolve(runId + "-grade"), classpath, entry.getValue(), config);
                runs.add(run);
                reachedModel |= !run.outcome().equals("MODEL_ERROR") && !run.outcome().equals("TIMEOUT");
                writeReport(output, model, repeats, baselines, runs);
                System.out.printf("%s %s pass=%s input=%d output=%d approvals=%d time_ms=%d%n", runId,
                    run.outcome(), run.gradedPass(), run.inputTokens(), run.outputTokens(), run.approvalRequests(), run.elapsedMillis());
                if (run.outcome().equals("TIMEOUT")) break;
            }
            if (!runs.isEmpty() && runs.getLast().outcome().equals("TIMEOUT")) break;
        }
        if (!reachedModel) throw new IllegalStateException("No completed model interaction; see report outcomes");
    }

    private static LlmConfig benchmarkConfig(Path path) throws Exception {
        try {
            LlmConfig loaded = ConfigLoader.load(path);
            return new LlmConfig(List.of(loaded.providers().getFirst()),
                new Options(4096, "Repair the specified source file in the benchmark workspace. Use the available file tools."));
        } catch (Exception e) {
            throw new IOException("Could not read benchmark provider configuration");
        }
    }

    private static Run repair(Case task, int repetition, Path work, Path grading, String cp,
                              String initial, LlmConfig config) throws Exception {
        ToolRegistry.clear();
        ToolRegistry.register(new ReadFileTool(4000));
        ToolRegistry.register(new GlobTool(200));
        ToolRegistry.register(new GrepTool(200));
        ToolRegistry.register(new EditFileTool());
        ToolRegistry.register(new WriteFileTool());
        var approvals = new AtomicInteger();
        var rounds = new AtomicInteger();
        var tokens = new TokenAccumulator();
        var pipeline = PermissionPipeline.create(PermissionConfig.empty(), () -> PermissionMode.ACCEPT_EDITS,
            (request, cancelled) -> { approvals.incrementAndGet(); return HitlChoice.DENY; });
        var loop = new ReActLoop(ProviderRegistry.get(config.providers().getFirst().protocol()),
            new InMemorySessionManager(), new BatchingToolExecutor(30, 30, pipeline, work), tokens,
            MAX_ROUNDS, 3, NoOpContextManager.INSTANCE);
        loop.setConfig(config, ToolRegistry.export());
        var repair = new FutureTask<>(() -> {
            var outcome = new java.util.concurrent.atomic.AtomicReference<>("STOPPED");
            loop.run(task.prompt() + "\nEdit only " + task.source() + ". An independent harness runs the acceptance checks.", event -> {
                switch (event) {
                    case AgentEvent.RoundStart ignored -> rounds.incrementAndGet();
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
        var changed = new TreeSet<String>();
        Path source = work.resolve(task.source());
        if (!Files.isRegularFile(source) || !Files.readString(source).equals(initial)) changed.add(task.source());
        try (var files = Files.walk(work)) {
            files.filter(Files::isRegularFile).filter(file -> !file.equals(source))
                .forEach(file -> changed.add(work.relativize(file).toString().replace('\\', '/')));
        }
        boolean passed = !outcome.equals("TIMEOUT") && changed.equals(Set.of(task.source()))
            && grade(task, work, grading, cp).passed();
        return new Run(task.id(), repetition, task.revision(), config.providers().getFirst().model(), outcome,
            passed, List.copyOf(changed), elapsed, rounds.get(), tokens.getTotalInput(), tokens.getTotalOutput(), approvals.get());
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

    private static void writeReport(Path directory, String model, int repeats, List<Baseline> baselines, List<Run> runs)
        throws IOException {
        JSON.writerWithDefaultPrettyPrinter().writeValue(directory.resolve("report.json").toFile(),
            new Report(Instant.now().toString(), model, repeats, baselines, runs));
    }

    private static Path seed(Path dir, Case task, String initial) throws IOException {
        Path file = dir.resolve(task.source());
        Files.createDirectories(file.getParent());
        Files.writeString(file, initial);
        return dir;
    }

    private static Grade grade(Case task, Path work, Path validation, String classpath) throws Exception {
        Files.createDirectories(validation);
        String simpleName = task.probeClass().substring(task.probeClass().lastIndexOf('.') + 1);
        Path probe = validation.resolve(simpleName + ".java");
        Files.writeString(probe, task.probe());
        Path classes = Files.createDirectory(validation.resolve("classes"));
        Command compile = command(validation, List.of(javaTool("javac"), "-encoding", "UTF-8", "--release", "21",
            "-cp", classpath, "-d", classes.toString(), work.resolve(task.source()).toString(), probe.toString()));
        if (compile.exit() != 0) {
            Files.writeString(validation.resolve("compile.log"), compile.output());
            return new Grade(false, false);
        }
        Command check = command(validation, List.of(javaTool("java"), "-cp", classes + File.pathSeparator + classpath, task.probeClass()));
        if (check.exit() != 0) Files.writeString(validation.resolve("acceptance.log"), check.output());
        return new Grade(true, check.exit() == 0);
    }

    private static Command command(Path directory, List<String> args) throws Exception {
        Process process = new ProcessBuilder(args).directory(directory.toFile()).redirectErrorStream(true).start();
        var drain = new FutureTask<>(() -> process.getInputStream().readAllBytes());
        Thread.startVirtualThread(drain);
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Timed out running a local benchmark tool");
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
