package com.lavendercode.core.task;

public enum TaskStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    TRUNCATED,
    FILTERED,
    INCOMPLETE,
    LIMIT_REACHED,
    TIMED_OUT,
    CANCELLED;

    public static TaskStatus terminal(boolean cancelled, Throwable problem) {
        if (cancelled) return CANCELLED;
        if (problem instanceof TaskFailure failure) return failure.status();
        return problem == null ? COMPLETED : FAILED;
    }
}
