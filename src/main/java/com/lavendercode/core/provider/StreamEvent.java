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
    record StreamError(String message, int statusCode, boolean transientConnectionFailure,
                       boolean timedOut) implements StreamEvent {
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
            return transientConnectionFailure || switch (statusCode) {
                case 408, 429, 502, 503, 504, 529 -> true;
                default -> false;
            };
        }
    }
    /** inputTokens is the full input, including both cache counters. */
    record Usage(int inputTokens, int outputTokens,
                 int cacheCreationTokens, int cacheReadTokens) implements StreamEvent {
        public Usage(int inputTokens, int outputTokens) {
            this(inputTokens, outputTokens, 0, 0);
        }
    }
}
