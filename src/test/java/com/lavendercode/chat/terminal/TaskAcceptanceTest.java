package com.lavendercode.chat.terminal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.permission.*;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.tool.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;

class TaskAcceptanceTest {
    @TempDir Path root;
    private final List<AgentEvent> events = new ArrayList<>();
    private final List<List<Message>> requests = new ArrayList<>();
    private final AtomicInteger executions = new AtomicInteger();
    private final Deque<ToolResult> checks = new ArrayDeque<>();
    private final InMemorySessionManager session = new InMemorySessionManager();
    private TaskProgress progress;
    private BatchingToolExecutor executor;

    @BeforeEach void setup() {
        ToolRegistry.clear();
        ToolRegistry.register(new WriteFileTool());
        ToolRegistry.register(new Tool() {
            public String name() { return "execute_command"; }
            public String description() { return "simulated test command"; }
            public ToolParameterSchema parameters() { return new ExecuteCommandTool(true, 10, 1024).parameters(); }
            public ToolResult execute(Map<String,Object> p) {
                executions.incrementAndGet();
                return checks.removeFirst();
            }
        });
        progress = new TaskProgress(null,"change and verify",root);
        executor = PermissionTestSupport.bypassExecutor(5,5,root);
    }

    @AfterEach void cleanup() { ToolRegistry.clear(); }

    private static StreamEvent write(String id) {
        return new StreamEvent.ToolCallEnd(id,"write_file",Map.of("path","Fix.java","content",id));
    }
    private static StreamEvent test(String cmd) {
        return new StreamEvent.ToolCallEnd(UUID.randomUUID().toString(),"execute_command",Map.of("command",cmd));
    }
    private static ToolResult pass() {
        return ToolResult.success("ok", "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0");
    }
    private static ToolResult fail() { return ToolResult.error("COMMAND_FAILED","failed","expected 2, got 1"); }
    private static LlmConfig automatic(int max, boolean enabled) throws Exception {
        return new ObjectMapper().readValue("""
            {"providers":[],"options":{"tool_system_enabled":true,"command_execution_enabled":%s},
             "verification":{"command":"mvn test","max_checks":%d}}
            """.formatted(enabled,max), LlmConfig.class);
    }

    private void run(LlmConfig config, StreamEvent... rounds) {
        var pending = new ArrayDeque<>(List.of(rounds));
        LlmProvider provider = new LlmProvider() {
            public String protocol(){ return "local"; }
            public StreamEventIterator streamChat(List<Message> messages, LlmConfig ignored) {
                requests.add(List.copyOf(messages));
                StreamEvent part = pending.isEmpty() ? new StreamEvent.ContentDelta("done") : pending.removeFirst();
                var it = List.of(part, new StreamEvent.StreamComplete()).iterator();
                return new StreamEventIterator() {
                    public boolean hasNext(){return it.hasNext();}
                    public StreamEvent next(){return it.next();}
                    public void close(){}
                };
            }
        };
        var loop = new ReActLoop(provider,session,executor,new TokenAccumulator(),10,3,null);
        loop.setConfig(config,ToolRegistry.export());
        loop.setTaskProgress(progress);
        loop.run("change and verify",events::add);
    }

    private void pending(String reason) {
        assertThat(progress.finished()).isFalse();
        assertThat(events).noneMatch(e -> e instanceof AgentEvent.Complete);
        assertThat(events.getLast()).isInstanceOfSatisfying(AgentEvent.Stopped.class, stop -> {
            assertThat(stop.reason().name()).isEqualTo(reason);
            assertThat(stop.message()).contains("/continue");
        });
    }

