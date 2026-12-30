package com.lavendercode.chat.terminal;

import com.lavendercode.core.task.BackgroundTask;
import com.lavendercode.core.task.TaskNotificationFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Supplier;

public final class TaskNotificationQueue {
    private static final int MAX_ROUND_CHARS = 16_384;
    private record Notice(String session, String text) {}

    private final Supplier<String> session;
    private final int limit;
    // A delivered ID remains as a tombstone within the same bounded window.
    private final LinkedHashMap<String, Notice> recent = new LinkedHashMap<>();
    private long expired;

    public TaskNotificationQueue() { this(() -> ""); }

    public TaskNotificationQueue(Supplier<String> session) {
        this(session, new com.lavendercode.core.config.Options().taskHistoryLimit());
    }

    public TaskNotificationQueue(Supplier<String> session, int limit) {
        if (limit <= 0) throw new IllegalArgumentException("notification limit must be positive");
        this.session = session;
        this.limit = limit;
    }

    public synchronized void offer(BackgroundTask task) {
        if (task == null || !task.isTerminated() || recent.containsKey(task.id())) return;
        // Never let an undelivered notification pin an entire conversation or a full task result.
        recent.put(task.id(), new Notice(task.sessionId(), TaskNotificationFormatter.format(task)));
        if (recent.size() > limit && recent.pollFirstEntry().getValue().text() != null) expired++;
    }

    public synchronized long expiredCount() { return expired; }

    public synchronized List<String> drain() {
        String current = session.get();
        var batch = new ArrayList<String>();
        int remaining = MAX_ROUND_CHARS;
        for (var item : recent.entrySet()) {
            var notice = item.getValue();
            if (!current.equals(notice.session()) || notice.text() == null) continue;
            int needed = notice.text().length() + (batch.isEmpty() ? 0 : 1);
            if (needed > remaining) break;
            remaining -= needed;
            batch.add(notice.text());
            item.setValue(new Notice(current, null));
        }
        return List.copyOf(batch);
    }
}
