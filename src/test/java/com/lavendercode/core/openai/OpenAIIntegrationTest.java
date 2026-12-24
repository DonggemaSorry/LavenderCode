package com.lavendercode.core.openai;

import com.lavendercode.core.config.*;
import com.lavendercode.core.provider.*;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import com.lavendercode.chat.terminal.RoundCollector;
import com.lavendercode.core.prompt.PromptContext;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolRegistry;
import com.lavendercode.core.tool.ReadFileTool;
import com.lavendercode.chat.terminal.ReActLoop;
import com.lavendercode.chat.terminal.BatchingToolExecutor;
import com.lavendercode.chat.terminal.TokenAccumulator;
import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.permission.PermissionOutcome;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class OpenAIIntegrationTest {

    private MockWebServer mockServer;
    private OpenAIProvider provider;
    private LlmConfig config;
    private List<Message> history;

    @BeforeEach
    void setUp() throws Exception {
        mockServer = new MockWebServer();
        mockServer.start();
        String baseUrl = mockServer.url("/").toString();
        baseUrl = baseUrl.substring(0, baseUrl.length() - 1);

        provider = new OpenAIProvider();
        config = new LlmConfig(
            List.of(ProviderConfig.of("openai", "openai", "gpt-4o", baseUrl, "test-key", null)),
            new Options(1024, null)
        );
        history = List.of(new Message(Role.USER, "Hello"));
    }

    @AfterEach
    void tearDown() throws Exception {
        provider.close();
        mockServer.shutdown();
    }

    private void stream(String frames) {
        mockServer.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(frames.replace("\n", "\n\n")));
    }

    @Test
    void deliversEveryToolFragmentIncludingStartAndFinishFramesInIndexOrder() {
        stream("""
            data: {"choices":[{"delta":{"content":"pre","tool_calls":[{"index":1,"id":"b","function":{"name":"TaskList","arguments":"{}"}},{"index":0,"id":"a","function":{"name":"read_file","arguments":"{\\"path\\":\\""}}]}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"A.java\\"}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":17,"completion_tokens":6}}
            data: [DONE]
            """);
        var round = new RoundCollector(event -> {}).consume(provider.streamChat(history, config, List.of(),
            new PromptContext("system", "env", List.of())), new AtomicBoolean());
        assertThat(round.error()).isNull();
        assertThat(round.fullText()).isEqualTo("pre");
        assertThat(round.toolCalls()).containsExactly(
            new ToolCall("a", "read_file", Map.of("path","A.java")),
            new ToolCall("b", "TaskList", Map.of()));
        assertThat(round.inputTokens()).isEqualTo(17);
        assertThat(round.outputTokens()).isEqualTo(6);
    }

    @Test
    void returnsBothResultsToProviderWithTheirMatchingIds(@TempDir Path work) throws Exception {
        Files.writeString(work.resolve("one.txt"), "first-file");
        Files.writeString(work.resolve("two.txt"), "second-file");
        stream("""
            data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"b","function":{"name":"read_file","arguments":"{\\"path\\":\\"two.txt\\"}"}},{"index":0,"id":"a","function":{"name":"read_file","arguments":"{\\"path\\":\\"one.txt\\"}"}}]},"finish_reason":"tool_calls"}]}
            data: [DONE]
            """);
        stream("""
            data: {"choices":[{"delta":{"content":"read both"},"finish_reason":"stop"}]}
            data: [DONE]
            """);
        ToolRegistry.clear();
        try {
            ToolRegistry.register(new ReadFileTool(10));
            var executor = new BatchingToolExecutor(5, 5, (ctx, flag) -> PermissionOutcome.allow(), work);
            var loop = new ReActLoop(provider, new InMemorySessionManager(), executor,
                new TokenAccumulator(), 3, 2, null);
            loop.setConfig(config, ToolRegistry.export());
            loop.run("read both", event -> {});
            assertThat(mockServer.getRequestCount()).isEqualTo(2);
            mockServer.takeRequest(2, TimeUnit.SECONDS);
            var reply = mockServer.takeRequest(2, TimeUnit.SECONDS);
            assertThat(reply).isNotNull();
            var messages = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(reply.getBody().readUtf8()).get("messages");
            int first = messages.size() - 2;
            assertThat(messages.get(first - 1).get("tool_calls").size()).isEqualTo(2);
            assertThat(messages.get(first).path("tool_call_id").asText()).isEqualTo("a");
            assertThat(messages.get(first).path("content").asText()).contains("first-file");
            assertThat(messages.get(first + 1).path("tool_call_id").asText()).isEqualTo("b");
            assertThat(messages.get(first + 1).path("content").asText()).contains("second-file");
        } finally {
            ToolRegistry.clear();
        }
    }

    @Test
    void isolatesInterleavedRequestsOnTheSameProvider() {
        String frames = """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"ID","function":{"name":"TaskList"}}]}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{}"}}]}}]}
            data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}
            data: [DONE]
            """;
        stream(frames.replace("ID", "left"));
        stream(frames.replace("ID", "right"));
        try (var left = provider.streamChat(history, config); var right = provider.streamChat(history, config)) {
            assertThat(left.next()).isEqualTo(new StreamEvent.ToolCallStart("left", "TaskList"));
            assertThat(right.next()).isEqualTo(new StreamEvent.ToolCallStart("right", "TaskList"));
            for (var entry : Map.of("left", left, "right", right).entrySet()) {
                var iter = entry.getValue();
                assertThat(iter.next()).isEqualTo(new StreamEvent.ToolCallDelta(entry.getKey(), "{}"));
                assertThat(iter.next()).isEqualTo(new StreamEvent.ToolCallEnd(entry.getKey(), "TaskList", Map.of()));
                assertThat(iter.next()).isInstanceOf(StreamEvent.StreamComplete.class);
                assertThat(iter.hasNext()).isFalse();
            }
        }
    }

    @Test
    void refusesTruncatedCallsInsteadOfMarkingTheTaskComplete() {
        stream("""
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"TaskStop","arguments":"{"}}]}}]}
            data: [DONE]
            """);
        var round = new RoundCollector(event -> {}).consume(provider.streamChat(history, config), new AtomicBoolean());
        assertThat(round.hasError()).isTrue();
        assertThat(round.toolCalls()).isEmpty();
    }

    @Test
    void drainsAllCallsAndPreservesUsageOnSeparateFrame() {
        stream("""
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"TaskList","arguments":"{}"}},{"index":1,"id":"b","function":{"name":"TaskList","arguments":"{}"}}]}}]}
            data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}
            data: {"choices":[],"usage":{"prompt_tokens":21,"completion_tokens":9,"prompt_tokens_details":{"cached_tokens":10}}}
            data: [DONE]
            """);
        try (var iter = provider.streamChat(history,config)) {
            var events = new ArrayList<StreamEvent>();
            iter.forEachRemaining(events::add);
            assertThat(events).containsExactly(
                new StreamEvent.ToolCallStart("a", "TaskList"), new StreamEvent.ToolCallDelta("a", "{}"),
                new StreamEvent.ToolCallStart("b", "TaskList"), new StreamEvent.ToolCallDelta("b", "{}"),
                new StreamEvent.ToolCallEnd("a", "TaskList", Map.of()),
                new StreamEvent.ToolCallEnd("b", "TaskList", Map.of()),
                new StreamEvent.Usage(21, 9, 0, 10), new StreamEvent.StreamComplete());
        }
    }

    @Test
    void rejectsTheEntireBatchWhenAnotherCallHasInvalidArgumentsOrIdentifiers() {
        for (var second : List.of(
            "{\"index\":1,\"id\":\"b\",\"function\":{\"name\":\"TaskList\",\"arguments\":\"{}{}\"}}",
            "{\"index\":1,\"id\":\"a\",\"function\":{\"name\":\"TaskList\",\"arguments\":\"{}\"}}",
            "{\"index\":1,\"id\":42,\"function\":{\"name\":\"TaskList\",\"arguments\":\"{}\"}}",
            "{\"index\":1,\"id\":\"b\",\"function\":{\"name\":true,\"arguments\":\"{}\"}}")) {
            stream("""
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"TaskList","arguments":"{}"}},%s]},"finish_reason":"tool_calls"}]}
                data: [DONE]
                """.formatted(second));
            var events = new ArrayList<StreamEvent>();
            try (var iter = provider.streamChat(history, config)) {
                iter.forEachRemaining(events::add);
            }
            assertThat(events).as(second).noneMatch(StreamEvent.ToolCallEnd.class::isInstance);
            assertThat(events.getLast()).isInstanceOf(StreamEvent.StreamError.class);
        }
    }

    @Test
    void eofWithoutFinishReasonDoesNotCommitEvenACompleteArgumentObject() {
        stream("""
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"TaskList","arguments":"{}"}}]}}]}
            """);
        var round = new RoundCollector(event -> {}).consume(provider.streamChat(history, config), new AtomicBoolean());
        assertThat(round.hasError()).isTrue();
        assertThat(round.toolCalls()).isEmpty();
    }

    @Test
    void shouldHandleFullStreamingResponse() {
        String sseBody =
            "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\n" +
            "data: {\"id\":\"2\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"delta\":{\"content\":\" there!\"}}]}\n\n" +
            "data: [DONE]\n\n";
        mockServer.enqueue(new MockResponse()
            .setBody(sseBody)
            .setHeader("Content-Type", "text/event-stream"));

        StreamEventIterator iterator = provider.streamChat(history, config);
        List<StreamEvent> events = new ArrayList<>();
        while (iterator.hasNext()) {
            events.add(iterator.next());
        }
        iterator.close();

        List<StreamEvent.ContentDelta> deltas = events.stream()
            .filter(e -> e instanceof StreamEvent.ContentDelta)
            .map(e -> (StreamEvent.ContentDelta) e)
            .toList();
        assertThat(deltas).hasSize(2);
        assertThat(deltas.get(0).text()).isEqualTo("Hello");
        assertThat(deltas.get(1).text()).isEqualTo(" there!");
    }

    @Test
    void shouldHandleStreamDisconnect() {
        String sseBody =
            "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"delta\":{\"content\":\"Partial\"}}]}\n\n";
        mockServer.enqueue(new MockResponse()
            .setBody(sseBody)
            .setHeader("Content-Type", "text/event-stream"));

        StreamEventIterator iterator = provider.streamChat(history, config);
        List<StreamEvent> events = new ArrayList<>();
        while (iterator.hasNext()) {
            events.add(iterator.next());
        }
        iterator.close();

        assertThat(events).isNotEmpty();
        assertThat(events.get(0)).isInstanceOf(StreamEvent.ContentDelta.class);
    }

    @Test
    void shouldHandleRateLimit429() {
        mockServer.enqueue(new MockResponse()
            .setResponseCode(429)
            .setBody("{\"error\":{\"message\":\"Rate limit exceeded\"}}")
            .addHeader("Retry-After", "30"));

        StreamEventIterator iterator = provider.streamChat(history, config);
        List<StreamEvent> events = new ArrayList<>();
        while (iterator.hasNext()) {
            events.add(iterator.next());
        }
        iterator.close();

        assertThat(events).hasSize(1);
        assertThat(events.get(0)).isInstanceOf(StreamEvent.StreamError.class);
        StreamEvent.StreamError error = (StreamEvent.StreamError) events.get(0);
        assertThat(error.statusCode()).isEqualTo(429);
    }

    @Test
    void shouldHandleMalformedJsonInSse() {
        String sseBody =
            "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"delta\":{\"content\":\"Good\"}}]}\n\n" +
            "data: {invalid json}}\n\n" +
            "data: [DONE]\n\n";
        mockServer.enqueue(new MockResponse()
            .setBody(sseBody)
            .setHeader("Content-Type", "text/event-stream"));

        StreamEventIterator iterator = provider.streamChat(history, config);
        List<StreamEvent> events = new ArrayList<>();
        while (iterator.hasNext()) {
            events.add(iterator.next());
        }
        iterator.close();

        assertThat(events).anyMatch(e -> e instanceof StreamEvent.ContentDelta);
        assertThat(events).anyMatch(e -> e instanceof StreamEvent.StreamError);
    }

    @Test
    void shouldHandleConnectionRefused() throws Exception {
        mockServer.shutdown();

        StreamEventIterator iterator = provider.streamChat(history, config);
        assertThat(iterator.hasNext()).isTrue();
        StreamEvent event = iterator.next();
        assertThat(event).isInstanceOf(StreamEvent.StreamError.class);
        assertThat(((StreamEvent.StreamError) event).message()).contains("Connection");
        iterator.close();
    }
}
