package com.lavendercode.chat.terminal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.context.ContextWindowDefaults;
import com.lavendercode.core.permission.*;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.subagent.*;
import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.tool.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/** Offline behavior comparison. Compile this same source separately against each JAR (10aa1e9 or later). */
public final class RuntimeGuardProbe {
    private static final int JOBS = 32;
    private static final LlmConfig CONFIG = new LlmConfig(List.of(ProviderConfig.of(
        "test", "openai", "offline", "https://example.invalid", "unused", null)), null);
    private static final StreamEvent DONE = new StreamEvent.StreamComplete();
    private static final Map<String, Object> METRICS = new LinkedHashMap<>();

    private static final class Script implements LlmProvider {
        final AtomicInteger attempts = new AtomicInteger();
        final IntFunction<List<StreamEvent>> script;
        Script(IntFunction<List<StreamEvent>> script) { this.script = script; }
        public String protocol() { return "openai"; }
        public StreamEventIterator streamChat(List<Message> messages, LlmConfig config) {
            var events = script.apply(attempts.incrementAndGet()).iterator();
            return new StreamEventIterator() {
                public boolean hasNext() { return events.hasNext(); }
                public StreamEvent next() { return events.next(); }
                public void close() {}
            };
        }
    }

    // Hold the first wave until all workers enter, or for a short timeout if concurrency is bounded.
    private static final class Peak {
        final AtomicInteger active = new AtomicInteger(), maximum = new AtomicInteger();
        final CountDownLatch joined = new CountDownLatch(JOBS);
        final CountDownLatch release = new CountDownLatch(1);

        void visit() {
            maximum.accumulateAndGet(active.incrementAndGet(), Math::max);
            joined.countDown();
            try {
                if (release.getCount() != 0) {
                    joined.await(1200, TimeUnit.MILLISECONDS);
                    release.countDown();
                }
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            } finally {
                active.decrementAndGet();
            }
        }
    }

    private static Tool fixture(String name, boolean readOnly, Supplier<ToolResult> action) {
        return new Tool() {
            public String name() { return name; }
            public String description() { return "offline"; }
            public ToolParameterSchema parameters() { return new ToolParameterSchema("object", Map.of(), List.of()); }
            public boolean isReadOnly() { return readOnly; }
            public ToolResult execute(Map<String, Object> params) { return action.get(); }
        };
    }

    private static List<AgentEvent> run(Script provider, BatchingToolExecutor batch) {
        var events = new ArrayList<AgentEvent>();
        var loop = new ReActLoop(provider, new InMemorySessionManager(), batch, new TokenAccumulator(), 120, 3, null);
        loop.setConfig(CONFIG, ToolRegistry.export());
        loop.run("inspect", events::add);
        return events;
    }

    private static void loops(BatchingToolExecutor batch) {
        var reads = new AtomicInteger();
        ToolRegistry.register(fixture("read_file", true, () -> {
            reads.incrementAndGet();
            return ToolResult.success("ok", "fixed observation");
        }));
        for (int period : List.of(1, 2, 3, 0)) {
            var script = new Script(n -> List.of(new StreamEvent.ToolCallEnd("r" + n, "read_file",
                Map.of("path", "file" + (period == 0 ? n : n % period))), DONE));
            var events = run(script, batch);
            if (reads.getAndSet(0) != script.attempts.get() || !(events.getLast() instanceof AgentEvent.Stopped stop)) {
                throw new AssertionError("read or terminal event missing");
            }
            String key = period == 0 ? "changing" : "period" + period;
            METRICS.put(key + "Rounds", script.attempts.get());
            METRICS.put(key + "Stop", stop.reason().name());
        }
    }

    private static void integrity(BatchingToolExecutor batch) {
        var writes = new AtomicInteger();
        ToolRegistry.register(fixture("write_file", false, () -> {
            writes.incrementAndGet();
            return ToolResult.success("mock write", "");
        }));
        var write = new StreamEvent.ToolCallEnd("w", "write_file", Map.of("path", "file", "content", "data"));
        var answer = List.<StreamEvent>of(new StreamEvent.ContentDelta("done"), DONE);
        int acceptedEmpty = 0;
        for (String text : List.of("", "  ", "\n")) {
            if (run(new Script(n -> List.of(new StreamEvent.ContentDelta(text), DONE)), batch)
                .getLast() instanceof AgentEvent.Complete) acceptedEmpty++;
        }
        METRICS.put("emptyCompletions", acceptedEmpty);
        for (String bad : List.of("{\"path\":\"file\",\"content\":\"a\"}{}", "{\"path\":\"a\",\"path\":\"b\"}")) {
            run(new Script(n -> n > 1 ? answer : List.of(new StreamEvent.ToolCallStart("w", "write_file"),
                new StreamEvent.ToolCallDelta("w", bad), write, DONE)), batch);
        }
        METRICS.put("malformedWriteDispatches", writes.getAndSet(0));
        var uncertain = new AtomicInteger();
        ToolRegistry.register(fixture("mcp__offline__maybe", false, () -> {
            uncertain.incrementAndGet();
            return ToolResult.error("MCP_TOOL_ERROR", "remote error", "");
        }));
        run(new Script(n -> n > 1 ? answer : List.of(
            new StreamEvent.ToolCallEnd("m", "mcp__offline__maybe", Map.of()), write, DONE)), batch);
        if (uncertain.get() != 1) throw new AssertionError("fixture tool did not run");
        METRICS.put("writesAfterRemoteError", writes.getAndSet(0));
        run(new Script(n -> n > 1 ? answer : List.of(write, DONE)), batch);
        METRICS.put("validWrites", writes.get());
    }

