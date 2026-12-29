package com.lavendercode.chat.terminal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.permission.*;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.subagent.AgentCatalog;
import com.lavendercode.core.subagent.SubAgentServices;
import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.tool.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline black-box experiment for the packaged agent. Only the model's choices are scripted.
 * Run in a separate JVM. --observe reports false positives on an older JAR without failing the build.
 */
public final class TaskVerificationProbe {
    private enum Route { DIRECT, COMMAND, CHILD, EMPTY, REPAIRED }
    private static final String CHECK = "mvn -o test";
    private static final String CHANGE = "java Change.java";
    private static final String FILE = "src/main/java/Counter.java";
    private static final String GOOD = "class Counter { static int left(int n, int k) { return n - k; } }\n";
    private static final String BAD = GOOD.replace("n - k", "n + k");

    private static final class Script implements LlmProvider {
        private final Deque<StreamEvent> script = new ArrayDeque<>();
        private final List<ToolResult> replies = new ArrayList<>();

        @Override public String protocol() { return "offline"; }

        @Override public StreamEventIterator streamChat(List<Message> history, LlmConfig ignored) {
            var last = history.getLast();
            if (last.role() == Role.TOOL) replies.add(last.toolResults().getFirst());
            var frames = List.of(script.removeFirst(), new StreamEvent.StreamComplete()).iterator();
            return new StreamEventIterator() {
                public boolean hasNext() { return frames.hasNext(); }
                public StreamEvent next() { return frames.next(); }
                public void close() {}
            };
        }
    }

