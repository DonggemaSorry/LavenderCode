package com.lavendercode.core.anthropic;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lavendercode.core.provider.StreamEvent;
import com.lavendercode.core.sse.SseStreamEventIterator;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** State belongs to one HTTP response, even when a provider is shared by concurrent agents. */
final class AnthropicStreamParser implements SseStreamEventIterator.FrameParser {
    private static final ObjectMapper mapper = new ObjectMapper()
        .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private StreamEvent.OutputStop outputStop;
    private boolean completedTool;
    private boolean invalidTool;

    @Override
    public void parse(String data, Consumer<StreamEvent> emit) {
        StreamEvent event = parseSseEvent(data, emit);
        if (event != null) emit.accept(event);
    }

    @Override
    public void endOfInput(Consumer<StreamEvent> emit) {
        if (outputStop != null) emit.accept(outputStop.error());
    }

    private final Map<Integer, ToolAccum> toolAccumulators = new HashMap<>();
    // A truncated response can still carry a trustworthy output count.
    private int pendingInputTokens;
    private boolean cacheReported;
    private int pendingCacheCreation = 0;
    private int pendingCacheRead = 0;

    private StreamEvent parseSseEvent(String sseData, Consumer<StreamEvent> emit) {
        try {
            JsonNode node = mapper.readTree(sseData);
            String type = node.path("type").asText();

            return switch (type) {
                case "error" -> {
                    JsonNode error = node.path("error");
                    int status = switch (error.path("type").asText()) {
                        case "overloaded_error" -> 529;
                        case "rate_limit_error" -> 429;
                        case "timeout_error" -> 504;
                        default -> 0;
                    };
                    yield new StreamEvent.StreamError(error.path("message").asText("Anthropic stream error"), status);
                }
                case "message_start" -> {
                    JsonNode msg = node.get("message");
                    if (msg != null) {
                        JsonNode usage = msg.get("usage");
                        if (usage != null) {
                            pendingInputTokens = count(usage.path("input_tokens"), 0);
                            pendingCacheCreation = count(usage.path("cache_creation_input_tokens"), 0);
                            pendingCacheRead = count(usage.path("cache_read_input_tokens"), 0);
                            cacheReported = usage.hasNonNull("input_tokens") &&
                                (usage.hasNonNull("cache_creation_input_tokens") || usage.hasNonNull("cache_read_input_tokens"));
                        }
                    }
                    yield null;
                }
                case "message_delta" -> {
                    JsonNode delta = node.path("delta");
                    if (delta.hasNonNull("stop_reason") && outputStop == null) {
                        outputStop = switch (delta.get("stop_reason").asText()) {
                            case "end_turn", "stop_sequence" -> null;
                            case "tool_use" -> completedTool ? null : StreamEvent.OutputStop.INCOMPLETE;
                            case "max_tokens", "model_context_window_exceeded" -> StreamEvent.OutputStop.TRUNCATED;
                            case "refusal" -> StreamEvent.OutputStop.FILTERED;
                            default -> StreamEvent.OutputStop.INCOMPLETE;
                        };
                    }
                    JsonNode usage = node.get("usage");
                    if (usage != null && usage.has("output_tokens")) {
                        int outputTokens = count(usage.get("output_tokens"), -1);
                        long input = (long) pendingInputTokens + pendingCacheCreation + pendingCacheRead;
                        if (pendingInputTokens < 0 || pendingCacheCreation < 0 || pendingCacheRead < 0
                                || input > Integer.MAX_VALUE || outputTokens < 0) yield null;
                        yield new StreamEvent.Usage((int) input, outputTokens,
                            pendingCacheCreation, pendingCacheRead, cacheReported);
                    }
                    yield null;
                }
                case "content_block_start" -> {
                    JsonNode contentBlock = node.get("content_block");
                    if (contentBlock != null && "tool_use".equals(contentBlock.path("type").asText())) {
                        String toolId = contentBlock.path("id").textValue();
                        String toolName = contentBlock.path("name").textValue();
                        int index = count(node.path("index"), 0);
                        var initial = contentBlock.path("input");
                        if (index < 0 || toolId == null || toolId.isBlank() || toolName == null || toolName.isBlank()
                            || (!initial.isMissingNode() && !initial.isObject())) {
                            invalidTool = true;
                            yield null;
                        }
                        if (toolAccumulators.put(index, new ToolAccum(toolId, toolName,
                                initial.isMissingNode() ? "{}" : initial.toString())) != null) invalidTool = true;
                        yield new StreamEvent.ToolCallStart(toolId, toolName);
                    }
                    yield null;
                }
                case "content_block_delta" -> {
                    JsonNode delta = node.path("delta");
                    String deltaType = delta.path("type").asText();
                    if ("text_delta".equals(deltaType)) {
                        yield new StreamEvent.ContentDelta(delta.path("text").asText(""));
                    } else if ("thinking_delta".equals(deltaType)) {
                        yield new StreamEvent.ThinkingDelta(delta.path("thinking").asText(""));
                    } else if ("input_json_delta".equals(deltaType)) {
                        int index = count(node.path("index"), 0);
                        String partialJson = delta.path("partial_json").textValue();
                        ToolAccum tac = toolAccumulators.get(index);
                        if (tac != null && partialJson != null) {
                            tac.jsonBuilder.append(partialJson);
                            yield new StreamEvent.ToolCallDelta(tac.toolId, partialJson);
                        }
                        invalidTool = true;
                        yield null;
                    }
                    yield null;
                }
                case "content_block_stop" -> {
                    int index = count(node.path("index"), 0);
                    ToolAccum acc = toolAccumulators.remove(index);
                    if (acc != null) {
                        try {
                            boolean noDeltas = acc.jsonBuilder.isEmpty();
                            String json = noDeltas ? acc.initial : acc.jsonBuilder.toString();
                            Map<String, Object> params = mapper.readValue(json, new TypeReference<>() {});
                            if (params == null || (!noDeltas && !"{}".equals(acc.initial)
                                    && !params.equals(mapper.readValue(acc.initial, new TypeReference<Map<String, Object>>() {})))) {
                                invalidTool = true;
                                yield null;
                            }
                            if (noDeltas) emit.accept(new StreamEvent.ToolCallDelta(acc.toolId, json));
                            completedTool = true;
                            yield new StreamEvent.ToolCallEnd(acc.toolId, acc.toolName, params);
                        } catch (JsonProcessingException e) {
                            invalidTool = true;
                        }
                    }
                    yield null;
                }
                case "message_stop" -> {
                    if (outputStop != null) yield outputStop.error();
                    if (invalidTool || !toolAccumulators.isEmpty()) yield StreamEvent.OutputStop.INCOMPLETE.error();
                    yield new StreamEvent.StreamComplete();
                }
                default -> null;
            };
        } catch (JsonProcessingException e) {
            return new StreamEvent.StreamError("Failed to parse SSE event: " + e.getMessage(), 0);
        }
    }

    private static class ToolAccum {
        final String toolId;
        final String toolName;
        final String initial;
        final StringBuilder jsonBuilder = new StringBuilder();
        ToolAccum(String toolId, String toolName, String initial) {
            this.toolId = toolId;
            this.toolName = toolName;
            this.initial = initial;
        }
    }

    private static int count(JsonNode node, int missingValue) {
        if (node.isMissingNode() || node.isNull()) return missingValue;
        return node.isIntegralNumber() && node.canConvertToInt() ? node.intValue() : -1;
    }
}
