package com.lavendercode.chat.terminal;

import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.subagent.*;
import com.lavendercode.core.task.*;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline comparison using the same fixed responses on c55a793 and later builds.
 * Compile against the JAR being tested. No model requests, API keys or shell tools.
 */
public final class AgentReliabilityProbe {
    private static final int JOBS = 32;
    private static final int TOKENS = JOBS * (10 + 5);
    private static final LlmConfig CONFIG = new LlmConfig(List.of(ProviderConfig.of(
        "fixture", "openai", "offline-model", "https://example.invalid", "fixture", null)), null);

    private static final class Fixture implements LlmProvider {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger roleReceived = new AtomicInteger();
        String role;
        String outcome = "success";

        public String protocol() { return "openai"; }

        public StreamEventIterator streamChat(List<Message> messages, LlmConfig config) {
            calls.incrementAndGet();
            if (role != null && config.options().systemPrompt().contains(role)) roleReceived.incrementAndGet();
            List<StreamEvent> response = switch (outcome) {
                case "503" -> List.of(new StreamEvent.StreamError("unavailable", 503));
                case "timeout" -> List.of(new StreamEvent.StreamError("deadline", 504));
                case "truncated" -> List.of(new StreamEvent.ContentDelta("partial"));
                case "limit" -> List.of(new StreamEvent.ToolCallEnd("t", "unavailable", Map.of()),
                    new StreamEvent.StreamComplete());
                default -> List.of(new StreamEvent.Usage(10, 1, 2, 3), new StreamEvent.ContentDelta("answer"),
                    new StreamEvent.Usage(10, 5, 2, 3), new StreamEvent.StreamComplete());
            };
            return new StreamEventIterator() {
                final Iterator<StreamEvent> it = response.iterator();
                public boolean hasNext() { return it.hasNext(); }
                public StreamEvent next() { return it.next(); }
                public void close() {}
            };
        }
    }

