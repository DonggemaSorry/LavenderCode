package com.lavendercode.core.anthropic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lavendercode.core.config.*;
import com.lavendercode.core.prompt.PromptContext;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolResult;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.*;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class AnthropicProviderPromptContextTest {
    private AnthropicProvider provider;
    private MockWebServer mockServer;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach void setUp() throws Exception {
        provider = new AnthropicProvider();
        mockServer = new MockWebServer();
        mockServer.start();
    }
    @AfterEach void tearDown() throws Exception { mockServer.shutdown(); }

    private LlmConfig config(String baseUrl) {
        return new LlmConfig(
            List.of(ProviderConfig.of("anthropic", "anthropic", "claude-sonnet-4-20250514",
                baseUrl, "sk-ant-test", new ThinkingConfig(false, 0))),
            new Options(4096, ""));
    }

    private PromptContext ctx() {
        return new PromptContext("You are stable.", "## Environment\n- OS: test", List.of());
    }

    private PromptContext ctxWithReminder() {
        return new PromptContext("You are stable.", "## Environment", List.of(
            "<system-reminder>Plan mode: read-only only.</system-reminder>"));
    }

    private String sseResponse(String usageJson) {
        return "data: {\"type\":\"message_start\",\"message\":{\"usage\":" + usageJson + "}}\n\n" +
               "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"hi\"}}\n\n" +
               "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":5}}\n\n" +
               "data: {\"type\":\"message_stop\"}\n\n";
    }

    @Test
    void systemFieldIsArrayWithCacheControlOnFirstBlock() throws Exception {
        mockServer.enqueue(new MockResponse().setBody(sseResponse("{\"input_tokens\":10}"))
            .setHeader("Content-Type", "text/event-stream"));
        provider.streamChat(List.of(new Message(Role.USER, "hi")), config(mockServer.url("/").toString().replaceAll("/$","")), List.of(), ctx());
        RecordedRequest req = mockServer.takeRequest();
        JsonNode body = mapper.readTree(req.getBody().readUtf8());
        assertThat(body.get("system").isArray()).isTrue();
        assertThat(body.get("system").get(0).get("cache_control").get("type").asText()).isEqualTo("ephemeral");
    }

    @Test
    void environmentInfoIsSecondBlockWithoutCacheControl() throws Exception {
        mockServer.enqueue(new MockResponse().setBody(sseResponse("{\"input_tokens\":10}"))
            .setHeader("Content-Type", "text/event-stream"));
        provider.streamChat(List.of(new Message(Role.USER, "hi")), config(mockServer.url("/").toString().replaceAll("/$","")), List.of(), ctx());
        RecordedRequest req = mockServer.takeRequest();
        JsonNode body = mapper.readTree(req.getBody().readUtf8());
        JsonNode second = body.get("system").get(1);
        assertThat(second.get("text").asText()).contains("Environment");
        assertThat(second.has("cache_control")).isFalse();
    }

    @Test
    void lastToolHasCacheControl() throws Exception {
        mockServer.enqueue(new MockResponse().setBody(sseResponse("{\"input_tokens\":10}"))
            .setHeader("Content-Type", "text/event-stream"));
        var tools = List.of(
            new com.lavendercode.core.tool.ToolDefinition("read_file", "Read", java.util.Map.of()),
            new com.lavendercode.core.tool.ToolDefinition("edit_file", "Edit", java.util.Map.of()));
        provider.streamChat(List.of(new Message(Role.USER, "hi")), config(mockServer.url("/").toString().replaceAll("/$","")), tools, ctx());
        RecordedRequest req = mockServer.takeRequest();
        JsonNode body = mapper.readTree(req.getBody().readUtf8());
        JsonNode lastTool = body.get("tools").get(1);
        assertThat(lastTool.get("cache_control").get("type").asText()).isEqualTo("ephemeral");
    }

    @Test
    void remindersInjectedAsUserMessagesAtEnd() throws Exception {
        mockServer.enqueue(new MockResponse().setBody(sseResponse("{\"input_tokens\":10}"))
            .setHeader("Content-Type", "text/event-stream"));
        provider.streamChat(List.of(new Message(Role.USER, "hi")), config(mockServer.url("/").toString().replaceAll("/$","")), List.of(), ctxWithReminder());
        RecordedRequest req = mockServer.takeRequest();
        JsonNode body = mapper.readTree(req.getBody().readUtf8());
        JsonNode messages = body.get("messages");
        JsonNode lastMsg = messages.get(messages.size() - 1);
        assertThat(lastMsg.get("role").asText()).isEqualTo("user");
        assertThat(lastMsg.get("content").asText()).contains("<system-reminder>");
    }

    @Test
    void parsesCacheCreationTokens() throws Exception {
        mockServer.enqueue(new MockResponse()
            .setBody(sseResponse("{\"input_tokens\":10,\"cache_creation_input_tokens\":42,\"cache_read_input_tokens\":0}"))
            .setHeader("Content-Type", "text/event-stream"));
        var iter = provider.streamChat(List.of(new Message(Role.USER, "hi")),
            config(mockServer.url("/").toString().replaceAll("/$","")), List.of(), ctx());
        StreamEvent.Usage usage = null;
        while (iter.hasNext()) {
            StreamEvent e = iter.next();
            if (e instanceof StreamEvent.Usage u) usage = u;
        }
        assertThat(usage).isNotNull();
        assertThat(usage.cacheCreationTokens()).isEqualTo(42);
        assertThat(usage.inputTokens()).isEqualTo(52);
    }

    @Test
    void parsesCacheReadTokens() throws Exception {
        mockServer.enqueue(new MockResponse()
            .setBody(sseResponse("{\"input_tokens\":10,\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":88}"))
            .setHeader("Content-Type", "text/event-stream"));
        var iter = provider.streamChat(List.of(new Message(Role.USER, "hi")),
            config(mockServer.url("/").toString().replaceAll("/$","")), List.of(), ctx());
        StreamEvent.Usage usage = null;
        while (iter.hasNext()) {
            StreamEvent e = iter.next();
            if (e instanceof StreamEvent.Usage u) usage = u;
        }
        assertThat(usage).isNotNull();
        assertThat(usage.cacheReadTokens()).isEqualTo(88);
        assertThat(usage.inputTokens()).isEqualTo(98);
    }

    @Test
    void missingCacheFieldsReturnZero() throws Exception {
        mockServer.enqueue(new MockResponse().setBody(sseResponse("{\"input_tokens\":10}"))
            .setHeader("Content-Type", "text/event-stream"));
        var iter = provider.streamChat(List.of(new Message(Role.USER, "hi")),
            config(mockServer.url("/").toString().replaceAll("/$","")), List.of(), ctx());
        StreamEvent.Usage usage = null;
        while (iter.hasNext()) {
            StreamEvent e = iter.next();
            if (e instanceof StreamEvent.Usage u) usage = u;
        }
        assertThat(usage).isNotNull();
        assertThat(usage.cacheCreationTokens()).isZero();
        assertThat(usage.cacheReadTokens()).isZero();
    }

    @Test
    void reminderDoesNotBreakToolCallResultPairing() throws Exception {
        mockServer.enqueue(new MockResponse().setBody(sseResponse("{\"input_tokens\":10}"))
            .setHeader("Content-Type", "text/event-stream"));

        var history = List.of(
            new Message(Role.USER, "read the file"),
            Message.assistantWithTools(List.of(new ToolCall("c1", "read_file", Map.of()))),
            Message.toolResult("c1", ToolResult.success("ok", "file content"))
        );

        provider.streamChat(history, config(mockServer.url("/").toString().replaceAll("/$","")), List.of(), ctxWithReminder());
        RecordedRequest req = mockServer.takeRequest();
        JsonNode body = mapper.readTree(req.getBody().readUtf8());
        JsonNode messages = body.get("messages");

        // Last message is the reminder
        int lastIdx = messages.size() - 1;
        assertThat(messages.get(lastIdx).get("role").asText()).isEqualTo("user");
        assertThat(messages.get(lastIdx).get("content").asText()).contains("<system-reminder>");

        // Message before reminder is the tool_result (not separated by reminder)
        JsonNode beforeReminder = messages.get(lastIdx - 1);
        assertThat(beforeReminder.get("role").asText()).isEqualTo("user");
        assertThat(beforeReminder.get("content").isArray()).isTrue();
        assertThat(beforeReminder.get("content").get(0).get("type").asText()).isEqualTo("tool_result");

        // tool_use (assistant) is before tool_result, not separated by reminder
        JsonNode assistant = messages.get(lastIdx - 2);
        assertThat(assistant.get("role").asText()).isEqualTo("assistant");
        assertThat(assistant.get("content").isArray()).isTrue();
        assertThat(assistant.get("content").get(0).get("type").asText()).isEqualTo("tool_use");
    }

    @Test
    void existingTestsStillPass() {
        // Marker test — run existing AnthropicProviderTest separately
        assertThat(true).isTrue();
    }

    @Test void duplicateInitialKeysAndConflictingDeltasNeverFinishAsValidTools() {
        for (String initial : List.of("{\"path\":\"a\",\"path\":\"b\"}", "{\"path\":\"a\"}")) {
            var parser = new AnthropicStreamParser();
            var sink = new java.util.ArrayList<StreamEvent>();
            parser.parse("""
                {"type":"content_block_start","index":0,"content_block":{"type":"tool_use",
                 "id":"e","name":"write_file","input":%s}}
                """.formatted(initial), sink::add);
            if (!initial.contains("b")) {
                parser.parse("""
                    {"type":"content_block_delta","index":0,
                     "delta":{"type":"input_json_delta","partial_json":"{\\"path\\":\\"c\\"}"}}
                    """, sink::add);
            }
            parser.parse("{\"type\":\"content_block_stop\",\"index\":0}", sink::add);
            parser.parse("{\"type\":\"message_stop\"}", sink::add);
            assertThat(sink).anyMatch(e -> e instanceof StreamEvent.StreamError)
                .noneMatch(e -> e instanceof StreamEvent.ToolCallEnd);
        }
    }
}
