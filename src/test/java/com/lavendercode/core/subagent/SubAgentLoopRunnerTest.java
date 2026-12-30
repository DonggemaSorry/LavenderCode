package com.lavendercode.core.subagent;

import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.Options;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.tool.*;
import org.junit.jupiter.api.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

class SubAgentLoopRunnerTest {

    @BeforeEach
    void setup() {
        ToolRegistry.clear();
        ToolRegistry.register(new Tool() {
            public String name() { return "read_file"; }
            public String description() { return "d"; }
            public boolean isReadOnly() { return true; }
            public ToolParameterSchema parameters() {
                return new ToolParameterSchema("object", Map.of(), List.of());
            }
            public ToolResult execute(Map<String, Object> p) {
                return ToolResult.success("read", "content");
            }
        });
    }

    @AfterEach
    void cleanup() {
        ToolRegistry.clear();
        com.lavendercode.core.team.TeammateContext.clear();
        com.lavendercode.core.team.PlanApprovalState.clear();
    }

    @Test
    void runToCompletionReturnsFinalAssistantText() {
        AtomicInteger round = new AtomicInteger();
        LlmProvider provider = new LlmProvider() {
            @Override
            public String protocol() { return "test"; }

            @Override
            public StreamEventIterator streamChat(
                    java.util.List<com.lavendercode.core.provider.Message> history,
                    LlmConfig config) {
                int n = round.incrementAndGet();
                if (n == 1) {
                    return eventIterator(
                        new StreamEvent.ToolCallStart("tc1", "read_file"),
                        new StreamEvent.ToolCallEnd("tc1", "read_file", Map.of("path", "a.txt")),
                        new StreamEvent.StreamComplete());
                }
                return eventIterator(
                    new StreamEvent.ContentDelta("Done exploring."),
                    new StreamEvent.StreamComplete());
            }
        };

        var session = new InMemorySessionManager();
        LlmConfig config = new LlmConfig(
            List.of(ProviderConfig.of("test", "openai", "m", "http://x", "k", null)),
            new Options());
        var runner = new SubAgentLoopRunner(
            provider, config,
            (calls, flag) -> List.of(ToolResult.success("read", "content")),
            5);
        List<ToolDefinition> toolDefs = ToolFilter.filterDefinitions(
            new AgentDefinition("explore", "d", List.of("read_file"), List.of(),
                "inherit", 5, null, false, "", "body", AgentCatalog.Source.BUILTIN),
            false, false);
        String result = runner.runToCompletion(
            session, toolDefs, "Find bugs in a.txt", new AtomicBoolean(false));
        assertThat(result).isEqualTo("Done exploring.");
    }

    @Test
    void uncertainWriteStopsSubAgentWithoutReplayingIt() {
        ToolRegistry.register(new WriteFileTool());
        var provider = new LlmProvider() {
            public String protocol() { return "test"; }
            public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
                return eventIterator(new StreamEvent.ToolCallEnd("w", "write_file", Map.of("path", "a", "content", "x")),
                    new StreamEvent.StreamComplete());
            }
        };
        var n = new java.util.concurrent.atomic.AtomicInteger();
        var runner = new SubAgentLoopRunner(provider, null, (calls, flag) -> {
            n.incrementAndGet();
            return List.of(ToolResult.error("TIMEOUT", "timeout", ""));
        }, 3);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> runner.runToCompletion(
            new InMemorySessionManager(), ToolRegistry.export(), "write", new AtomicBoolean()))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("待核查");
        assertThat(n.get()).isOne();
    }

    @Test
    void undeclaredToolIsRejectedBeforeDispatch() {
        var provider = new LlmProvider() {
            public String protocol() { return "test"; }
            public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
                return eventIterator(new StreamEvent.ToolCallEnd("tc1", "TeamDelete", Map.of("teamName", "demo")),
                    new StreamEvent.StreamComplete());
            }
        };
        var session = new InMemorySessionManager();
        var dispatched = new AtomicBoolean();
        var runner = new SubAgentLoopRunner(provider, null, (calls, cancel) -> {
            dispatched.set(true);
            return List.of(ToolResult.success("unexpected", ""));
        }, 1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            runner.runToCompletion(session, ToolRegistry.export(), "inspect", new AtomicBoolean()))
            .isInstanceOf(com.lavendercode.core.task.TaskFailure.class)
            .hasMessageContaining("最大轮数");
        assertThat(dispatched.get()).isFalse();
        assertThat(session.getHistory().getLast().toolResults().getFirst().errorCategory()).isEqualTo("PERMISSION_DENIED");
    }

    @Test
    void planRequiredTeammateCanWriteOnlyAfterApproval(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) {
        ToolRegistry.register(new WriteFileTool());
        ToolRegistry.register(new TeamSendMessageTool(null));
        var round = new AtomicInteger();
        var available = new ArrayList<List<String>>();
        var provider = new LlmProvider() {
            public String protocol() { return "test"; }
            public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
                throw new AssertionError("Expected tool definitions");
            }
            public StreamEventIterator streamChat(List<Message> history, LlmConfig config, List<ToolDefinition> tools) {
                available.add(tools.stream().map(ToolDefinition::name).toList());
                int n = round.incrementAndGet();
                if (n == 1) com.lavendercode.core.team.PlanApprovalState.markApproved();
                if (n > 2) return eventIterator(new StreamEvent.ContentDelta("done"), new StreamEvent.StreamComplete());
                return eventIterator(new StreamEvent.ToolCallEnd("call-" + n, "write_file",
                    Map.of("path", "step-" + n, "content", "test")), new StreamEvent.StreamComplete());
            }
        };
        var role = new AgentDefinition("worker", "worker", List.of(), List.of(), "inherit", 4,
            com.lavendercode.core.permission.PermissionMode.PLAN, false, "", "", AgentCatalog.Source.PROJECT);
        var services = new SubAgentServices(new AgentCatalog(), provider, null, null, root);
        com.lavendercode.core.team.TeammateContext.set(
            new com.lavendercode.core.team.TeammateContext("team", "worker", "aid", false));
        var session = new InMemorySessionManager();
        services.createRunner(role).runToCompletion(session, ToolRegistry.export(), "plan", new AtomicBoolean());
        assertThat(available.getFirst()).containsExactlyInAnyOrder("read_file", "TeamSendMessage");
        assertThat(available.get(1)).contains("write_file");
        assertThat(root.resolve("step-1")).doesNotExist();
        assertThat(root.resolve("step-2")).hasContent("test");
    }

    private static StreamEventIterator eventIterator(StreamEvent... events) {
        List<StreamEvent> list = List.of(events);
        return new StreamEventIterator() {
            private int idx;
            public boolean hasNext() { return idx < list.size(); }
            public StreamEvent next() { return list.get(idx++); }
            public void close() {}
        };
    }
}
