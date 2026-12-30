package com.lavendercode.core.task;

import com.lavendercode.core.config.Options;
import com.lavendercode.core.provider.Message;
import java.util.ArrayDeque;
import com.lavendercode.core.provider.UsageLedger;
import java.util.concurrent.atomic.AtomicReference;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public final class TaskManager {

    private final UsageLedger usage;
    private final SubAgentRequestGate requests;
    private final int historyLimit;
    private final ArrayDeque<Long> finished = new ArrayDeque<>();

    public TaskManager() { this(new UsageLedger()); }
    public TaskManager(UsageLedger usage) { this(usage, new Options()); }
    public TaskManager(UsageLedger usage, Options options) {
        this.usage = usage;
        this.requests = new SubAgentRequestGate(options.maxConcurrentSubagentRequests());
        this.historyLimit = options.taskHistoryLimit();
    }
    public SubAgentRequestGate requests() { return requests; }
    public UsageLedger usage() { return usage; }

    private final ConcurrentHashMap<String, BackgroundTask> tasks = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private record TaskName(String session, String name) {}
    private final ConcurrentHashMap<TaskName, Long> latestByName = new ConcurrentHashMap<>();
    private final Object termination = new Object();
    private final CopyOnWriteArrayList<Consumer<BackgroundTask>> doneListeners = new CopyOnWriteArrayList<>();
    private volatile String activeSession = "";
    // Tool workers use fresh virtual threads. A nested fork inherits its parent's original session.
    private final InheritableThreadLocal<String> workerSession = new InheritableThreadLocal<>();

    public void switchSession(String sessionId) {
        activeSession = Objects.requireNonNull(sessionId);
    }

    public String sessionId() {
        String worker = workerSession.get();
        return worker == null ? activeSession : worker;
    }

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
            id, name != null ? name : id, TaskStatus.RUNNING, start, null, null, null, cancel, conversation,
            origin, sessionId());
        tasks.put(id, initial);
        latestByName.merge(new TaskName(initial.sessionId(), initial.name()), sequence, Long::max);

        Thread.startVirtualThread(() -> runWork(sequence, initial, work, conversationOut));
        return id;
    }

    private void runWork(long sequence, BackgroundTask start, Callable<String> work,
                         AtomicReference<List<Message>> conversationOut) {
        String result = null;
        Throwable problem = null;
        workerSession.set(start.sessionId());
        try {
            result = work.call();
        } catch (Throwable e) {
            problem = e;
        } finally {
            workerSession.remove();
        }
        TaskStatus status = TaskStatus.terminal(start.cancelFlag().get(), problem);
        String error = problem == null || status == TaskStatus.CANCELLED ? null
            : problem.getMessage() == null ? problem.getClass().getSimpleName() : problem.getMessage();
        var history = conversationOut == null ? null : conversationOut.get();
        var done = new BackgroundTask(start.id(), start.name(), status, start.startTime(), Instant.now(),
            status == TaskStatus.COMPLETED ? result : null, error, start.cancelFlag(),
            history == null ? start.conversation() : history, start.origin(), start.sessionId());
        // Publish, trim and wake waiters under one lock. Never evict running work or its cancellation flag.
        synchronized (termination) {
            tasks.put(done.id(), done);
            finished.addLast(sequence);
            while (finished.size() > historyLimit) {
                long evicted = finished.removeFirst();
                var previous = tasks.remove("task-" + evicted);
                latestByName.remove(new TaskName(previous.sessionId(), previous.name()), evicted);
            }
            termination.notifyAll();
        }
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

    /** Project-level lifecycle operations (e.g. team cleanup) also check member ownership. */
    public BackgroundTask get(String id) {
        return tasks.get(id);
    }

    /** Model-facing tools must only resolve IDs in their caller's session. */
    public BackgroundTask getInSession(String id) {
        BackgroundTask task = tasks.get(id);
        return task != null && sessionId().equals(task.sessionId()) ? task : null;
    }

    public List<BackgroundTask> list() {
        String session = sessionId();
        return tasks.values().stream().filter(t -> session.equals(t.sessionId())).toList();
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
            BackgroundTask observed;
            while ((observed = get(id)) != null && !observed.isTerminated()) {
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
        Long newest = latestByName.get(new TaskName(sessionId(), name));
        BackgroundTask task = newest == null ? null : tasks.get("task-" + newest);
        return task != null && task.status() == TaskStatus.COMPLETED ? task : null;
    }

    public void subscribeDone(Consumer<BackgroundTask> listener) {
        doneListeners.add(listener);
    }

    private void notifyDone(BackgroundTask task) {
        for (Consumer<BackgroundTask> listener : doneListeners) {
            try {
                listener.accept(task);
            } catch (Exception e) {
                System.err.println("WARN: task done listener failed: " + e.getMessage());
            }
        }
    }
}
