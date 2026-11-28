package com.lavendercode.core.tool;

import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.task.TaskStatus;
import org.junit.jupiter.api.*;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

class TaskToolsTest {

    private TaskManager mgr;

    @BeforeEach
    void setup() {
        ToolRegistry.clear();
        mgr = new TaskManager();
        ToolRegistry.register(new TaskListTool(mgr));
        ToolRegistry.register(new TaskGetTool(mgr));
        ToolRegistry.register(new TaskStopTool(mgr));
    }

    @AfterEach
    void cleanup() {
        ToolRegistry.clear();
    }

    @Test
    void taskListShowsActiveTasks() throws Exception {
        mgr.launch(() -> {
            Thread.sleep(300);
            return "done";
        }, "active-one");
        TaskListTool listTool = new TaskListTool(mgr);
        ToolResult r = listTool.execute(Map.of());
        assertThat(r.success()).isTrue();
        assertThat(r.content()).contains("active-one");
        assertThat(r.content()).contains("RUNNING");
    }

    @Test
    void taskGetReturnsDetails() {
        String id = mgr.launch(() -> "result", "named");
        TaskGetTool getTool = new TaskGetTool(mgr);
        ToolResult r = getTool.execute(Map.of("task_id", id));
        assertThat(r.success()).isTrue();
        assertThat(r.content()).contains("named");
    }

    @Test
    void taskStopRequestsCancellation() throws Exception {
        var releaseTask = new CountDownLatch(1);
        var completion = new CompletableFuture<TaskStatus>();
        mgr.subscribeDone(task -> completion.complete(task.status()));
        String id = mgr.launch(() -> {
            releaseTask.await();
            return "done";
        }, "stoppable");

        try {
            var result = new TaskStopTool(mgr).execute(Map.of("task_id", id));
            assertThat(result.success()).isTrue();
        } finally {
            releaseTask.countDown();
        }

        assertThat(completion.get(5, TimeUnit.SECONDS)).isEqualTo(TaskStatus.CANCELLED);
    }
}
