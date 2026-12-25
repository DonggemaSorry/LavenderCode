package com.lavendercode.core.subagent;

import com.lavendercode.chat.terminal.RoundCollector;
import com.lavendercode.core.provider.StreamEvent;
import com.lavendercode.core.provider.StreamEventIterator;

import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

class CloseRoundsProbe {
    static class Events implements StreamEventIterator {
        final Iterator<StreamEvent> source;
        int closed;

        Events(StreamEvent... events) {
            source = List.of(events).iterator();
        }

        public boolean hasNext() { return source.hasNext(); }
        public StreamEvent next() { return source.next(); }
        public void close() { closed++; }
    }

    public static void main(String[] args) {
        for (boolean main : List.of(true, false)) {
            for (boolean cancel : List.of(false, true)) {
                for (var events : List.of(new Events(), new Events(new StreamEvent.StreamComplete()),
                        new Events(new StreamEvent.StreamError("test", 400)))) {
                    if (main) new RoundCollector(e -> {}).consume(events, new AtomicBoolean(cancel));
                    else new StreamRoundCollector().consume(events, new AtomicBoolean(cancel));
                    if (events.closed != 1) throw new AssertionError("stream closed " + events.closed + " times");
                }
            }
        }
    }
}
