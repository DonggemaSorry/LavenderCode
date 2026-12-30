package com.lavendercode.core.provider;

/** Counts only attempts with a valid explicit cache breakdown. Reads are a subset of input. */
public record CacheUsage(long reports, long input, long created, long read) {
    public static final CacheUsage NONE = new CacheUsage(0, 0, 0, 0);

    public static CacheUsage from(StreamEvent.Usage usage) {
        return usage.cacheReported()
            ? new CacheUsage(1, usage.inputTokens(), usage.cacheCreationTokens(), usage.cacheReadTokens())
            : NONE;
    }

    public CacheUsage plus(CacheUsage other) {
        return new CacheUsage(reports + other.reports, input + other.input,
            created + other.created, read + other.read);
    }
}