    @Test void plainQuestionCompletesWithoutStartingACommand() {
        run(null);
        assertThat(progress.finished()).isTrue();
        assertThat(executions.get()).isZero();
        assertThat(events.getLast()).isEqualTo(new AgentEvent.Complete(false));
    }
    @Test void unverifiedEditRemainsResumableAcrossReloadAndCanThenPass() throws Exception {
        Path state = Files.createDirectory(root.resolve("session"));
        progress = new TaskProgress(state, "change and verify", root);
        run(null,write("first"));
        pending("VERIFICATION_REQUIRED");
        progress = TaskProgress.load(state);
        assertThat(progress.finished()).isFalse();
        assertThat(progress.resumeNotice()).contains("/continue","尚未验证");
        progress.begin(true);
        checks.add(pass());
        run(null,test("mvn test"));
        assertThat(TaskProgress.load(state).finished()).isTrue();
        assertThat(events.getLast()).isInstanceOf(AgentEvent.Complete.class);
    }
    @Test void failureKeepsTaskOpenEvenWhenModelSaysDone() {
        checks.add(fail());
        run(null,write("edit"),test("mvn verify"));
        pending("VERIFICATION_FAILED");
        assertThat(progress.unconfirmedOperations()).isEmpty();
    }
    @Test void editingAfterPassingMakesEvidenceStale() {
        checks.add(pass());
        run(null,write("v1"),test("mvn test"),write("v2"));
        pending("VERIFICATION_REQUIRED");
    }
    @Test void legitimateAnswerAfterAStandaloneFailedTestIsNotReportedAsPassing() {
        checks.add(fail());
        run(null,test("mvn test"));
        pending("VERIFICATION_FAILED");
    }
    @ParameterizedTest
    @ValueSource(strings={"mvn test -DskipTests", "mvn -Dmaven.test.skip=TRUE verify",
        "mvn verify --help","pytest --collect-only","gradle test -x test","mvn test || true"})
    void skippedOrSimulatedChecksAreInsufficient(String cmd) {
        checks.add(pass());
        run(null,write("v1"),test(cmd));
        pending("VERIFICATION_REQUIRED");
    }
    @Test void autoCheckFailureIsVisibleToModelBeforeItsNextEditThenPasses() throws Exception {
        checks.add(fail());
        checks.add(pass());
        run(automatic(2,true),write("bug"),write("fix"));
        assertThat(executions.get()).isEqualTo(2);
        assertThat(requests.get(1)).anyMatch(m -> m.toolResults()!=null && m.toolResults().contains(fail()));
        assertThat(events.getLast()).isEqualTo(new AgentEvent.Complete(true));
        assertThat(progress.finished()).isTrue();
        assertThat(root.resolve("Fix.java")).hasContent("fix");
        assertThat(progress.report()).contains("退出失败","早于后续修改","退出成功");
    }
    @Test void autoCheckRespectsBudgetAndDoesNotLoopOnFailedTests() throws Exception {
        checks.add(fail());
        checks.add(fail());
        run(automatic(2,true),write("bug"),write("fix"),write("never"));
        assertThat(executions.get()).isEqualTo(2);
        assertThat(root.resolve("Fix.java")).hasContent("fix");
        pending("VERIFICATION_FAILED");
    }
    @Test void disabledShellDoesNotRunConfiguredCommand() throws Exception {
        run(automatic(2,false),write("edit"));
        pending("VERIFICATION_REQUIRED");
        assertThat(executions.get()).isZero();
    }
    @Test void autoCheckCannotBypassPermissionOrRetryADenial() throws Exception {
        var asked = new AtomicInteger();
        var pipe = PermissionPipeline.create(PermissionConfig.empty(), () -> PermissionMode.ACCEPT_EDITS,
            (req,flag) -> {asked.incrementAndGet(); return HitlChoice.DENY;});
        executor = new BatchingToolExecutor(10,10,pipe,root);
        run(automatic(2,true),write("edit"),write("never"));
        assertThat(asked.get()).isOne();
        assertThat(executions.get()).isZero();
        pending("VERIFICATION_REQUIRED");
        assertThat(progress.unconfirmedOperations()).isEmpty();
    }
    @Test void autoCheckTimeoutIsNotRetried() throws Exception {
        checks.add(ToolResult.error("TIMEOUT","deadline",""));
        run(automatic(2,true),write("edit"),write("never"));
        assertThat(executions.get()).isOne();
        assertThat(events.getLast()).isInstanceOfSatisfying(AgentEvent.Stopped.class,
            s -> assertThat(s.reason()).isEqualTo(AgentEvent.StopReason.UNCERTAIN_TOOL_EFFECT));
        assertThat(progress.finished()).isFalse();
        assertThat(progress.unconfirmedOperations()).hasSize(1);
    }

