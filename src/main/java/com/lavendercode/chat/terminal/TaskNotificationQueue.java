package com.lavendercode.chat.terminal;

import com.lavendercode.core.task.BackgroundTask;
import com.lavendercode.core.task.TaskNotificationFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

public final class TaskNotificationQueue {

    private final Supplier<String> session;
    private final Map<String, List<BackgroundTask>> pending = new HashMap<>();
    private final Set<String> received = new HashSet<>();

    public TaskNotificationQueue() {
        this(() -> "");
    }

    public TaskNotificationQueue(Supplier<String> session) {
        this.session = session;
    }

    // IDs are unique for the lifetime of this queue's TaskManager, including across /clear.
    public synchronized void offer(BackgroundTask task) {
        if (task != null && task.isTerminated() && received.add(task.id())) {
            pending.computeIfAbsent(task.sessionId(), key -> new ArrayList<>()).add(task);
        }
    }

    public List<String> drain() {
        List<BackgroundTask> batch;
        synchronized (this) {
            batch = pending.remove(session.get());
        }
        return batch == null ? List.of() : batch.stream().map(TaskNotificationFormatter::format).toList();
    }
}
