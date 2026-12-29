package com.lavendercode.chat.terminal;

import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.anthropic.AnthropicProvider;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.openai.OpenAIProvider;
import com.lavendercode.core.provider.LlmProvider;
import com.lavendercode.core.provider.Message;
import com.lavendercode.core.provider.StreamEvent;
import com.lavendercode.core.subagent.SubAgentLoopRunner;
import com.lavendercode.core.task.BackgroundTask;
import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.task.TaskNotificationFormatter;
import com.lavendercode.core.task.TaskFailure;
import com.lavendercode.core.task.TaskStatus;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolResult;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class ModelStopTest {
    @TempDir Path root;

    private static MockResponse sse(String data) {
        return new MockResponse().setBody(data).setHeader("Content-Type", "text/event-stream");
    }

    private static String frames(String protocol, String reason, int input) {
        if ("openai".equals(protocol)) return """
            data: {"choices":[{"delta":{"content":"answer"},"finish_reason":null}]}

            data: {"choices":[{"delta":{},"finish_reason":"%s"}]}

            data: {"choices":[],"usage":{"prompt_tokens":%d,"completion_tokens":2}}

            data: [DONE]

            """.formatted(reason, input);
        return """
            data: {"type":"message_start","message":{"usage":{"input_tokens":%d}}}

            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"answer"}}

            data: {"type":"message_delta","delta":{"stop_reason":"%s"},"usage":{"output_tokens":2}}

            data: {"type":"message_stop"}

            """.formatted(input, reason);
    }

    private static LlmConfig config(MockWebServer http, String protocol) {
        return new LlmConfig(List.of(ProviderConfig.of("test", protocol, "offline",
            http.url("/").toString(), "placeholder", null)), null);
    }

    @ParameterizedTest
    @CsvSource({
        "openai, stop, COMPLETED", "openai, length, TRUNCATED", "openai, content_filter, FILTERED",
        "openai, unknown_future_reason, INCOMPLETE", "anthropic, end_turn, COMPLETED",
        "anthropic, stop_sequence, COMPLETED", "anthropic, max_tokens, TRUNCATED",
        "anthropic, model_context_window_exceeded, TRUNCATED", "anthropic, refusal, FILTERED",
        "anthropic, pause_turn, INCOMPLETE", "openai, tool_calls, INCOMPLETE",
        "anthropic, tool_use, INCOMPLETE"
    })
    void terminalStatusAndUsageSurviveBothLoops(String protocol, String reason, String expected) throws Exception {
        try (var http = new MockWebServer();
             LlmProvider provider = protocol.equals("openai") ? new OpenAIProvider() : new AnthropicProvider()) {
            String body = frames(protocol, reason, 11);
            http.enqueue(sse(body));
            http.enqueue(sse(body));
            http.start();
            var cfg = config(http, protocol);
            var session = new InMemorySessionManager();
            var progress = new TaskProgress(root, "question", root);
            progress.begin(false);
            var usage = new TokenAccumulator();
            var events = new ArrayList<AgentEvent>();
            var loop = new ReActLoop(provider, session, null, usage, 3, 2, null);
            loop.setTaskProgress(progress);
            loop.setConfig(cfg, List.of());
            loop.run("question", events::add);
            var manager = new TaskManager();
            var done = new CompletableFuture<BackgroundTask>();
            manager.subscribeDone(done::complete);
            var runner = new SubAgentLoopRunner(provider, cfg, (calls, flag) -> List.of(), 3);
            manager.launch(() -> runner.runToCompletion(new InMemorySessionManager(), List.of(),
                "question", new AtomicBoolean()), "worker");
            var result = done.get(10, TimeUnit.SECONDS);
            assertThat(http.getRequestCount()).isEqualTo(2);
            assertThat(usage.getTotal()).isEqualTo(13);
            assertThat(result.status().name()).isEqualTo(expected);
            boolean success = "COMPLETED".equals(expected);
            assertThat(progress.finished()).isEqualTo(success);
            var saved = TaskProgress.load(root);
            assertThat(saved.finished()).isEqualTo(success);
            if (success) {
                assertThat(events.getLast()).isInstanceOf(AgentEvent.Complete.class);
                assertThat(result.result()).isEqualTo("answer");
            } else {
                assertThat(result.result()).isNull();
                assertThat(TaskNotificationFormatter.format(result)).doesNotContain("completed", "answer");
                assertThat(events.getLast()).isInstanceOfSatisfying(AgentEvent.Stopped.class, stopped -> {
                    assertThat(stopped.reason().name()).isEqualTo("MODEL_" + expected);
                    assertThat(saved.resumeNotice()).contains(stopped.message());
                });
                if ("TRUNCATED".equals(expected)) {
                    assertThat(session.getHistory()).extracting(Message::content).contains("answer");
                } else if ("FILTERED".equals(expected)) {
                    assertThat(session.getHistory()).extracting(Message::content).doesNotContain("answer");
                }
            }
        }
    }

    @Test
    void interleavedAnthropicStreamsDoNotShareCountersOrStopReasons() throws Exception {
        try (var http = new MockWebServer(); var provider = new AnthropicProvider()) {
            http.enqueue(sse(frames("anthropic", "max_tokens", 11)));
            http.enqueue(sse(frames("anthropic", "end_turn", 77)));
            http.start();
            var cfg = config(http, "anthropic");
            try (var first = provider.streamChat(List.of(), cfg);
                 var second = provider.streamChat(List.of(), cfg)) {
                assertThat(first.next()).isInstanceOf(StreamEvent.ContentDelta.class);
                assertThat(second.next()).isInstanceOf(StreamEvent.ContentDelta.class);
                assertThat(first.next()).isEqualTo(new StreamEvent.Usage(11, 2));
                assertThat(second.next()).isEqualTo(new StreamEvent.Usage(77, 2));
                assertThat(second.next()).isInstanceOf(StreamEvent.StreamComplete.class);
                assertThat(first.next()).isInstanceOf(StreamEvent.StreamError.class);
            }
        }
    }

    @Test
    void truncatedOpenAiToolDoesNotSwallowUsageOrReturnExecutableArguments() throws Exception {
        try (var http = new MockWebServer(); var provider = new OpenAIProvider()) {
            http.enqueue(sse("""
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call","function":{"name":"write_file","arguments":"{"}}]},"finish_reason":"length"}],"usage":{"prompt_tokens":8,"completion_tokens":4}}

                data: [DONE]

                """));
            http.start();
            var iter = provider.streamChat(List.of(), config(http, "openai"));
            var result = new RoundCollector(e -> {}).consume(iter, new AtomicBoolean());
            assertThat(result.hasError()).isTrue();
            assertThat(result.toolCalls()).isEmpty();
            assertThat(result.inputTokens() + result.outputTokens()).isEqualTo(12);
        }
    }

    @Test
    void malformedAnthropicArgumentsDoNotBecomeAnEmptyCallAndUsageIsPreserved() throws Exception {
        try (var http = new MockWebServer(); var provider = new AnthropicProvider()) {
            http.enqueue(sse("""
                data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"call","name":"write_file"}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{}{"}}

                data: {"type":"content_block_stop","index":0}

                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":10}}

                data: {"type":"message_stop"}

                """));
            http.start();
            var result = new RoundCollector(e -> {}).consume(
                provider.streamChat(List.of(), config(http, "anthropic")), new AtomicBoolean());
            assertThat(result.hasError()).isTrue();
            assertThat(result.failure().outputStop()).isEqualTo(StreamEvent.OutputStop.INCOMPLETE);
            assertThat(result.toolCalls()).isEmpty();
            assertThat(result.outputTokens()).isEqualTo(10);
        }
    }

    @Test
    void validEmptyAnthropicToolCallStillWorks() throws Exception {
        try (var http = new MockWebServer(); var provider = new AnthropicProvider()) {
            http.enqueue(sse("""
                data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"call","name":"TaskList","input":{}}}

                data: {"type":"content_block_stop","index":0}

                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"}}

                data: {"type":"message_stop"}

                """));
            http.start();
            var result = new RoundCollector(e -> {}).consume(
                provider.streamChat(List.of(), config(http, "anthropic")), new AtomicBoolean());
            assertThat(result.hasError()).isFalse();
            assertThat(result.toolCalls()).singleElement().satisfies(call -> {
                assertThat(call.parameters()).isEmpty();
                assertThat(call.parseError()).isNull();
            });
        }
    }

    @ParameterizedTest
    @CsvSource({"TRUNCATED, SUBAGENT_TRUNCATED", "FILTERED, SUBAGENT_FILTERED", "INCOMPLETE, SUBAGENT_INCOMPLETE"})
    void inlineFailureRetainsReasonAndRequiresReview(TaskStatus status, String category) {
        var failure = new TaskFailure(status, "incomplete");
        assertThat(failure.toolCategory()).isEqualTo(category);
        assertThat(ToolResult.error(category, "stopped", "").requiresReview(new ToolCall("id", "Agent", Map.of())))
            .isTrue();
    }

    @Test
    void completeToolBlockFollowedByTruncationIsNotDispatched() throws Exception {
        try (var http = new MockWebServer(); var provider = new AnthropicProvider()) {
            http.enqueue(sse("""
                data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"call","name":"write_file"}}

                data: {"type":"content_block_stop","index":0}

                data: {"type":"message_delta","delta":{"stop_reason":"max_tokens"}}

                data: {"type":"message_stop"}

                """));
            http.start();
            var result = new RoundCollector(e -> {}).consume(
                provider.streamChat(List.of(), config(http, "anthropic")), new AtomicBoolean());
            assertThat(result.hasError()).isTrue();
            assertThat(result.toolCalls()).isEmpty();
        }
    }
}