    @Test void theConfiguredRootCheckCannotBeReplacedByADifferentCheck() throws Exception {
        checks.add(pass());
        run(automatic(2,true), test("mvn verify"));
        pending("VERIFICATION_REQUIRED");
        assertThat(executions.get()).isOne();
    }

    @Test void configurationRejectsShellExpressionsAndUnboundedBudgets() {
        assertThatThrownBy(() -> automatic(0,true)).hasMessageContaining("max_checks");
        assertThatThrownBy(() -> automatic(6,true)).hasMessageContaining("max_checks");
        assertThatThrownBy(() -> new ObjectMapper().readValue("""
            {"verification":{"command":"mvn test && echo ok"}}
            """, LlmConfig.class)).hasMessageContaining("固定");
    }

    @Test void hiddenCommandToolCannotBeInvokedByAutomaticVerification() throws Exception {
        ToolRegistry.clear();
        ToolRegistry.register(new WriteFileTool());
        run(automatic(2,true), write("edit"));
        pending("VERIFICATION_REQUIRED");
        assertThat(executions.get()).isZero();
        assertThat(progress.report()).doesNotContain("mvn test");
    }

    @Test void pytestFailFastStillRunsTests() {
        checks.add(ToolResult.success("ok", "1 passed in 0.06s"));
        run(null, write("edit"), test("pytest -x"));
        assertThat(progress.finished()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Agent", "execute_command", "mcp__workspace__formatter"})
    void successfulIndirectMutationTriggersASecondCheckAndRejectsTheBadEdit(String name) throws Exception {
        var commandTool = ToolRegistry.get("execute_command");
        ToolRegistry.register(new Tool() {
            public String name() { return name; }
            public String description() { return "Edit through another tool"; }
            public ToolParameterSchema parameters() { return commandTool.parameters(); }
            public ToolResult execute(Map<String, Object> p) {
                if ("mvn test".equals(p.get("command"))) return commandTool.execute(p);
                try {
                    Files.writeString(root.resolve("Fix.java"), "bad");
                    return ToolResult.success("ok", "changed");
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        });
        checks.add(pass());
        checks.add(fail());
        run(automatic(2, true), write("good"),
            new StreamEvent.ToolCallEnd("change", name, Map.of("command", "format")));
        assertThat(root.resolve("Fix.java")).hasContent("bad");
        assertThat(executions.get()).isEqualTo(2);
        pending("VERIFICATION_FAILED");
        assertThat(progress.report()).contains("Fix.java", "早于后续修改");
    }

    @Test void noTestsIsNotSuccessAndTheModelReceivesTheReason() throws Exception {
        checks.add(ToolResult.success("ok", "BUILD SUCCESS"));
        run(automatic(2,true), write("new"));
        pending("VERIFICATION_REQUIRED");
        assertThat(executions.get()).isOne();
        assertThat(requests.get(1)).anyMatch(m -> m.toolResults() != null
            && m.toolResults().stream().anyMatch(t -> t.content().contains("未确认测试")));
    }

    @Test void unchangedFileDoesNotSpendTheVerificationBudgetTwice() throws Exception {
        checks.add(pass());
        run(automatic(2, true), write("same"), write("same"));
        assertThat(executions.get()).isOne();
        assertThat(progress.finished()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings={"pytest --collectonly", "pytest --fixtures", "go test -list .",
        "cargo test -- --list", "gradle test -m", "ctest -N", "mvn test -DskipTests=true"})
    void commandsThatOnlyListTestsAreNotAccepted(String command) {
        checks.add(pass());
        run(null, write("edit"), test(command));
        pending("VERIFICATION_REQUIRED");
    }
}
