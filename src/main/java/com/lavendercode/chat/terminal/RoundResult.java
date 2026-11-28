package com.lavendercode.chat.terminal;
import com.lavendercode.core.provider.StreamEvent;
import com.lavendercode.core.tool.ToolCall;
import java.util.List;

public record RoundResult(String fullText, List<ToolCall> toolCalls,
                          int inputTokens, int outputTokens,
                          int cacheCreationTokens, int cacheReadTokens,
                          StreamEvent.StreamError failure, boolean outputEmitted) {
    public String error() { return failure == null ? null : failure.message(); }
    public boolean hasError() { return failure != null; }
    public boolean noTools() { return toolCalls.isEmpty(); }

    public RoundResult(String fullText, List<ToolCall> toolCalls,
                       int inputTokens, int outputTokens,
                       int cacheCreationTokens, int cacheReadTokens, String error) {
        this(fullText, toolCalls, inputTokens, outputTokens, cacheCreationTokens, cacheReadTokens,
            error == null ? null : new StreamEvent.StreamError(error, 0), false);
    }

    public RoundResult(String fullText, List<ToolCall> toolCalls,
                       int inputTokens, int outputTokens, String error) {
        this(fullText, toolCalls, inputTokens, outputTokens, 0, 0, error);
    }
}
