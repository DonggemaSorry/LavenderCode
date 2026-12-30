package com.lavendercode.core.context;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lavendercode.core.prompt.PromptContext;
import com.lavendercode.core.provider.Message;
import com.lavendercode.core.tool.ToolDefinition;
import java.util.List;

public final class TokenEstimator {
    private static final ObjectMapper JSON = new ObjectMapper();
    private volatile UsageAnchor anchor = new UsageAnchor(0);
    private volatile long anchoredCharCount = 0;

    public void replaceAnchor(int input, int cacheRead, int cacheCreation, int output) {
        this.anchor = new UsageAnchor(bounded((long) input + cacheRead + cacheCreation + output));
    }

    public void resetAnchor() {
        this.anchor = new UsageAnchor(0);
        this.anchoredCharCount = 0;
    }

    public int getAnchorTotal() {
        return anchor.totalTokens();
    }

    public void setAnchoredCharCount(int count) {
        this.anchoredCharCount = count;
    }

    public int estimateMessages(List<Message> history) {
        return estimateRequest(history, 0, 0);
    }

    /** A usage anchor already includes the previous prompt and tools. Only charge new overhead. */
    int estimateRequest(List<Message> history, int overhead, int previousOverhead) {
        long chars = totalChars(history);
        int known = anchor.totalTokens();
        if (known <= 0 || chars < anchoredCharCount) return bounded((long) estimateChars(chars) + overhead);
        return bounded((long) known + estimateChars(chars - anchoredCharCount)
            + Math.max(0, overhead - previousOverhead));
    }

    public static int promptTokens(PromptContext prompt, List<ToolDefinition> tools) {
        long size = 0;
        if (prompt != null) {
            size = weight(prompt.stablePrompt()) + weight(prompt.environmentInfo());
            if (prompt.reminders() != null) {
                for (String reminder : prompt.reminders()) size += weight(reminder);
            }
        }
        if (tools != null && !tools.isEmpty()) {
            try {
                size += weight(JSON.writeValueAsString(tools));
            } catch (JsonProcessingException ex) {
                throw new IllegalArgumentException("无法序列化工具定义", ex);
            }
        }
        return estimateChars(size);
    }

    int estimateUnanchored(List<Message> messages) {
        return estimateChars(totalChars(messages));
    }

    private static int estimateChars(long count) {
        return (int) Math.ceil(count / ContextConstants.ESTIMATE_CHARS_PER_TOKEN);
    }

    public void syncCharCount(List<Message> history) {
        this.anchoredCharCount = anchor.totalTokens() > 0 ? totalChars(history) : 0;
    }

    private static int bounded(long value) {
        return (int) Math.clamp(value, 0, Integer.MAX_VALUE);
    }

    // Approximate UTF-8 weight. A constant chars/token ratio underestimates CJK-heavy requests.
    private static long weight(String value) {
        if (value == null) return 0;
        long bytes = value.length();
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch >= 128) bytes += ch < 2048 || Character.isSurrogate(ch) ? 1 : 2;
        }
        return bytes;
    }

    private static long totalChars(List<Message> history) {
        long sum = 0;
        for (Message m : history) {
            if (m.content() != null) sum += weight(m.content());
            if (m.toolCallId() != null) sum += weight(m.toolCallId());
            if (m.toolCalls() != null) {
                for (var call : m.toolCalls()) {
                    if (call.id() != null) sum += weight(call.id());
                    if (call.name() != null) sum += weight(call.name());
                    if (call.parameters() != null) sum += weight(call.parameters().toString());
                }
            }
            if (m.toolResults() != null) {
                for (var tr : m.toolResults()) {
                    if (tr.content() != null) sum += weight(tr.content());
                    else if (tr.summary() != null) sum += weight(tr.summary());
                }
            }
        }
        return sum;
    }
}