    private static void concurrency(Path root, BatchingToolExecutor batch) throws Exception {
        var reads = new Peak();
        ToolRegistry.register(fixture("read_file", true, () -> {
            reads.visit();
            return ToolResult.success("ok", "view");
        }));
        var calls = new ArrayList<ToolCall>();
        for (int i = 0; i < JOBS; i++) calls.add(new ToolCall("read-" + i, "read_file", Map.of("path", "a" + i)));
        var results = batch.execute(calls, event -> {}, new AtomicBoolean());
        METRICS.put("readPeak", reads.maximum.get());
        METRICS.put("readsCompleted", (int) results.stream().filter(ToolResult::success).count());

        var requests = new Peak();
        var provider = new Script(n -> {
            requests.visit();
            return List.of(new StreamEvent.ContentDelta("answer"), DONE);
        });
        var manager = new TaskManager();
        var services = new SubAgentServices(new AgentCatalog(), provider, CONFIG, root, CONFIG.options(),
            null, null, manager, null, null, List::of);
        var def = new AgentDefinition("reader", "", List.of(), List.of(), "inherit", 2,
            null, false, null, "read only", null);
        var futures = new ArrayList<Future<String>>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < JOBS; i++) futures.add(pool.submit(() ->
                services.createRunner(def).runToCompletion(new InMemorySessionManager(), List.of(), "read", new AtomicBoolean())));
            for (var reply : futures) {
                if (!"answer".equals(reply.get(15, TimeUnit.SECONDS))) throw new AssertionError("missing child reply");
            }
        }
        METRICS.put("childPeak", requests.maximum.get());
        METRICS.put("childrenCompleted", provider.attempts.get());
        for (int i = 0; i < 160; i++) {
            String task = manager.launch(() -> "ok", "t" + i);
            if (!manager.awaitTermination(task, 3000)) throw new AssertionError("unfinished task");
        }
        METRICS.put("retainedOf160", manager.list().size());
    }

    private static void evidence() {
        var logs = Map.of(
            "go test -v ./...", "--- PASS: TestA (0.01s)\n--- FAIL: TestB (0.02s)\nFAIL",
            "python -m unittest", "fixture OK\nRan 2 tests in 0.01s\nFAILED (failures=1)",
            "dotnet test", "Failed! - Failed: 1, Passed: 4, Skipped: 0, Total: 5",
            "ctest", "100% tests passed, 0 tests failed out of 6\nThe following tests did not run:\n1 - A (Skipped)",
            "mvn test", "Tests run: 3, Failures: 0, Errors: 0, Skipped: 0\n[INFO] BUILD FAILURE");
        int falsePasses = 0;
        for (var log : logs.entrySet()) {
            if (TestSummary.parse(log.getKey(), log.getValue()).outcome() == TaskEvidence.Outcome.PASSED) falsePasses++;
        }
        METRICS.put("ambiguousLogsAccepted", falsePasses);
        METRICS.put("smallWindowThreshold", ContextWindowDefaults.autoCompactThreshold(8192));

        var counter = new TokenAccumulator();
        for (var events : List.of(
            List.<StreamEvent>of(new StreamEvent.ContentDelta("A"), new StreamEvent.Usage(100, 2, 10, 70), DONE),
            List.<StreamEvent>of(new StreamEvent.ToolCallStart("t", "read_file"), new StreamEvent.Usage(100, 2, 0, 0), DONE),
            List.<StreamEvent>of(new StreamEvent.ThinkingDelta("..."), new StreamEvent.Usage(300, 1), DONE))) {
            try (var stream = counter.ledger().main(false).open(() -> new Script(n -> events).streamChat(List.of(), CONFIG))) {
                while (stream.hasNext()) stream.next();
            }
        }
        String status = counter.report();
        if (counter.getTotal() != 505) throw new AssertionError("token total changed");
        METRICS.put("cacheBreakdown", status.contains("缓存读取 70/200") && status.contains("明细 2/3"));
        METRICS.put("separateLatency", status.contains("首字 TTFT 1/3") && status.contains("首个工具 1/3"));
    }

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("lavender-guards-");
        try {
            var pipeline = PermissionPipeline.create(PermissionConfig.empty(), () -> PermissionMode.ACCEPT_EDITS,
                (request, cancel) -> HitlChoice.ALLOW_ONCE);
            var batch = new BatchingToolExecutor(10, 10, pipeline, root);
            ToolRegistry.clear();
            loops(batch);
            integrity(batch);
            concurrency(root, batch);
            evidence();
            System.out.println(new ObjectMapper().writeValueAsString(METRICS));
            if (List.of(args).contains("--observe")) return;
            var expected = Map.ofEntries(
                Map.entry("period1Rounds", 4), Map.entry("period2Rounds", 6), Map.entry("period3Rounds", 9),
                Map.entry("period1Stop", "NO_PROGRESS"), Map.entry("period2Stop", "NO_PROGRESS"),
                Map.entry("period3Stop", "NO_PROGRESS"), Map.entry("changingRounds", 120),
                Map.entry("changingStop", "MAX_ITERATIONS"), Map.entry("emptyCompletions", 0),
                Map.entry("malformedWriteDispatches", 0), Map.entry("writesAfterRemoteError", 0),
                Map.entry("validWrites", 1), Map.entry("readPeak", 8), Map.entry("childPeak", 4),
                Map.entry("readsCompleted", JOBS), Map.entry("childrenCompleted", JOBS),
                Map.entry("retainedOf160", 128), Map.entry("ambiguousLogsAccepted", 0),
                Map.entry("smallWindowThreshold", 4779), Map.entry("cacheBreakdown", true),
                Map.entry("separateLatency", true));
            if (!METRICS.equals(expected)) throw new AssertionError("unexpected guard behavior");
        } finally {
            ToolRegistry.clear();
            Files.deleteIfExists(root);
        }
    }
}
