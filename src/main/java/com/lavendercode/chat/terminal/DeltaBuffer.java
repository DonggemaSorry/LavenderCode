package com.lavendercode.chat.terminal;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Thread-safe delta buffer that batches incoming events on a 50ms timer.
 * forceFlush() drains immediately. Uses snapshot-then-clear for data safety.
 */
public class DeltaBuffer {

    public record BufferedEvent(Type type, String text, int statusCode) {

        public enum Type {
            CONTENT_DELTA,
            STREAM_COMPLETE, STREAM_ERROR,
            USER_MESSAGE, SYSTEM_MESSAGE
        }

        public BufferedEvent(Type type, String text, int statusCode) {
            this.type = type;
            this.text = text != null ? text : "";
            this.statusCode = statusCode;
        }

        public RenderEvent toRenderEvent() {
            return switch (type) {
                case STREAM_COMPLETE -> new RenderEvent.FinalizeMessage();
                case STREAM_ERROR    -> new RenderEvent.AddSystemMessage("[Error] " + text);
                case USER_MESSAGE    -> new RenderEvent.AddUserMessage(text);
                case SYSTEM_MESSAGE  -> new RenderEvent.AddSystemMessage(text);
                default -> throw new IllegalStateException("Cannot convert " + type);
            };
        }
    }

    private final List<BufferedEvent> events = new ArrayList<>();
    private ScheduledFuture<?> scheduledFlush;
    private final Object delivery = new Object();
    private final Object lock = new Object();
    private final ScheduledExecutorService timerScheduler;
    private final BlockingQueue<RenderEvent> renderQueue;

    public DeltaBuffer(ScheduledExecutorService timerScheduler,
                       BlockingQueue<RenderEvent> renderQueue) {
        this.timerScheduler = timerScheduler;
        this.renderQueue = renderQueue;
    }

    public void append(BufferedEvent event) {
        synchronized (lock) {
            events.add(event);
            scheduleIfNeeded();
        }
    }

    // Serialize publication, not appends. Finalization must wait for an in-flight timer batch.
    public void forceFlush() {
        synchronized (delivery) {
            List<BufferedEvent> snapshot;
            synchronized (lock) {
                cancelTimer();
                if (events.isEmpty()) return;
                snapshot = new ArrayList<>(events);
                events.clear();
            }
            try {
                for (var event : buildBatch(snapshot)) renderQueue.put(event);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public void clear() {
        synchronized (delivery) {
            synchronized (lock) {
                cancelTimer();
                events.clear();
            }
        }
    }

    private void scheduleIfNeeded() {
        if (scheduledFlush == null) {
            scheduledFlush = timerScheduler.schedule(this::forceFlush, 50, TimeUnit.MILLISECONDS);
        }
    }

    private void cancelTimer() {
        if (scheduledFlush != null) {
            scheduledFlush.cancel(false);
            scheduledFlush = null;
        }
    }

    private List<RenderEvent> buildBatch(List<BufferedEvent> snapshot) {
        List<RenderEvent> result = new ArrayList<>();
        StringBuilder textBuf = new StringBuilder();
        BufferedEvent.Type lastType = null;

        for (BufferedEvent e : snapshot) {
            if (e.type != lastType && lastType != null) {
                flushBuffer(result, lastType, textBuf);
            }
            switch (e.type) {
                case CONTENT_DELTA -> textBuf.append(e.text);
                case STREAM_COMPLETE, STREAM_ERROR, USER_MESSAGE, SYSTEM_MESSAGE -> {
                    flushBuffer(result, lastType, textBuf);
                    result.add(e.toRenderEvent());
                }
            }
            lastType = e.type;
        }
        flushBuffer(result, lastType, textBuf);
        return result;
    }

    private void flushBuffer(List<RenderEvent> result, BufferedEvent.Type type,
                             StringBuilder textBuf) {
        if (type == BufferedEvent.Type.CONTENT_DELTA && textBuf.length() > 0) {
            result.add(new RenderEvent.AppendToMessage(textBuf.toString()));
            textBuf.setLength(0);
        }
    }
}