    private static boolean accounting(NetworkOrchestrator app, Fixture fixture) throws Exception {
        for (int i = 0; i < JOBS; i++) {
            var loop = new ReActLoop(fixture, new InMemorySessionManager(), null, app.tokenAccumulator, 3, 2, null);
            loop.setConfig(CONFIG, List.of());
            loop.run("task " + i, event -> {});
        }
        int serial = app.tokenAccumulator.getTotal();
        if (fixture.calls.getAndSet(0) != JOBS) throw new AssertionError("unexpected main request count");
        app.tokenAccumulator.reset();
        var services = app.subAgentServices();
        var def = services.catalog().resolve("general-purpose");
        fixture.role = def.systemPrompt();
        if (fixture.role.isBlank()) throw new AssertionError("missing built-in role");
        var results = new ArrayList<Future<String>>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < JOBS; i++) {
                results.add(pool.submit(SubAgentLauncher.buildWork(services, def, "task " + i,
                    false, true, List.of(), new AtomicBoolean())));
            }
            for (var result : results) {
                if (!"answer".equals(result.get(30, TimeUnit.SECONDS))) throw new AssertionError("missing answer");
            }
        }
        int parallel = app.tokenAccumulator.getTotal();
        if (fixture.calls.get() != JOBS) throw new AssertionError("unexpected child request count");
        int received = fixture.roleReceived.get();
        System.out.printf("requests_per_mode=%d main_tokens=%d/%d child_tokens=%d/%d role_received=%d/%d%n",
            JOBS, serial, TOKENS, parallel, TOKENS, received, JOBS);
        return serial == TOKENS && parallel == TOKENS && received == JOBS;
    }

    private static boolean outcomes(SubAgentServices services, Fixture fixture) throws Exception {
        var base = services.catalog().resolve("general-purpose");
        var single = new AgentDefinition(base.name(), base.description(), base.tools(), base.disallowedTools(),
            base.model(), 1, base.permissionMode(), false, base.isolation(), base.systemPrompt(), base.source());
        var done = new LinkedBlockingQueue<BackgroundTask>();
        services.taskManager().subscribeDone(done::add);
        int correct = 0, falseSuccess = 0;
        for (String scenario : List.of("success", "503", "timeout", "truncated", "limit")) {
            fixture.outcome = scenario;
            var flag = new AtomicBoolean();
            var work = SubAgentLauncher.buildWork(services, single, "task", false, true, List.of(), flag);
            String id = services.taskManager().launch(work, scenario, List.of(), null, flag);
            var task = done.poll(30, TimeUnit.SECONDS);
            if (task == null || !id.equals(task.id())) throw new AssertionError("missing notification");
            String expected = switch (scenario) {
                case "success" -> "COMPLETED";
                case "timeout" -> "TIMED_OUT";
                case "limit" -> "LIMIT_REACHED";
                default -> "FAILED";
            };
            if (task.status().name().equals(expected)) correct++;
            if (!scenario.equals("success") && task.status().name().equals("COMPLETED")) falseSuccess++;
            System.out.printf("scenario=%s observed=%s expected=%s%n", scenario, task.status(), expected);
        }
        System.out.printf("task_states_correct=%d/5 false_successes=%d/4%n", correct, falseSuccess);
        return correct == 5;
    }

    private static void observe(TaskProgress progress, ToolCall call, ToolResult result) {
        progress.beforeBatch(List.of(call));
        progress.afterBatch(List.of(call), List.of(result));
    }

    private static boolean acceptance(Path root) {
        int correct = 0;
        for (String check : List.of("missing", "failed", "passed", "stale")) {
            var progress = new TaskProgress(null, "edit and test", root);
            progress.begin(false);
            var edit = new ToolCall("e1", "edit_file", Map.of("path", "Example.java"));
            observe(progress, edit, ToolResult.success("edited", ""));
            if (!check.equals("missing")) {
                observe(progress, new ToolCall("t", "execute_command", Map.of("command", "mvn test")),
                    check.equals("failed") ? ToolResult.error("COMMAND_FAILED", "test failed", "")
                        : ToolResult.success("passed", "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0"));
            }
            if (check.equals("stale")) observe(progress, edit, ToolResult.success("edited again", ""));
            var loop = new ReActLoop(new Fixture(), new InMemorySessionManager(), null, new TokenAccumulator(), 3, 2, null);
            loop.setTaskProgress(progress);
            loop.setConfig(CONFIG, List.of());
            loop.run("finish", event -> {});
            if (progress.finished() == check.equals("passed")) correct++;
            System.out.printf("verification=%s finished=%s%n", check, progress.finished());
        }
        System.out.printf("acceptance_correct=%d/4%n", correct);
        return correct == 4;
    }

    public static void main(String[] args) throws Exception {
        boolean observe = Arrays.equals(args, new String[]{"--observe"});
        if (args.length != 0 && !observe) throw new IllegalArgumentException("Only --observe is supported");
        Path root = Files.createTempDirectory("lavender-reliability-").toRealPath();
        String home = System.setProperty("user.home", root.toString());
        try (var timer = Executors.newSingleThreadScheduledExecutor()) {
            var fixture = new Fixture();
            var queue = new LinkedBlockingQueue<RenderEvent>();
            var app = new NetworkOrchestrator(new DeltaBuffer(timer, queue), queue, new LinkedBlockingQueue<>(),
                new InMemorySessionManager(), fixture, "fixture", "offline-model", CONFIG, timer, root, null);
            boolean counted = accounting(app, fixture);
            boolean classified = outcomes(app.subAgentServices(), fixture);
            boolean verified = acceptance(root);
            if (!observe && !(counted && classified && verified)) throw new AssertionError("regression");
        } finally {
            System.setProperty("user.home", home);
            List<Path> paths;
            try (var walk = Files.walk(root)) {
                paths = walk.sorted(Comparator.reverseOrder()).toList();
            }
            for (var path : paths) Files.deleteIfExists(path);
        }
    }
}
