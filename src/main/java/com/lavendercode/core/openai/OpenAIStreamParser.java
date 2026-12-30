package com.lavendercode.core.openai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import com.lavendercode.core.provider.StreamEvent;
import com.lavendercode.core.sse.SseStreamEventIterator;
import java.util.*;
import java.util.function.Consumer;

/** Each HTTP response owns its indices. A single frame can carry several deltas, a finish and usage. */
final class OpenAIStreamParser implements SseStreamEventIterator.FrameParser {
    private static final ObjectMapper JSON = new ObjectMapper()
        .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private record Call(String id, String name, StringBuilder arguments) {}
    private final Map<Integer, Call> calls = new TreeMap<>();
    private final Set<String> ids = new HashSet<>();
    private StreamEvent.OutputStop outputStop;

    @Override
    public void parse(String data, Consumer<StreamEvent> emit) {
        if ("[DONE]".equals(data.trim())) {
            if (outputStop == null && calls.isEmpty()) emit.accept(new StreamEvent.StreamComplete());
            else endOfInput(emit);
            return;
        }
        try {
            JsonNode node = JSON.readTree(data);
            if (node.hasNonNull("error")) {
                JsonNode error = node.get("error");
                String message = error.isTextual() ? error.asText()
                    : error.path("message").asText("OpenAI stream error");
                int status = "rate_limit_exceeded".equals(error.path("code").asText()) ? 429 : 0;
                emit.accept(new StreamEvent.StreamError(message, status));
                return;
            }
            JsonNode choice = node.path("choices").path(0);
            JsonNode delta = choice.path("delta");
            // The usage frame can follow finish_reason. Defer the terminal error until [DONE].
            if (!delta.path("refusal").asText("").isBlank()) outputStop = StreamEvent.OutputStop.FILTERED;
            if (choice.hasNonNull("finish_reason") && outputStop == null) {
                outputStop = switch (choice.get("finish_reason").asText()) {
                    case "stop", "tool_calls" -> null;
                    case "length" -> StreamEvent.OutputStop.TRUNCATED;
                    case "content_filter" -> StreamEvent.OutputStop.FILTERED;
                    default -> StreamEvent.OutputStop.INCOMPLETE;
                };
            }
            String text = delta.path("content").asText("");
            if (!text.isEmpty()) emit.accept(new StreamEvent.ContentDelta(text));
            if (outputStop == null && delta.hasNonNull("tool_calls")) {
                if (!delta.get("tool_calls").isArray()) throw new IllegalArgumentException("Expected tool_calls array");
                for (JsonNode part : delta.get("tool_calls")) acceptPart(part, emit);
            }
            if (outputStop == null && choice.hasNonNull("finish_reason")) {
                boolean expectsTools = "tool_calls".equals(choice.get("finish_reason").asText());
                boolean hasTools = !calls.isEmpty();
                if (expectsTools != hasTools) outputStop = StreamEvent.OutputStop.INCOMPLETE;
                else if (expectsTools) finishCalls(emit);
            }
            JsonNode usage = node.path("usage");
            JsonNode input = usage.path("prompt_tokens");
            JsonNode output = usage.path("completion_tokens");
            if (validCount(input) && validCount(output)) {
                JsonNode hits = usage.path("prompt_tokens_details").path("cached_tokens");
                if (hits.isMissingNode() || hits.isNull()) hits = usage.path("prompt_cache_hit_tokens");
                emit.accept(validCount(hits)
                    ? new StreamEvent.Usage(input.intValue(), output.intValue(), 0, hits.intValue())
                    : new StreamEvent.Usage(input.intValue(), output.intValue()));
            }
        } catch (JsonProcessingException | IllegalArgumentException e) {
            emit.accept(new StreamEvent.StreamError("Failed to parse OpenAI stream: " + e.getMessage(), 0));
        }
    }

    private void acceptPart(JsonNode part, Consumer<StreamEvent> emit) {
        JsonNode indexNode = part.path("index");
        if (!indexNode.isIntegralNumber() || !indexNode.canConvertToInt() || indexNode.asInt() < 0)
            throw new IllegalArgumentException("Invalid tool call index");
        int index = indexNode.asInt();
        JsonNode function = part.path("function");
        if (!function.isObject() || (function.hasNonNull("name") && !function.get("name").isTextual())
                || (part.hasNonNull("id") && !part.get("id").isTextual())) {
            throw new IllegalArgumentException("Invalid tool call identity");
        }
        String name = function.path("name").asText("");
        String id = part.path("id").asText("");
        Call call = calls.get(index);
        if (call == null) {
            if (name.isBlank()) throw new IllegalArgumentException("Missing tool name");
            if (id.isBlank()) id = "call_" + index;
            if (!ids.add(id)) throw new IllegalArgumentException("Duplicate tool call id");
            call = new Call(id, name, new StringBuilder());
            calls.put(index, call);
            emit.accept(new StreamEvent.ToolCallStart(id, name));
        } else if ((!id.isEmpty() && !call.id().equals(id)) || (!name.isEmpty() && !call.name().equals(name))) {
            throw new IllegalArgumentException("Conflicting tool call index");
        }
        if (function.hasNonNull("arguments")) {
            JsonNode args = function.get("arguments");
            if (!args.isTextual()) throw new IllegalArgumentException("Expected argument string");
            if (!args.textValue().isEmpty()) {
                call.arguments().append(args.textValue());
                emit.accept(new StreamEvent.ToolCallDelta(call.id(), args.textValue()));
            }
        }
    }

    private void finishCalls(Consumer<StreamEvent> emit) throws JsonProcessingException {
        // Validate the entire batch before exposing any completed action.
        List<StreamEvent> completed = new ArrayList<>();
        for (Call call : calls.values()) {
            Map<String,Object> params = JSON.readValue(call.arguments().toString(), new TypeReference<>() {});
            if (params == null) throw new IllegalArgumentException("Expected tool arguments object");
            completed.add(new StreamEvent.ToolCallEnd(call.id(), call.name(), params));
        }
        calls.clear();
        completed.forEach(emit);
    }

    @Override
    public void endOfInput(Consumer<StreamEvent> emit) {
        if (outputStop != null) emit.accept(outputStop.error());
        else if (!calls.isEmpty()) emit.accept(new StreamEvent.StreamError("Incomplete OpenAI tool call stream", 0));
    }

    private static boolean validCount(JsonNode count) {
        return count.isIntegralNumber() && count.canConvertToInt() && count.intValue() >= 0;
    }
}
