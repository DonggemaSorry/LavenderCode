package com.lavendercode.core.subagent;

import com.lavendercode.core.provider.Message;
import com.lavendercode.core.task.TaskManager;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class ForegroundSubAgentTracker {

    private volatile ForegroundRun current;

    public record ForegroundRun(
        String description,
        AgentDefinition def,
        String prompt,
        AtomicBoolean cancelFlag,
        CompletableFuture<String> future,
        ScheduledFuture<?> timeoutFuture,
        AtomicReference<List<Message>> conversationOut,
        CompletableFuture<String> adopted
    ) {
        public ForegroundRun(String description, AgentDefinition def, String prompt, AtomicBoolean cancelFlag,
                             CompletableFuture<String> future, ScheduledFuture<?> timeoutFuture,
                             AtomicReference<List<Message>> conversationOut) {
            this(description, def, prompt, cancelFlag, future, timeoutFuture, conversationOut, new CompletableFuture<>());
        }
    }

    public synchronized void register(ForegroundRun run) {
        this.current = run;
    }

    public ForegroundRun current() {
        return current;
    }

    public boolean isActive() {
        ForegroundRun run = current;
        return run != null && run.future() != null && !run.future().isDone();
    }

    public synchronized void clear() {
        current = null;
    }

    public synchronized void clear(ForegroundRun run) {
        if (current == run) current = null;
    }

    public synchronized String adoptToBackground(TaskManager taskManager, String name) {
        return adoptToBackground(current, taskManager, name);
    }

    public synchronized String adoptToBackground(ForegroundRun run, TaskManager taskManager, String name) {
        if (run == null || run != current || run.future() == null || run.future().isDone() || run.cancelFlag().get()) {
            return null;
        }
        if (run.timeoutFuture() != null) {
            run.timeoutFuture().cancel(false);
        }
        List<Message> seed = run.conversationOut() != null ? run.conversationOut().get() : null;
        String taskId = taskManager.launch(
            () -> {
                try {
                    return run.future().get();
                } catch (java.util.concurrent.ExecutionException e) {
                    if (e.getCause() instanceof Exception cause) throw cause;
                    if (e.getCause() instanceof Error fatal) throw fatal;
                    throw e;
                }
            },
            name != null ? name : run.description(), seed, run.conversationOut(), run.cancelFlag(),
            new com.lavendercode.core.task.BackgroundTask.Origin(run.def().name(), null, run.def().model()));
        current = null;
        run.adopted().complete(taskId);
        return taskId;
    }
}
