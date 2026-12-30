package com.lavendercode.core.provider;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Map;

public sealed interface StreamEvent
    permits StreamEvent.ContentDelta,
            StreamEvent.ThinkingDelta,
            StreamEvent.ToolCallStart,
            StreamEvent.ToolCallDelta,
            StreamEvent.ToolCallEnd,
            StreamEvent.StreamComplete,
            StreamEvent.StreamError,
            StreamEvent.Usage {

    record ContentDelta(String text) implements StreamEvent {}
    record ThinkingDelta(String text) implements StreamEvent {}
    record ToolCallStart(String toolCallId, String toolName) implements StreamEvent {}
    record ToolCallDelta(String toolCallId, String jsonFragment) implements StreamEvent {}
    record ToolCallEnd(String toolCallId, String toolName, Map<String, Object> parameters) implements StreamEvent {}
    record StreamComplete() implements StreamEvent {}

    /** A valid transport end can still leave an unusable model response. Never retry it automatically. */
    enum OutputStop {
        TRUNCATED("模型输出达到上限，任务未完成"),
        FILTERED("模型拒绝回答或内容被过滤，任务未完成"),
        INCOMPLETE("模型输出不完整或结束原因未知，任务未完成");

        private final String message;
        OutputStop(String message) { this.message = message; }
        public String message() { return message; }
        public StreamError error() { return new StreamError(message, 0, false, false, this); }
    }

    record StreamError(String message, int statusCode, boolean transientConnectionFailure,
                       boolean timedOut, OutputStop outputStop) implements StreamEvent {
        public StreamError(String message, int statusCode, boolean transientConnectionFailure, boolean timedOut) {
            this(message, statusCode, transientConnectionFailure, timedOut, null);
        }
        public StreamError(String message, int statusCode, boolean transientConnectionFailure) {
            this(message, statusCode, transientConnectionFailure, statusCode == 408 || statusCode == 504);
        }
        public StreamError(String message, int statusCode) {
            this(message, statusCode, false);
        }

        public static StreamError connectionFailure(IOException error) {
            boolean transientFailure = error instanceof SocketTimeoutException
                || error instanceof SocketException || error instanceof EOFException;
            return new StreamError("Connection error: " + error.getMessage(), 0, transientFailure,
                error instanceof SocketTimeoutException);
        }

        public boolean isRetryable() {
            if (outputStop != null) return false;
            return transientConnectionFailure || switch (statusCode) {
                case 408, 429, 502, 503, 504, 529 -> true;
                default -> false;
            };
        }
    }
    /** inputTokens is the full input, including both cache counters. */
    record Usage(int inputTokens, int outputTokens,
                 int cacheCreationTokens, int cacheReadTokens, boolean cacheReported) implements StreamEvent {
        public Usage {
            // Preserve the original counters for diagnostics, but never turn invalid data into a hit rate.
            cacheReported = cacheReported && cacheCreationTokens >= 0 && cacheReadTokens >= 0
                && (long) cacheCreationTokens + cacheReadTokens <= inputTokens;
        }

        public Usage(int inputTokens, int outputTokens, int cacheCreationTokens, int cacheReadTokens) {
            this(inputTokens, outputTokens, cacheCreationTokens, cacheReadTokens, true);
        }

        public Usage(int inputTokens, int outputTokens) {
            this(inputTokens, outputTokens, 0, 0, false);
        }
    }
}
