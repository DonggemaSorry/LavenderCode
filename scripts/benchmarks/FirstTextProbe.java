package com.lavendercode.chat.terminal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.context.NoOpContextManager;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.tool.ReadFileTool;
import com.lavendercode.core.tool.ToolRegistry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Time the local path from returning a visible delta to publishing it on the render queue.
 * The fixture holds the stream open, removing end-of-stream flush as a confounder.
 * No HTTP, credentials, LLM calls, screen refresh or terminal rendering are involved.
 */
public final class FirstTextProbe {
    private static final int WARMUP = 5;
    private static final int SAMPLES = 20;
    private static final int TOTAL = WARMUP + SAMPLES;

    private static final class Events extends LinkedBlockingQueue<RenderEvent> {
        final List<Long> nanos = new ArrayList<>();
        volatile CountDownLatch published;
        volatile long start;
        @Override public void put(RenderEvent event) throws InterruptedException {
            long when = System.nanoTime();
            super.put(event);
            if (event instanceof RenderEvent.AppendToMessage text) {
                if (!"first".equals(text.text())) throw new AssertionError("unexpected text");
                nanos.add(when - start);
                published.countDown();
            }
        }
    }

    private static final class Source implements LlmProvider {
        final Events queue;
        final AtomicInteger rounds = new AtomicInteger();
        Source(Events queue) { this.queue = queue; }
        public String protocol() { return "openai"; }

        @Override public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
            int round = rounds.incrementAndGet();
            var published = new CountDownLatch(1);
            var start = new StreamEvent.ContentDelta("first");
            return new StreamEventIterator() {
                private int position;
                public boolean hasNext() { return position < (round == TOTAL ? 2 : 3); }
                public StreamEvent next() {
                    if (++position == 1) {
                        queue.published = published;
                        queue.start = System.nanoTime();
                        return start;
                    }
                    try {
                        if (!published.await(5, TimeUnit.SECONDS)) throw new AssertionError("text was not delivered");
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    if (position == 2 && round < TOTAL) {
                        return new StreamEvent.ToolCallEnd("call-" + round, "read_file",
                            Map.of("path", "lines.txt", "offset", round, "limit", 1));
                    }
                    return new StreamEvent.StreamComplete();
                }
                public void close() {}
            };
        }
    }

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("lavender-first-");
        var previousHome = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        ToolRegistry.clear();
        try (var timer = Executors.newSingleThreadScheduledExecutor()) {
            Files.writeString(root.resolve("lines.txt"), "sample\n".repeat(TOTAL));
            ToolRegistry.register(new ReadFileTool());
            var config = new LlmConfig(List.of(ProviderConfig.of("fixture", "openai", "script",
                    "https://example.invalid", "unused", null)), null);
            var events = new Events();
            var source = new Source(events);
            var app = new NetworkOrchestrator(new DeltaBuffer(timer, events), events,
                new LinkedBlockingQueue<>(), new InMemorySessionManager(), source, "fixture", "script",
                config, timer, root, NoOpContextManager.INSTANCE, "", () -> "");
            try {
                app.handleSendMessage(new InputEvent.SendMessage("offline first text"));
                while (true) {
                    var event = events.poll(10, TimeUnit.SECONDS);
                    if (event == null) throw new AssertionError("no events");
                    if (event instanceof RenderEvent.FinalizeMessage) break;
                }
                if (source.rounds.get() != TOTAL || events.nanos.size() != TOTAL)
                    throw new AssertionError("incomplete samples: " + events.nanos.size());
                var values = List.copyOf(events.nanos.subList(WARMUP, TOTAL));
                var sorted = values.stream().sorted().toList();
                var result = new LinkedHashMap<String, Object>();
                result.put("warmup", WARMUP);
                result.put("samples", SAMPLES);
                result.put("localQueueP50Ms", sorted.get(9) / 1e6);
                result.put("localQueueP95Ms", sorted.get(18) / 1e6);
                result.put("localQueueNanos", values);
                System.out.println(new ObjectMapper().writeValueAsString(result));
            } finally {
                app.handleShutdown();
            }
        } finally {
            ToolRegistry.clear();
            System.setProperty("user.home", previousHome);
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
