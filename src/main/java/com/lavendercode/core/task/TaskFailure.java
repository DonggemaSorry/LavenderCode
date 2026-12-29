package com.lavendercode.core.task;

/** Carries the terminal reason across inline, virtual-thread and adopted task boundaries. */
public final class TaskFailure extends IllegalStateException {
    private final TaskStatus status;

    public TaskFailure(TaskStatus status, String message) {
        super(message);
        if (status == TaskStatus.RUNNING || status == TaskStatus.COMPLETED || status == null) {
            throw new IllegalArgumentException("Expected a non-successful terminal state");
        }
        this.status = status;
    }

    public TaskStatus status() { return status; }

    public String toolCategory() {
        return switch (status) {
            case LIMIT_REACHED -> "SUBAGENT_LIMIT";
            case TRUNCATED -> "SUBAGENT_TRUNCATED";
            case FILTERED -> "SUBAGENT_FILTERED";
            case INCOMPLETE -> "SUBAGENT_INCOMPLETE";
            case TIMED_OUT -> "TIMEOUT";
            case CANCELLED -> "CANCELLED_UNCERTAIN";
            default -> "SUBAGENT_ERROR";
        };
    }
}
