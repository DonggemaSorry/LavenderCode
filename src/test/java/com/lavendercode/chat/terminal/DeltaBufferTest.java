package com.lavendercode.chat.terminal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

class DeltaBufferTest {

    private ScheduledExecutorService scheduler;
    private BlockingQueue<RenderEvent> renderQueue;
    private DeltaBuffer buffer;

    @BeforeEach
    void setUp() {
        scheduler = Executors.newSingleThreadScheduledExecutor();
        renderQueue = new LinkedBlockingQueue<>();
        buffer = new DeltaBuffer(scheduler, renderQueue);
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdownNow();
    }

    @Test
    void singleDeltaShouldFlushViaTimer() throws Exception {
        buffer.append(new DeltaBuffer.BufferedEvent(DeltaBuffer.BufferedEvent.Type.CONTENT_DELTA, "hello", 0));
        RenderEvent event = renderQueue.poll(200, TimeUnit.MILLISECONDS);
        assertThat(event).isInstanceOf(RenderEvent.AppendToMessage.class);
        assertThat(((RenderEvent.AppendToMessage) event).text()).isEqualTo("hello");
    }

    @Test
    void adjacentContentDeltasShouldMerge() throws Exception {
        buffer.append(new DeltaBuffer.BufferedEvent(DeltaBuffer.BufferedEvent.Type.CONTENT_DELTA, "Hel", 0));
        buffer.append(new DeltaBuffer.BufferedEvent(DeltaBuffer.BufferedEvent.Type.CONTENT_DELTA, "lo", 0));
        RenderEvent event = renderQueue.poll(200, TimeUnit.MILLISECONDS);
        assertThat(event).isInstanceOf(RenderEvent.AppendToMessage.class);
        assertThat(((RenderEvent.AppendToMessage) event).text()).isEqualTo("Hello");
    }

    @Test
    void forceFlushShouldDrainImmediately() throws Exception {
        buffer.append(new DeltaBuffer.BufferedEvent(DeltaBuffer.BufferedEvent.Type.CONTENT_DELTA, "fast", 0));
        buffer.forceFlush();
        RenderEvent event = renderQueue.poll(10, TimeUnit.MILLISECONDS);
        assertThat(event).isNotNull();
        assertThat(event).isInstanceOf(RenderEvent.AppendToMessage.class);
    }

    @Test
    void completeShouldFlushFirstThenFinalize() throws Exception {
        buffer.append(new DeltaBuffer.BufferedEvent(DeltaBuffer.BufferedEvent.Type.CONTENT_DELTA, "text", 0));
        buffer.append(new DeltaBuffer.BufferedEvent(DeltaBuffer.BufferedEvent.Type.STREAM_COMPLETE, "", 0));
        buffer.forceFlush();
        RenderEvent e1 = renderQueue.poll(100, TimeUnit.MILLISECONDS);
        RenderEvent e2 = renderQueue.poll(100, TimeUnit.MILLISECONDS);
        assertThat(e1).isInstanceOf(RenderEvent.AppendToMessage.class);
        assertThat(e2).isInstanceOf(RenderEvent.FinalizeMessage.class);
    }

    @Test
    void forceFlushShouldHandleConcurrentAppends() throws Exception {
        for (int i = 0; i < 100; i++) {
            buffer.append(new DeltaBuffer.BufferedEvent(DeltaBuffer.BufferedEvent.Type.CONTENT_DELTA, String.valueOf(i), 0));
        }
        buffer.forceFlush();
        int count = 0;
        while (renderQueue.poll(50, TimeUnit.MILLISECONDS) != null) count++;
        assertThat(count).isEqualTo(1); // all merged into one
    }

    @Test
    void streamErrorShouldBecomeAddSystemMessage() throws Exception {
        buffer.append(new DeltaBuffer.BufferedEvent(DeltaBuffer.BufferedEvent.Type.STREAM_ERROR, "fail", 500));
        buffer.forceFlush();
        RenderEvent event = renderQueue.poll(100, TimeUnit.MILLISECONDS);
        assertThat(event).isInstanceOf(RenderEvent.AddSystemMessage.class);
        assertThat(((RenderEvent.AddSystemMessage) event).text()).contains("fail");
    }

    @Test void forceFlushWaitsForInFlightDeliveryAndDoesNotStrandLaterChunks() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var queue = new LinkedBlockingQueue<RenderEvent>() {
            @Override public void put(RenderEvent event) throws InterruptedException {
                entered.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("blocked");
                super.put(event);
            }
        };
        var b = new DeltaBuffer(scheduler, queue);
        b.append(new DeltaBuffer.BufferedEvent(DeltaBuffer.BufferedEvent.Type.CONTENT_DELTA, "first", 0));
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        var flush = CompletableFuture.runAsync(b::forceFlush);
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> flush.get(120, TimeUnit.MILLISECONDS))
                .isInstanceOf(TimeoutException.class);
            b.append(new DeltaBuffer.BufferedEvent(DeltaBuffer.BufferedEvent.Type.CONTENT_DELTA, "later", 0));
        } finally {
            release.countDown();
        }
        flush.get(2, TimeUnit.SECONDS);
        assertThat(queue.poll(1, TimeUnit.SECONDS)).isEqualTo(new RenderEvent.AppendToMessage("first"));
        assertThat(queue.poll(1, TimeUnit.SECONDS)).isEqualTo(new RenderEvent.AppendToMessage("later"));
    }
}
