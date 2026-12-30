package com.lavendercode.chat.terminal;

import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.chat.session.SessionManager;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.tool.*;
import com.lavendercode.core.permission.PermissionMode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ReActLoopTest {
    SessionManager session;
    LlmProvider provider;
    BatchingToolExecutor batchExec;
    TokenAccumulator tokens;

    @TempDir
    Path projectRoot;

    @BeforeEach
    void setup() {
        session = new InMemorySessionManager();
        provider = mock(LlmProvider.class);
        batchExec = PermissionTestSupport.bypassExecutor(30, 120, projectRoot);
        tokens = new TokenAccumulator();
        ToolRegistry.clear();
    }

    @AfterEach
    void clearRegistry() {
        ToolRegistry.clear();
    }

    private ReActLoop configuredLoop(int maxIterations) {
        var loop = new ReActLoop(provider, session, batchExec, tokens, maxIterations, 3, null);
        loop.setConfig(null, ToolRegistry.export());
        return loop;
    }

    private StreamEventIterator mockIter(StreamEvent... events) {
        var iter = mock(StreamEventIterator.class);
        if (events.length == 0) {
            when(iter.hasNext()).thenReturn(false);
            return iter;
        }
        // Use AtomicInteger counters for reliable sequential stubbing
        var hasNextCount = new java.util.concurrent.atomic.AtomicInteger(0);
        when(iter.hasNext()).thenAnswer(inv -> hasNextCount.getAndIncrement() < events.length);
        var nextCount = new java.util.concurrent.atomic.AtomicInteger(0);
        when(iter.next()).thenAnswer(inv -> events[nextCount.getAndIncrement()]);
        return iter;
    }

    private StreamEvent[] toolCallIter(String... names) {
        List<StreamEvent> events = new ArrayList<>();
        int i = 0;
        for (String name : names) {
            String id = "call_" + (i++);
            events.add(new StreamEvent.ToolCallStart(id, name));
            events.add(new StreamEvent.ToolCallDelta(id, "{}"));
            events.add(new StreamEvent.ToolCallEnd(id, name, Map.of()));
        }
        events.add(new StreamEvent.StreamComplete());
        return events.toArray(new StreamEvent[0]);
    }

    @Test void repeatedReadAndLastRoundHintsStayOutOfTheStoredConversation() throws Exception {
        Files.writeString(projectRoot.resolve("a"), "original");
        ToolRegistry.register(new ReadFileTool());
        ToolRegistry.register(new EditFileTool());
        var first = mockIter(new StreamEvent.ToolCallEnd("1", "read_file", Map.of("path", "a")),
            new StreamEvent.StreamComplete());
        var second = mockIter(new StreamEvent.ToolCallEnd("2", "read_file", Map.of("path", "a")),
            new StreamEvent.StreamComplete());
        var third = mockIter(new StreamEvent.ToolCallEnd("3", "edit_file",
            Map.of("path", "a", "old_string", "original", "new_string", "updated")), new StreamEvent.StreamComplete());
        var done = mockIter(new StreamEvent.ContentDelta("done"), new StreamEvent.StreamComplete());
        var requests = new ArrayList<List<Message>>();
        var responses = new ArrayDeque<>(List.of(first, second, third, done));
        when(provider.streamChat(anyList(), any(), anyList())).thenAnswer(inv -> {
            requests.add(List.copyOf(inv.getArgument(0)));
            return responses.removeFirst();
        });
        configuredLoop(4).run("edit", e -> {});
        assertThat(requests.get(2).getLast().content()).contains("重复读取");
        assertThat(requests.get(3).getLast().content()).contains("最后一轮", "已写入");
        assertThat(session.getHistory()).noneMatch(m -> m.content() != null && m.content().contains("system-reminder"));
        assertThat(Files.readString(projectRoot.resolve("a"))).isEqualTo("updated");
    }

    // AC2: natural completion
    @Test
    void shouldStopOnNaturalCompletion_Ac2() {
        var iter1 = mockIter(new StreamEvent.ContentDelta("Done!"), new StreamEvent.StreamComplete());
        when(provider.streamChat(anyList(), any(), anyList())).thenReturn(iter1);
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();
        loop.run("hello", events::add);
        assertThat(events).filteredOn(e -> e instanceof AgentEvent.Complete).hasSize(1);
        assertThat(session.getHistory()).hasSize(2); // user + assistant
    }

    // AC3: max iterations
    @Test
    void shouldStopAtMaxIterations_Ac3() {
        var iter1 = mockIter(toolCallIter("fake_tool", "fake_tool"));
        var iter2 = mockIter(toolCallIter("fake_tool", "fake_tool"));
        var iter3 = mockIter(toolCallIter("fake_tool", "fake_tool"));
        when(provider.streamChat(anyList(), any(), anyList()))
            .thenReturn(iter1).thenReturn(iter2).thenReturn(iter3);
        var loop = configuredLoop(3);
        List<AgentEvent> events = new ArrayList<>();
        loop.run("hello", events::add);
        assertThat(events).filteredOn(e -> e instanceof AgentEvent.Stopped).hasSize(1);
        var stopped = (AgentEvent.Stopped) events.stream().filter(e -> e instanceof AgentEvent.Stopped).findFirst().get();
        assertThat(stopped.reason()).isEqualTo(AgentEvent.StopReason.MAX_ITERATIONS);
    }

    // AC4: consecutive unknown tools
    @Test
    void shouldStopOnConsecutiveUnknownTools_Ac4() {
        var iter1 = mockIter(toolCallIter("fake_tool"));
        var iter2 = mockIter(toolCallIter("fake_tool"));
        var iter3 = mockIter(toolCallIter("fake_tool"));
        when(provider.streamChat(anyList(), any(), anyList()))
            .thenReturn(iter1).thenReturn(iter2).thenReturn(iter3);
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();
        loop.run("hello", events::add);
        var stopped = (AgentEvent.Stopped) events.stream().filter(e -> e instanceof AgentEvent.Stopped).findFirst().get();
        assertThat(stopped.reason()).isEqualTo(AgentEvent.StopReason.UNKNOWN_TOOLS);
    }

    @Test
    void stopsAfterThreeIdenticalFailedToolRounds() {
        ToolRegistry.register(new ReadFileTool(10));
        var rounds = List.of(
            readFileRound("c1", "missing.txt"), readFileRound("c2", "missing.txt"),
            readFileRound("c3", "missing.txt"), mockIter(new StreamEvent.StreamComplete())).iterator();
        when(provider.streamChat(anyList(), any(), anyList())).thenAnswer(invocation -> rounds.next());
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();

        loop.run("read a file", events::add);

        assertThat(events).filteredOn(AgentEvent.Stopped.class::isInstance)
            .singleElement().isInstanceOfSatisfying(AgentEvent.Stopped.class, stopped -> {
                assertThat(stopped.reason().name()).isEqualTo("REPEATED_TOOL_FAILURE");
                assertThat(stopped.message()).contains("read_file", "missing.txt");
            });
        assertThat(events).filteredOn(AgentEvent.RoundStart.class::isInstance).hasSize(3);
        assertHistoryLegal(session.getHistory());
    }

    @Test
    void resetsFailureStreakWhenParametersChangeOrAToolSucceeds() throws Exception {
        Files.writeString(projectRoot.resolve("exists.txt"), "example");
        ToolRegistry.register(new ReadFileTool(10));
        var rounds = List.of(
            readFileRound("c1", "missing.txt"), readFileRound("c2", "missing.txt"),
            readFileRound("c3", "other.txt"), readFileRound("c4", "other.txt"),
            readFileRound("c5", "exists.txt"), readFileRound("c6", "other.txt"),
            readFileRound("c7", "other.txt"), mockIter(new StreamEvent.ContentDelta("finished"), new StreamEvent.StreamComplete())).iterator();
        when(provider.streamChat(anyList(), any(), anyList())).thenAnswer(invocation -> rounds.next());
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();

        loop.run("read a file", events::add);

        assertThat(events).filteredOn(AgentEvent.RoundStart.class::isInstance).hasSize(8);
        assertThat(events).hasAtLeastOneElementOfType(AgentEvent.Complete.class);
    }

    private StreamEventIterator readFileRound(String id, String path) {
        return mockIter(new StreamEvent.ToolCallEnd(id, "read_file", Map.of("path", path)),
            new StreamEvent.StreamComplete());
    }

    // AC5: stream error recovery
    @Test
    void shouldRecoverFromStreamError_Ac5() {
        var iter1 = mockIter(new StreamEvent.StreamError("fail", 500));
        when(provider.streamChat(anyList(), any(), anyList())).thenReturn(iter1);
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();
        loop.run("hello", events::add);
        assertThat(events).filteredOn(e -> e instanceof AgentEvent.Error).hasSize(1);
    }

    @Test
    void retriesTemporaryStreamErrorWithoutStartingANewRound() {
        var unavailable = mockIter(new StreamEvent.ContentDelta(""),
            new StreamEvent.StreamError("service unavailable", 503));
        var ready = mockIter(new StreamEvent.ContentDelta("done"), new StreamEvent.StreamComplete());
        when(provider.streamChat(anyList(), any(), anyList())).thenReturn(unavailable, ready);
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();

        loop.run("hello", events::add);

        assertThat(events).filteredOn(AgentEvent.RoundStart.class::isInstance).hasSize(1);
        assertThat(events).contains(new AgentEvent.Content("done"), new AgentEvent.Complete());
        assertThat(events).noneMatch(AgentEvent.Error.class::isInstance);
        verify(unavailable).close();
    }

    @Test
    void stopsAfterTwoRetriesOfTemporaryStreamErrors() {
        var first = mockIter(new StreamEvent.StreamError("rate limited", 429));
        var second = mockIter(new StreamEvent.StreamError("unavailable", 503));
        var third = mockIter(new StreamEvent.StreamError("still unavailable", 503));
        when(provider.streamChat(anyList(), any(), anyList())).thenReturn(first, second, third)
            .thenThrow(new AssertionError("unexpected fourth request"));
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();

        loop.run("hello", events::add);

        assertThat(events).filteredOn(AgentEvent.Error.class::isInstance)
            .containsExactly(new AgentEvent.Error("still unavailable"));
    }

    @Test
    void cancellationTakesPrecedenceOverARetryableStreamError() {
        var loop = configuredLoop(10);
        var unavailable = mockIter(new StreamEvent.StreamError("unavailable", 503));
        doAnswer(invocation -> {
            loop.cancel();
            return null;
        }).when(unavailable).close();
        when(provider.streamChat(anyList(), any(), anyList())).thenReturn(unavailable)
            .thenThrow(new AssertionError("a cancelled request must not be retried"));
        List<AgentEvent> events = new ArrayList<>();

        loop.run("hello", events::add);

        assertThat(events).contains(new AgentEvent.Stopped(AgentEvent.StopReason.USER_CANCELLED, "用户中断"));
    }

    @Test
    void cancellationBeforeTheWorkerStartsPreventsAnyModelRequest() {
        var loop = configuredLoop(10);
        var response = mockIter(new StreamEvent.StreamComplete());
        when(provider.streamChat(anyList(), any(), anyList())).thenReturn(response);
        List<AgentEvent> events = new ArrayList<>();
        loop.cancel();

        loop.run("hello", events::add);

        assertThat(events).containsExactly(new AgentEvent.Stopped(AgentEvent.StopReason.USER_CANCELLED, "用户中断"));
        verify(provider, never()).streamChat(anyList(), any(), anyList());
    }

    @Test
    void timeoutStopsWriteReplayEvenWithoutPersistentProgress() {
        ToolRegistry.register(new WriteFileTool() {
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> p) {
                return ToolResult.error("TIMEOUT", "timed out", "");
            }
        });
        var write = mockIter(new StreamEvent.ToolCallEnd("w", "write_file", Map.of("path", "a", "content", "x")),
            new StreamEvent.StreamComplete());
        var next = mockIter(new StreamEvent.StreamComplete());
        when(provider.streamChat(anyList(), any(), anyList())).thenReturn(write, next);
        var events = new ArrayList<AgentEvent>();
        configuredLoop(10).run("write", events::add);
        assertThat(events).anyMatch(e -> e instanceof AgentEvent.Stopped s
            && s.reason() == AgentEvent.StopReason.UNCERTAIN_TOOL_EFFECT);
        verify(provider, times(1)).streamChat(anyList(), any(), anyList());
    }

    @Test
    void anUncertainExternalMutationStopsBeforeTheModelCanRepeatIt() {
        Tool tool = mock(Tool.class);
        when(tool.name()).thenReturn("mcp__demo__update");
        when(tool.parameters()).thenReturn(new ToolParameterSchema("object", Map.of(), List.of()));
        when(tool.execute(any(ToolContext.class), anyMap()))
            .thenReturn(ToolResult.error("MCP_ERROR", "response lost", ""));
        ToolRegistry.register(tool);
        var update = mockIter(new StreamEvent.ToolCallEnd("update", tool.name(), Map.of()),
            new StreamEvent.ToolCallEnd("repeat", tool.name(), Map.of()),
            new StreamEvent.StreamComplete());
        var done = mockIter(new StreamEvent.StreamComplete());
        when(provider.streamChat(anyList(), any(), anyList())).thenReturn(update, done);
        var loop = configuredLoop(10);
        var progress = new TaskProgress(null, "update it", projectRoot);
        loop.setTaskProgress(progress);
        List<AgentEvent> events = new ArrayList<>();

        loop.run("update it", events::add);

        assertThat(events).filteredOn(AgentEvent.Stopped.class::isInstance).hasSize(1);
        assertThat(progress.unconfirmedOperations()).containsExactly("mcp__demo__update");
        assertThat(progress.finished()).isFalse();
        verify(tool, times(1)).execute(any(ToolContext.class), anyMap());
        verify(provider, times(1)).streamChat(anyList(), any(), anyList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"content", "tool_start", "tool_delta"})
    void doesNotRetryAfterTextOrToolActivity(String eventType) {
        StreamEvent displayed = switch (eventType) {
            case "tool_start" -> new StreamEvent.ToolCallStart("id", "read_file");
            case "tool_delta" -> new StreamEvent.ToolCallDelta("id", "{}");
            default -> new StreamEvent.ContentDelta("partial");
        };
        var interrupted = mockIter(displayed, new StreamEvent.StreamError("unavailable", 503));
        when(provider.streamChat(anyList(), any(), anyList())).thenReturn(interrupted)
            .thenThrow(new AssertionError("a partially displayed response must not be retried"));
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();

        loop.run("hello", events::add);

        assertThat(events).contains(new AgentEvent.Error("unavailable"));
        assertThat(session.getHistory()).hasSize(1);
    }

    // AC1: multi-round until no tools
    @Test
    void shouldRunMultipleRoundsUntilNoTools_Ac1() {
        ToolRegistry.register(new SuccessTool("read_file"));
        var iter1 = mockIter(
            new StreamEvent.ToolCallStart("c1", "read_file"),
            new StreamEvent.ToolCallDelta("c1", "{\"path\":\"x\"}"),
            new StreamEvent.ToolCallEnd("c1", "read_file", Map.of("path", "x")),
            new StreamEvent.StreamComplete());
        var iter2 = mockIter(
            new StreamEvent.ContentDelta("File content is..."),
            new StreamEvent.StreamComplete());
        when(provider.streamChat(anyList(), any(), anyList()))
            .thenReturn(iter1).thenReturn(iter2);
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();
        loop.run("hello", events::add);
        assertThat(events).filteredOn(e -> e instanceof AgentEvent.RoundStart).hasSize(2);
        assertThat(events).filteredOn(e -> e instanceof AgentEvent.Complete).hasSize(1);
    }

    // AC6: event completeness
    @Test
    void shouldEmitAllEventTypes_Ac6() {
        ToolRegistry.register(new SuccessTool("read_file"));
        var iter1 = mockIter(
            new StreamEvent.ToolCallStart("c1", "read_file"),
            new StreamEvent.ToolCallDelta("c1", "{}"),
            new StreamEvent.ToolCallEnd("c1", "read_file", Map.of()),
            new StreamEvent.Usage(100, 50),
            new StreamEvent.StreamComplete());
        var iter2 = mockIter(new StreamEvent.ContentDelta("ok"), new StreamEvent.StreamComplete());
        when(provider.streamChat(anyList(), any(), anyList()))
            .thenReturn(iter1).thenReturn(iter2);
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();
        loop.run("hi", events::add);
        Set<Class<?>> types = new HashSet<>();
        for (var e : events) types.add(e.getClass());
        assertThat(types).contains(
            AgentEvent.RoundStart.class, AgentEvent.Content.class,
            AgentEvent.ToolCallStart.class, AgentEvent.ToolCallEnd.class,
            AgentEvent.ToolResultReady.class, AgentEvent.Usage.class,
            AgentEvent.RoundEnd.class, AgentEvent.Complete.class);
    }

    // AC11: token accumulation across rounds
    @Test
    void shouldAccumulateTokensAcrossRounds_Ac11() {
        ToolRegistry.register(new SuccessTool("read_file"));
        var iter1 = mockIter(
            new StreamEvent.ToolCallStart("c1", "read_file"),
            new StreamEvent.ToolCallDelta("c1", "{}"),
            new StreamEvent.ToolCallEnd("c1", "read_file", Map.of()),
            new StreamEvent.Usage(100, 50),
            new StreamEvent.StreamComplete());
        var iter2 = mockIter(
            new StreamEvent.ContentDelta("done"),
            new StreamEvent.Usage(200, 80),
            new StreamEvent.StreamComplete());
        when(provider.streamChat(anyList(), any(), anyList()))
            .thenReturn(iter1).thenReturn(iter2);
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();
        loop.run("hi", events::add);
        var usageEvents = events.stream().filter(e -> e instanceof AgentEvent.Usage).toList();
        var lastUsage = (AgentEvent.Usage) usageEvents.get(usageEvents.size() - 1);
        assertThat(lastUsage.inputTokens()).isEqualTo(300); // 100+200
        assertThat(lastUsage.outputTokens()).isEqualTo(130); // 50+80
    }

    // AC12: round progress
    @Test
    void shouldEmitRoundProgress_Ac12() {
        ToolRegistry.register(new SuccessTool("read_file"));
        var iter1 = mockIter(
            new StreamEvent.ToolCallStart("c1", "read_file"),
            new StreamEvent.ToolCallDelta("c1", "{}"),
            new StreamEvent.ToolCallEnd("c1", "read_file", Map.of()),
            new StreamEvent.StreamComplete());
        var iter2 = mockIter(
            new StreamEvent.ToolCallStart("c2", "read_file"),
            new StreamEvent.ToolCallDelta("c2", "{}"),
            new StreamEvent.ToolCallEnd("c2", "read_file", Map.of()),
            new StreamEvent.StreamComplete());
        var iter3 = mockIter(
            new StreamEvent.ContentDelta("done"),
            new StreamEvent.StreamComplete());
        when(provider.streamChat(anyList(), any(), anyList()))
            .thenReturn(iter1).thenReturn(iter2).thenReturn(iter3);
        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();
        loop.run("hi", events::add);
        var roundStarts = events.stream()
            .filter(e -> e instanceof AgentEvent.RoundStart)
            .map(e -> ((AgentEvent.RoundStart) e).round())
            .toList();
        assertThat(roundStarts).containsExactly(1, 2, 3);
    }

    // AC9 + AC10: cancel during tool execution, history stays legal
    @Test
    void shouldKeepHistoryLegalAfterCancel_Ac9_Ac10() throws Exception {
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        ToolRegistry.register(new Tool() {
            @Override public String name() { return "read_file"; }
            @Override public String description() { return "slow"; }
            @Override public ToolParameterSchema parameters() {
                return new ToolParameterSchema("object", Map.of(), List.of()); }
            @Override public ToolResult execute(Map<String, Object> p) {
                started.countDown();
                try { release.await(10, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return ToolResult.success("slow-ok", "");
            }
            @Override public boolean isReadOnly() { return true; }
        });

        var iter1 = mockIter(
            new StreamEvent.ToolCallStart("c1", "read_file"),
            new StreamEvent.ToolCallDelta("c1", "{\"path\":\"a\"}"),
            new StreamEvent.ToolCallEnd("c1", "read_file", Map.of("path", "a")),
            new StreamEvent.StreamComplete());
        when(provider.streamChat(anyList(), any(), anyList())).thenReturn(iter1);

        var loop = configuredLoop(10);
        List<AgentEvent> events = new ArrayList<>();

        // Cancel during execution, independent of the scheduler.
        Thread runThread = new Thread(() -> loop.run("hello", events::add));
        runThread.start();
        try {
            assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            loop.cancel();
        } finally {
            release.countDown();
        }
        runThread.join(5000);
        assertThat(runThread.isAlive()).isFalse();

        // Verify history is legal
        List<Message> history = session.getHistory();
        assertHistoryLegal(history);
        assertThat(events).filteredOn(e -> e instanceof AgentEvent.Stopped).hasSize(1);
        var stopped = (AgentEvent.Stopped) events.stream().filter(e -> e instanceof AgentEvent.Stopped).findFirst().get();
        assertThat(stopped.reason()).isEqualTo(AgentEvent.StopReason.USER_CANCELLED);
    }

    private void assertHistoryLegal(List<Message> history) {
        for (int i = 0; i < history.size(); i++) {
            Message msg = history.get(i);
            if (i > 0) {
                assertThat(msg.role()).isNotEqualTo(history.get(i - 1).role());
            }
            if (!msg.toolCalls().isEmpty()) {
                int toolCount = msg.toolCalls().size();
                int following = 0;
                for (int j = i + 1; j < history.size() && history.get(j).role() == Role.TOOL; j++) following++;
                assertThat(following).isEqualTo(toolCount);
            }
        }
    }

    // Helper tool that always succeeds
    static class SuccessTool implements Tool {
        private final String n;
        SuccessTool(String n) { this.n = n; }
        @Override public String name() { return n; }
        @Override public String description() { return "test"; }
        @Override public ToolParameterSchema parameters() {
            return new ToolParameterSchema("object", Map.of(), List.of());
        }
        @Override public ToolResult execute(Map<String, Object> p) {
            return ToolResult.success("ok", "content");
        }
        @Override public boolean isReadOnly() { return true; }
    }
}
