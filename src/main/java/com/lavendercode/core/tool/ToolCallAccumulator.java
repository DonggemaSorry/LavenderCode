package com.lavendercode.core.tool;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

/**
 * Accumulates streaming JSON parameter fragments by toolCallId, producing complete ToolCall objects.
 * Usage:
 *   accumulator.start("toolu_01", "read_file");
 *   accumulator.append("toolu_01", "{\"path\":\"/");
 *   accumulator.append("toolu_01", "config.yaml\"}");
 *   ToolCall call = accumulator.complete("toolu_01");
 */
public class ToolCallAccumulator {
    private static final ObjectMapper mapper = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private final Set<String> completed = new HashSet<>();
    private boolean invalid;

    private final Map<String, Accum> accumulators = new LinkedHashMap<>();

    public void start(String toolCallId, String toolName) {
        if (toolCallId == null || toolCallId.isBlank() || toolName == null || toolName.isBlank()
                || completed.contains(toolCallId) || accumulators.containsKey(toolCallId)) {
            invalid = true;
            return;
        }
        accumulators.put(toolCallId, new Accum(toolCallId, toolName));
    }

    public void append(String toolCallId, String jsonFragment) {
        Accum acc = accumulators.get(toolCallId);
        if (acc != null) {
            acc.jsonBuffer.append(jsonFragment);
        } else {
            invalid = true;
        }
    }

    public ToolCall complete(String toolCallId) {
        Accum acc = accumulators.remove(toolCallId);
        if (acc == null) return null;
        try {
            Map<String, Object> params = mapper.readValue(
                acc.jsonBuffer.toString(),
                new TypeReference<Map<String, Object>>() {}
            );
            return new ToolCall(acc.toolCallId, acc.toolName, params);
        } catch (Exception e) {
            return new ToolCall(acc.toolCallId, acc.toolName, Map.of())
                .withParseError(e.getMessage());
        }
    }

    /** Some providers deliver an entire call as one event. Both forms share the same ID checks. */
    public ToolCall finishCall(String id, String name, Map<String, Object> parameters) {
        var pending = accumulators.get(id);
        ToolCall call;
        if (pending == null || pending.jsonBuffer.isEmpty()) {
            if (pending != null && !pending.toolName.equals(name)) invalid = true;
            accumulators.remove(id);
            call = new ToolCall(id, name, parameters);
        } else {
            call = complete(id);
            if (parameters != null && !parameters.isEmpty() && !parameters.equals(call.parameters())) invalid = true;
        }
        if (id == null || id.isBlank() || name == null || name.isBlank() || !completed.add(id)
                || !name.equals(call.name()) || call.parameters() == null || call.parseError() != null) {
            invalid = true;
        }
        return call;
    }

    public boolean incomplete() {
        return invalid || !accumulators.isEmpty();
    }

    public List<String> pendingIds() {
        return new ArrayList<>(accumulators.keySet());
    }

    public boolean isEmpty() {
        return accumulators.isEmpty();
    }

    public void clear() {
        accumulators.clear();
        invalid = false;
        completed.clear();
    }

    private static class Accum {
        final String toolCallId;
        final String toolName;
        final StringBuilder jsonBuffer = new StringBuilder();
        Accum(String id, String name) { this.toolCallId = id; this.toolName = name; }
    }
}
