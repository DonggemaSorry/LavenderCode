package com.lavendercode.core.team;

import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.provider.Message;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class InProcessBackend implements Backend {
    private final TaskManager taskManager;

    public InProcessBackend(TaskManager taskManager) {
        this.taskManager = taskManager;
    }

    @Override
    public BackendType type() {
        return BackendType.IN_PROCESS;
    }

    @Override
    public SpawnResult spawn(SpawnRequest req) throws IOException {
        return spawn(req, null);
    }

    public SpawnResult spawn(SpawnRequest req, AtomicBoolean cancelFlag) throws IOException {
        return spawn(req, cancelFlag, null);
    }

    public SpawnResult spawn(SpawnRequest req, AtomicBoolean cancelFlag,
                             AtomicReference<List<Message>> conversation) throws IOException {
        if (taskManager == null) {
            throw new IOException("TaskManager 未配置");
        }
        if (req.work() == null) {
            throw new IOException("in-process spawn 需要 work Callable");
        }
        String id = taskManager.launch(req.work(), req.memberName(), null, conversation, cancelFlag,
            new com.lavendercode.core.task.BackgroundTask.Origin(req.agentType(), req.teamName(), req.model()));
        return new SpawnResult("", id);
    }

    @Override
    public void wake(String paneId, String agentId) {
        // no-op
    }

    @Override
    public void kill(String paneId, String agentId) {
        if (taskManager != null && agentId != null) {
            taskManager.stop(agentId);
        }
    }
}
