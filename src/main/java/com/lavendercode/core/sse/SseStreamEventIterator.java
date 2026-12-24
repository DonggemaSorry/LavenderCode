package com.lavendercode.core.sse;

import com.lavendercode.core.provider.StreamEvent;
import com.lavendercode.core.provider.StreamEventIterator;
import okhttp3.Call;
import okhttp3.Response;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.NoSuchElementException;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Lazily parses SSE payloads into {@link StreamEvent}s while the HTTP body is still open.
 */
public final class SseStreamEventIterator implements StreamEventIterator {

    public interface FrameParser {
        void parse(String data, Consumer<StreamEvent> emit);
        default void endOfInput(Consumer<StreamEvent> emit) {}
    }

    private final SseEventReader sseReader;
    private final Response response;
    private final Call call;
    private final FrameParser parser;
    private final ArrayDeque<StreamEvent> pending = new ArrayDeque<>();
    private boolean exhausted;
    private boolean closed;

    public SseStreamEventIterator(SseEventReader sseReader,
                                    Response response,
                                    Call call,
                                    Function<String, StreamEvent> parser) {
        this(sseReader, response, call, (data, emit) -> {
            StreamEvent event = parser.apply(data);
            if (event != null) emit.accept(event);
        });
    }

    public SseStreamEventIterator(SseEventReader sseReader, Response response, Call call, FrameParser parser) {
        this.sseReader = sseReader;
        this.response = response;
        this.call = call;
        this.parser = parser;
    }

    public Call call() {
        return call;
    }

    @Override
    public boolean hasNext() {
        if (closed) {
            return false;
        }
        if (pending.isEmpty() && !exhausted) advance();
        return !pending.isEmpty();
    }

    @Override
    public StreamEvent next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        return pending.removeFirst();
    }

    private void advance() {
        try {
            while (!closed && pending.isEmpty() && !exhausted) {
                if (sseReader.hasNext()) {
                    parser.parse(sseReader.next(), pending::addLast);
                    if (pending.peekLast() instanceof StreamEvent.StreamComplete
                            || pending.peekLast() instanceof StreamEvent.StreamError) exhausted = true;
                } else {
                    exhausted = true;
                    parser.endOfInput(pending::addLast);
                }
            }
        } catch (UncheckedIOException e) {
            exhausted = true;
            pending.add(StreamEvent.StreamError.connectionFailure(e.getCause()));
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            sseReader.close();
        } catch (IOException ignored) {
        }
        if (response != null) {
            response.close();
        }
    }
}
