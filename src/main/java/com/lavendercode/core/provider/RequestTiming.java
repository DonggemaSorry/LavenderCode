package com.lavendercode.core.provider;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.ToLongFunction;

/** Time from provider invocation to a client-observable event. No request text is retained. */
public record RequestTiming(long textNanos, long toolNanos) {
    static final RequestTiming EMPTY = new RequestTiming(-1, -1);
    public static final int WINDOW_SIZE = 256;

    public record Distribution(int samples, long p50Nanos, long p95Nanos) {}
    public record Window(int attempts, Distribution text, Distribution tool) {}

    /** Access is serialized by the owner UsageLedger. Statistics use nearest ranks. */
    static final class History {
        private final Deque<RequestTiming> attempts = new ArrayDeque<>();

        void add(RequestTiming timing) {
            if (attempts.size() == WINDOW_SIZE) attempts.removeFirst();
            attempts.addLast(timing);
        }

        Window snapshot() {
            return new Window(attempts.size(), distribution(RequestTiming::textNanos),
                distribution(RequestTiming::toolNanos));
        }

        private Distribution distribution(ToLongFunction<RequestTiming> field) {
            long[] values = attempts.stream().mapToLong(field).filter(t -> t >= 0).sorted().toArray();
            int n = values.length;
            return n == 0 ? new Distribution(0, -1, -1)
                : new Distribution(n, values[(n - 1) / 2], values[(95 * n - 1) / 100]);
        }
    }
}
