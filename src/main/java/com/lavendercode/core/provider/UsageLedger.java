package com.lavendercode.core.provider;

import com.lavendercode.core.context.SummaryUsage;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;

/** One entry per provider attempt. Bind the destination before dispatching background work. */
public final class UsageLedger {
    public enum Kind { MAIN, RETRY, CHILD, SUMMARY, MEMORY }

    public record Counts(long requests, long reported, long input, long output) {
        public static final Counts ZERO = new Counts(0, 0, 0, 0);

        public long total() { return input + output; }

        Counts plus(Counts other) {
            return new Counts(requests + other.requests, reported + other.reported,
                input + other.input, output + other.output);
        }
    }

    public record Snapshot(Counts task, Counts session, Map<Kind, Counts> byKind,
                           Map<String, Counts> children) {}

    private static final class Book {
        Counts total = Counts.ZERO;
        final Map<Kind, Counts> kinds = new EnumMap<>(Kind.class);
        final Map<String, Counts> children = new TreeMap<>();

        void add(Kind kind, String child, Counts delta) {
            total = total.plus(delta);
            kinds.merge(kind, delta, Counts::plus);
            if (child != null) children.merge(child, delta, Counts::plus);
        }
    }

    private Book session = new Book();
    private Book task = new Book();

    public synchronized void startTask() { task = new Book(); }

    public synchronized void reset() {
        session = new Book();
        startTask();
    }

    public synchronized Counts current() { return task.total; }

    public synchronized Snapshot snapshot() {
        return new Snapshot(task.total, session.total, Map.copyOf(session.kinds),
            Collections.unmodifiableMap(new TreeMap<>(session.children)));
    }

    public synchronized void summary(SummaryUsage usage) {
        if (usage == null || usage.requests() == 0) return;
        record(session, task, Kind.SUMMARY, null, new Counts(usage.requests(), usage.reported(),
            usage.inputTokens(), usage.outputTokens()));
    }

    public Meter main(boolean retry) { return bind(retry ? Kind.RETRY : Kind.MAIN, null); }

    public Meter child(String role, String model) { return bind(Kind.CHILD, role + " / " + model); }

    public Meter memory() { return bind(Kind.MEMORY, null); }

    private synchronized Meter bind(Kind kind, String child) {
        var owner = session;
        var origin = task;
        return usage -> record(owner, origin, kind, child, usage == null
            ? new Counts(1, 0, 0, 0) : new Counts(1, 1, usage.inputTokens(), usage.outputTokens()));
    }

    private synchronized void record(Book owner, Book origin, Kind kind, String child, Counts delta) {
        if (session != owner) return;
        owner.add(kind, child, delta);
        if (task == origin) task.add(kind, child, delta);
    }

    @FunctionalInterface
    public interface Meter {
        Meter NONE = usage -> {};

        void record(StreamEvent.Usage usage);

        /** Usage events are cumulative within a stream. Collectors always close in finally. */
        default StreamEventIterator open(Supplier<StreamEventIterator> start) {
            StreamEventIterator delegate;
            try {
                delegate = Objects.requireNonNull(start.get());
            } catch (RuntimeException e) {
                record(null);
                throw e;
            }
            return new StreamEventIterator() {
                private StreamEvent.Usage latest;
                private boolean closed;

                @Override public boolean hasNext() { return delegate.hasNext(); }

                @Override public StreamEvent next() {
                    StreamEvent event = delegate.next();
                    if (event instanceof StreamEvent.Usage u) latest = u;
                    return event;
                }

                @Override public void close() {
                    if (closed) return;
                    closed = true;
                    try {
                        delegate.close();
                    } finally {
                        record(latest);
                    }
                }
            };
        }
    }
}
