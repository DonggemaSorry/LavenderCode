package com.lavendercode.core.tool;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** Per-invocation deadline and revocable permission to start a file mutation. */
public final class ToolExecution {
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(40);
    private final AtomicBoolean cancelled;
    private final long deadline;
    private final String name;
    private final long seconds;
    private volatile boolean revoked;
    private boolean started;
    private boolean committing;

    private ToolExecution(String name, AtomicBoolean cancelled, long seconds) {
        this.name = name;
        this.seconds = seconds;
        this.cancelled = cancelled;
        this.deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(0, seconds));
    }

    private boolean expired() {
        return deadline - System.nanoTime() <= 0;
    }

    void checkActive() {
        if (revoked || cancelled.get() || Thread.currentThread().isInterrupted()) throw new CancellationException();
        if (expired()) throw new ToolTimeoutException(name, seconds);
    }

    private synchronized void start() {
        checkActive();
        started = true;
    }

    synchronized void beginCommit() {
        checkActive();
        committing = true;
    }

    synchronized void endCommit() {
        committing = false;
    }

    // A file write which already entered the OS cannot safely be undone by interrupting it.
    private synchronized boolean revoke(Thread worker) {
        revoked = true;
        if (!committing) worker.interrupt();
        return started;
    }

    public static ToolResult run(Tool tool, ToolContext context, AtomicBoolean cancelled, long seconds,
                                 Function<ToolContext, ToolResult> action) {
        var execution = new ToolExecution(tool.name(), cancelled, seconds);
        var task = new FutureTask<>(() -> {
            execution.start();
            return action.apply(context.withExecution(execution));
        });
        Thread worker = Thread.ofVirtual().name("tool-" + tool.name()).start(task);
        try {
            while (!cancelled.get()) {
                long left = execution.deadline - System.nanoTime();
                if (left <= 0) break;
                try {
                    return task.get(Math.min(left, POLL_NANOS), TimeUnit.NANOSECONDS);
                } catch (TimeoutException waiting) {
                    // TaskStop and user cancellation both use the flag, without a shared notifier.
                }
            }
            return execution.stop(worker, tool, cancelled.get());
        } catch (InterruptedException interrupted) {
            cancelled.set(true);
            try {
                return execution.stop(worker, tool, true);
            } finally {
                Thread.currentThread().interrupt();
            }
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                    && cause.getCause() != null) cause = cause.getCause();
            if (cause instanceof CancellationException || cause instanceof InterruptedException) {
                return execution.stop(worker, tool, true);
            }
            if (cause instanceof TimeoutException || cause instanceof ToolTimeoutException) {
                return execution.stop(worker, tool, false);
            }
            String detail = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
            // An exception from a mutating plugin can follow a committed write. Only an explicit
            // validation result (before mutation) is evidence that retrying is safe.
            if (cause instanceof IllegalArgumentException && tool.isReadOnly()) {
                return ToolResult.error("INVALID_PARAMETER", "参数错误·" + tool.name(), detail);
            }
            return ToolResult.error("TOOL_ERROR", "执行失败·" + tool.name(), detail);
        }
    }

    private ToolResult stop(Thread worker, Tool tool, boolean userCancelled) {
        boolean uncertain = revoke(worker) && !tool.isReadOnly();
        try {
            // Give cooperative tools time to release resources. Never wait indefinitely for a plugin.
            worker.join(Duration.ofMillis(500));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (userCancelled && !uncertain) return ToolResult.cancelled(tool.name());
        String note = uncertain ? "，操作结果待核查，请勿自动重试" : "";
        return ToolResult.error(userCancelled ? "CANCELLED_UNCERTAIN" : "TIMEOUT",
            (userCancelled ? "已取消·" : "超时·") + tool.name() + note,
            worker.isAlive() ? "工具仍在退出，须核查实际影响" : "工具线程已退出");
    }
}
