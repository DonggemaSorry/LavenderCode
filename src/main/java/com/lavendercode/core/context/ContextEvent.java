package com.lavendercode.core.context;

public sealed interface ContextEvent {
    record Compacting(String message) implements ContextEvent {}
    record Compacted(int tokensBefore, int tokensAfter, SummaryUsage summaryUsage) implements ContextEvent {
        public Compacted(int before, int after) { this(before, after, SummaryUsage.NONE); }
    }
    record CompactFailed(String reason, SummaryUsage summaryUsage) implements ContextEvent {
        public CompactFailed(String reason) { this(reason, SummaryUsage.NONE); }
    }
}