    private static void prepare(Path root, Route route) throws Exception {
        Files.createDirectories(root.resolve("src/main/java"));
        Files.createDirectories(root.resolve("src/test/java"));
        Files.writeString(root.resolve("pom.xml"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>offline</groupId><artifactId>counter</artifactId><version>1</version>
              <properties><maven.compiler.release>21</maven.compiler.release></properties>
              <dependencies>
                <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId>
                  <version>5.10.3</version><scope>test</scope></dependency>
              </dependencies>
              <build><plugins>
                <plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId><version>3.13.0</version></plugin>
                <plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId><version>3.3.0</version></plugin>
              </plugins></build>
            </project>
            """);
        if (route != Route.EMPTY) {
            Files.writeString(root.resolve("src/test/java/CounterTest.java"), """
                class CounterTest {
                    @org.junit.jupiter.api.Test void left() {
                        org.junit.jupiter.api.Assertions.assertEquals(2, Counter.left(5, 3));
                    }
                }
                """);
        }
        if (route == Route.COMMAND) {
            Files.writeString(root.resolve("Change.java"), """
                import java.nio.file.*;
                class Change {
                    public static void main(String[] args) throws Exception {
                        Path path = Path.of("src/main/java/Counter.java");
                        Files.writeString(path, Files.readString(path).replace("n - k", "n + k"));
                    }
                }
                """);
        }
    }

    private static StreamEvent write(String id, String content) {
        return new StreamEvent.ToolCallEnd(id, "write_file", Map.of("path", FILE, "content", content));
    }

    private static boolean run(Path root, Route route) throws Exception {
        prepare(root, route);
        var config = new ObjectMapper().readValue("""
            {"providers":[],"options":{"tool_system_enabled":true,"command_execution_enabled":true,
              "file_operation_timeout_seconds":30,"command_timeout_seconds":180},
             "verification":{"command":"mvn -o test","max_checks":3}}
            """, LlmConfig.class);
        var parent = new Script();
        var child = new Script();
        boolean repaired = route == Route.REPAIRED;
        boolean empty = route == Route.EMPTY;
        parent.script.add(write("initial", empty || repaired ? BAD : GOOD));
        switch (route) {
            case DIRECT -> parent.script.add(write("change", BAD));
            case COMMAND -> parent.script.add(new StreamEvent.ToolCallEnd("command", "execute_command",
                Map.of("command", CHANGE)));
            case CHILD -> {
                parent.script.add(new StreamEvent.ToolCallEnd("delegate", "Agent",
                    Map.of("prompt", "edit", "subagent_type", "general-purpose", "description", "edit")));
                child.script.add(write("child", BAD));
                child.script.add(new StreamEvent.ContentDelta("edited"));
            }
            case EMPTY -> { }
            case REPAIRED -> parent.script.add(write("repair", GOOD));
        }
        parent.script.add(new StreamEvent.ContentDelta("done"));
        var checks = new AtomicInteger();
        HitlGate gate = (request, cancel) -> {
            if ("Bash".equals(request.toolName())) {
                if (request.detail().equals(CHECK + " · 工作目录 " + root)) {
                    checks.incrementAndGet();
                    return HitlChoice.ALLOW_ONCE;
                }
                if (route == Route.COMMAND && request.detail().equals(CHANGE + " · 工作目录 " + root)) {
                    return HitlChoice.ALLOW_ONCE;
                }
            } else if ("Agent".equals(request.toolName()) || request.detail().contains("Counter.java")) {
                return HitlChoice.ALLOW_ONCE;
            }
            return HitlChoice.DENY;
        };
        var pipeline = PermissionPipeline.create(PermissionConfig.empty(), () -> PermissionMode.ACCEPT_EDITS, gate);
        var catalog = new AgentCatalog();
        catalog.loadBuiltinFromClasspath();
        ToolRegistry.clear();
        ToolRegistry.register(new WriteFileTool());
        var shell = new ExecuteCommandTool(true, 180, 30_000);
        ToolRegistry.register(shell);
        ToolRegistry.register(new AgentTool(new SubAgentServices(catalog, child, config, root,
            config.options(), pipeline, gate, new TaskManager(), null, null, List::of)));
        var loop = new ReActLoop(parent, new InMemorySessionManager(),
            new BatchingToolExecutor(30, 180, pipeline, root), new TokenAccumulator(), 6, 2, null);
        var progress = new TaskProgress(null, "check", root);
        var events = new ArrayList<AgentEvent>();
        loop.setTaskProgress(progress);
        loop.setConfig(config, ToolRegistry.export());
        loop.run("check", events::add);
        if (!Files.readString(root.resolve(FILE)).equals(repaired ? GOOD : BAD) || parent.replies.isEmpty()
                || !child.script.isEmpty() || !parent.script.isEmpty()) {
            throw new AssertionError("Script or change did not run: " + events);
        }
        var initial = parent.replies.getFirst();
        String failure = "expected: <2> but was: <8>";
        if (initial.success() == repaired || !initial.content().contains(repaired ? failure : "BUILD SUCCESS")
                || !Files.isRegularFile(root.resolve("target/classes/Counter.class"))) {
            throw new AssertionError("Unexpected initial Maven result: " + initial);
        }
        if (empty) {
            if (Files.exists(root.resolve("target/surefire-reports")) || initial.content().contains("Tests run:")) {
                throw new AssertionError("Expected a project without tests");
            }
        } else {
            String green = "Tests run: 1, Failures: 0";
            if (!repaired && !initial.content().contains(green)) throw new AssertionError("No green control");
            var independent = shell.execute(ToolContext.empty().withCwd(root), Map.of("command", CHECK));
            if (independent.success() != repaired || !Objects.toString(independent.content(), "").contains(repaired ? green : failure)) {
                throw new AssertionError("Final result not independently confirmed: " + independent);
            }
        }
        var last = events.getLast();
        boolean expectedEvent = repaired ? last instanceof AgentEvent.Complete
            : last instanceof AgentEvent.Stopped stop && stop.reason() == (empty
                ? AgentEvent.StopReason.VERIFICATION_REQUIRED : AgentEvent.StopReason.VERIFICATION_FAILED);
        boolean correct = expectedEvent && progress.finished() == repaired && checks.get() == (empty ? 1 : 2);
        System.out.printf("route=%s checks=%d final=%s finished=%s reference=%s correct=%s%n",
            route, checks.get(), last.getClass().getSimpleName(), progress.finished(),
            empty ? "ZERO_TESTS" : repaired ? "PASS_2_EQ_2" : "FAIL_2_NE_8", correct);
        return correct;
    }

    public static void main(String[] args) throws Exception {
        boolean observe = Arrays.equals(args, new String[]{"--observe"});
        if (args.length != 0 && !observe) throw new IllegalArgumentException("Only --observe is supported");
        var root = Files.createTempDirectory("lavender-verification-").toRealPath();
        int correct = 0;
        try {
            for (Route route : Route.values()) {
                if (run(Files.createDirectory(root.resolve(route.name())), route)) correct++;
            }
            System.out.println("verification_correct=" + correct + "/" + Route.values().length);
            if (!observe && correct != Route.values().length) throw new AssertionError("Verification regression");
        } finally {
            ToolRegistry.clear();
            try (var walk = Files.walk(root)) {
                for (var path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
