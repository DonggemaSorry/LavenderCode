package com.lavendercode.core.task;

import com.lavendercode.core.prompt.ReminderText;

public final class TaskNotificationFormatter {

    private TaskNotificationFormatter() {}

    public static String format(BackgroundTask task) {
        String statusWord = switch (task.status()) {
            case COMPLETED -> "completed";
            case FAILED -> "failed";
            case TRUNCATED -> "truncated";
            case FILTERED -> "filtered";
            case INCOMPLETE -> "incomplete";
            case LIMIT_REACHED -> "limit_reached";
            case TIMED_OUT -> "timed_out";
            case CANCELLED -> "cancelled";
            case RUNNING -> "running";
        };
        StringBuilder sb = new StringBuilder();
        sb.append("<task-notification>\n");
        sb.append("Task ").append(ReminderText.field(task.id(), 80))
            .append(" (name=\"").append(ReminderText.field(task.name(), 120)).append("\"): ")
            .append(statusWord).append('\n');
        String detail = task.result() != null && !task.result().isBlank() ? task.result() : task.error();
        if (detail != null && !detail.isBlank()) {
            sb.append("Result: ").append(ReminderText.field(detail, 2048)).append('\n');
            if (detail.length() > 2048) sb.append("Use TaskGet for the full result if still available.\n");
        }
        sb.append("</task-notification>");
        return sb.toString();
    }
}
