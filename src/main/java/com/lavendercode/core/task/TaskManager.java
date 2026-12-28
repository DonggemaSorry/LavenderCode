package com.lavendercode.core.task;

import com.lavendercode.core.provider.Message;
import com.lavendercode.core.provider.UsageLedger;
import java.util.concurrent.atomic.AtomicReference;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public final class TaskManager {

    private final UsageLedger usage;

    public TaskManager() { this(new UsageLedger()); }
    public TaskManager(UsageLedger usage) { this.usage = usage; }
    public UsageLedger usage() { return usage; }

    private final ConcurrentHashMap<String, BackgroundTask> tasks = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private final ConcurrentHashMap<String, Long> latestByName = new ConcurrentHashMap<>();
    private final Object termination = new Object();
    private final CopyOnWriteArrayList<Consumer<BackgroundTask>> doneListeners = new CopyOnWriteArrayList<>();

    public String launch(Callable<String> work, String name) {
        return launch(work, name, null);
    }

    public String launch(Callable<String> work, String name, List<Message> conversation) {
        return launch(work, name, conversation, null);
    }

    public String launch(Callable<String> work, String name,
                         List<Message> conversation,
                         AtomicReference<List<Message>> conversationOut) {
        return launch(work, name, conversation, conversationOut, null);
    }

    public String launch(Callable<String> work, String name,
                         List<Message> conversation,
                         AtomicReference<List<Message>> conversationOut,
                         AtomicBoolean cancelFlag) {
        return launch(work, name, conversation, conversationOut, cancelFlag, null);
    }

    public String launch(Callable<String> work, String name, List<Message> conversation,
                         AtomicReference<List<Message>> conversationOut, AtomicBoolean cancelFlag,
                         BackgroundTask.Origin origin) {
        long sequence = seq.incrementAndGet();
        String id = "task-" + sequence;
        AtomicBoolean cancel = cancelFlag != null ? cancelFlag : new AtomicBoolean(false);
        Instant start = Instant.now();
        BackgroundTask initial = new BackgroundTask(
            id, name != null ? name : id, TaskStatus.RUNNING, start, null, null, null, cancel, conversation, origin);
        tasks.put(id, initial);
        latestByName.merge(initial.name(), sequence, Long::max);

        Thread.startVirtualThread(() -> runWork(initial, work, conversationOut));
        return id;
    }

    private void runWork(BackgroundTask start, Callable<String> work,
                         AtomicReference<List<Message>> conversationOut) {
        String result = null;
        Throwable problem = null;
        try {
            result = work.call();
        } catch (Throwable e) {
            problem = e;
        }
        TaskStatus status = TaskStatus.terminal(start.cancelFlag().get(), problem);
        String error = problem == null || status == TaskStatus.CANCELLED ? null
            : problem.getMessage() == null ? problem.getClass().getSimpleName() : problem.getMessage();
        var history = conversationOut == null ? null : conversationOut.get();
        var done = new BackgroundTask(start.id(), start.name(), status, start.startTime(), Instant.now(),
            status == TaskStatus.COMPLETED ? result : null, error, start.cancelFlag(),
            history == null ? start.conversation() : history, start.origin());
        tasks.put(done.id(), done);
        notifyDone(done);
        if (problem instanceof Error fatal) throw fatal;
    }

    public String adoptRunning(String name, AtomicBoolean cancelFlag, Callable<String> continuation,
                               List<Message> conversation) {
        return adoptRunning(name, cancelFlag, continuation, conversation, null);
    }

    public String adoptRunning(String name, AtomicBoolean cancelFlag, Callable<String> continuation,
                               List<Message> conversation,
                               AtomicReference<List<Message>> conversationOut) {
        return launch(continuation, name, conversation, conversationOut, cancelFlag);
    }

    public BackgroundTask get(String id) {
        return tasks.get(id);
    }

    public List<BackgroundTask> list() {
        return new ArrayList<>(tasks.values());
    }

    public void stop(String id) {
        BackgroundTask task = tasks.get(id);
        if (task != null && task.cancelFlag() != null) {
            task.cancelFlag().set(true);
        }
    }

    /** Stopping is cooperative. Cleanup must wait for the final state, not just the cancel flag. */
    public boolean awaitTermination(String id, long timeoutMillis) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        synchronized (termination) {
            while (get(id) != null && !get(id).isTerminated()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return false;
                try {
                    java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(termination, remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    public BackgroundTask findByName(String name) {
        if (name == null) {
            return null;
        }
        Long newest = latestByName.get(name);
        BackgroundTask task = newest == null ? null : tasks.get("task-" + newest);
        return task != null && task.status() == TaskStatus.COMPLETED ? task : null;
    }

    public void subscribeDone(Consumer<BackgroundTask> listener) {
        doneListeners.add(listener);
    }

    private void notifyDone(BackgroundTask task) {
        synchronized (termination) {
            termination.notifyAll();
        }
        for (Consumer<BackgroundTask> listener : doneListeners) {
            try {
                listener.accept(task);
            } catch (Exception e) {
                System.err.println("WARN: task done listener failed: " + e.getMessage());
            }
        }
    }
}
