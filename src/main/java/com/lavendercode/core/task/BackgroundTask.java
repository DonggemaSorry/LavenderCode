package com.lavendercode.core.task;

import com.lavendercode.core.provider.Message;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public record BackgroundTask(
    String id,
    String name,
    TaskStatus status,
    Instant startTime,
    Instant endTime,
    String result,
    String error,
    AtomicBoolean cancelFlag,
    List<Message> conversation,
    Origin origin,
    String sessionId
) {
    /** Keep delegation identity out of model-generated text and tool arguments. */
    public record Origin(String role, String team, String model) {
        public Origin(String role, String team) { this(role, team, null); }
    }

    public BackgroundTask(String id, String name, TaskStatus status, Instant startTime,
                          Instant endTime, String result, String error, AtomicBoolean cancelFlag,
                          List<Message> conversation, Origin origin) {
        this(id, name, status, startTime, endTime, result, error, cancelFlag, conversation, origin, "");
    }

    public BackgroundTask(String id, String name, TaskStatus status, Instant startTime,
                          Instant endTime, String result, String error, AtomicBoolean cancelFlag, List<Message> conversation) {
        this(id, name, status, startTime, endTime, result, error, cancelFlag, conversation, null);
    }

    public BackgroundTask(String id, String name, TaskStatus status, Instant startTime,
                          Instant endTime, String result, String error, AtomicBoolean cancelFlag) {
        this(id, name, status, startTime, endTime, result, error, cancelFlag, null);
    }

    public boolean isTerminated() {
        return status != TaskStatus.RUNNING;
    }
}
