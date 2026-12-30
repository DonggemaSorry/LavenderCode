package com.lavendercode.core.provider;

import com.lavendercode.core.context.SummaryUsage;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** One entry per provider attempt. Bind the destination before dispatching background work. */
public final class UsageLedger {
    public enum Kind { MAIN, RETRY, CHILD, SUMMARY, MEMORY }

    public record Counts(long requests, long reported, long input, long output, CacheUsage cache) {
        public Counts(long requests, long reported, long input, long output) {
            this(requests, reported, input, output, CacheUsage.NONE);
        }

        public static final Counts ZERO = new Counts(0, 0, 0, 0);

        public long total() { return input + output; }

        Counts plus(Counts other) {
            return new Counts(requests + other.requests, reported + other.reported,
                input + other.input, output + other.output, cache.plus(other.cache));
        }
    }

    public record Snapshot(Counts task, Counts session, Map<Kind, Counts> byKind,
                           Map<String, Counts> children, RequestTiming.Window taskTiming,
                           RequestTiming.Window sessionTiming) {}

    private static final class Book {
        Counts total = Counts.ZERO;
        final RequestTiming.History timings = new RequestTiming.History();
        final Map<Kind, Counts> kinds = new EnumMap<>(Kind.class);
        final Map<String, Counts> children = new TreeMap<>();

        void add(Kind kind, String child, Counts delta, RequestTiming timing) {
            if (timing != null) timings.add(timing);
            total = total.plus(delta);
            kinds.merge(kind, delta, Counts::plus);
            if (child != null) children.merge(child, delta, Counts::plus);
        }
    }

    private final LongSupplier clock;
    private Book session = new Book();
    private Book task = new Book();

    public UsageLedger() { this(System::nanoTime); }

    UsageLedger(LongSupplier clock) { this.clock = clock; }

    public synchronized void startTask() { task = new Book(); }

    public synchronized void reset() {
        session = new Book();
        startTask();
    }

    public synchronized Counts current() { return task.total; }

    public synchronized Snapshot snapshot() {
        return new Snapshot(task.total, session.total, Map.copyOf(session.kinds),
            Collections.unmodifiableMap(new TreeMap<>(session.children)),
            task.timings.snapshot(), session.timings.snapshot());
    }

    public synchronized void summary(SummaryUsage usage) {
        if (usage == null || usage.requests() == 0) return;
        record(session, task, Kind.SUMMARY, null, new Counts(usage.requests(), usage.reported(),
            usage.inputTokens(), usage.outputTokens(), usage.cache()), null);
    }

    public Meter main(boolean retry) { return bind(retry ? Kind.RETRY : Kind.MAIN, null); }

    public Meter child(String role, String model) { return bind(Kind.CHILD, role + " / " + model); }

    public Meter memory() { return bind(Kind.MEMORY, null); }

    private synchronized Meter bind(Kind kind, String child) {
        var owner = session;
        var origin = task;
        return new Meter() {
            @Override public void record(StreamEvent.Usage usage) { finish(usage, null); }
            @Override public long nanoTime() { return clock.getAsLong(); }
            @Override public void finish(StreamEvent.Usage usage, RequestTiming timing) {
                Counts delta = usage == null ? new Counts(1, 0, 0, 0)
                    : new Counts(1, 1, usage.inputTokens(), usage.outputTokens(), CacheUsage.from(usage));
                UsageLedger.this.record(owner, origin, kind, child, delta, timing);
            }
        };
    }

    private synchronized void record(Book owner, Book origin, Kind kind, String child, Counts delta,
                                     RequestTiming timing) {
        if (session != owner) return;
        owner.add(kind, child, delta, timing);
        if (task == origin) task.add(kind, child, delta, timing);
    }

    @FunctionalInterface
    public interface Meter {
        Meter NONE = usage -> {};

        void record(StreamEvent.Usage usage);

        default long nanoTime() { return System.nanoTime(); }

        default void finish(StreamEvent.Usage usage, RequestTiming timing) { record(usage); }

        /** Usage events are cumulative within a stream. Collectors always close in finally. */
        default StreamEventIterator open(Supplier<StreamEventIterator> start) {
            long started = nanoTime();
            StreamEventIterator delegate;
            try {
                delegate = Objects.requireNonNull(start.get());
            } catch (RuntimeException e) {
                finish(null, RequestTiming.EMPTY);
                throw e;
            }
            return new StreamEventIterator() {
                private StreamEvent.Usage latest;
                private boolean closed;
                private long text = -1, tool = -1;

                @Override public boolean hasNext() { return delegate.hasNext(); }

                @Override public StreamEvent next() {
                    StreamEvent event = delegate.next();
                    if (event instanceof StreamEvent.Usage u) latest = u;
                    if (text < 0 && event instanceof StreamEvent.ContentDelta d
                            && d.text() != null && !d.text().isBlank()) {
                        text = nanoTime() - started;
                    }
                    if (tool < 0 && (event instanceof StreamEvent.ToolCallStart
                            || event instanceof StreamEvent.ToolCallDelta || event instanceof StreamEvent.ToolCallEnd)) {
                        tool = nanoTime() - started;
                    }
                    return event;
                }

                @Override public void close() {
                    if (closed) return;
                    closed = true;
                    try {
                        delegate.close();
                    } finally {
                        finish(latest, new RequestTiming(text, tool));
                    }
                }
            };
        }
    }
}
