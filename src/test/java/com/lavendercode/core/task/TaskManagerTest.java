package com.lavendercode.core.task;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;

class TaskManagerTest {

    @Test
    void launchCompletesInBackground() throws Exception {
        TaskManager mgr = new TaskManager();
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        mgr.subscribeDone(task -> finished.countDown());
        String id = mgr.launch(() -> {
            release.await(5, TimeUnit.SECONDS);
            return "result text";
        }, "my-task");
        try {
            assertThat(mgr.get(id).status()).isEqualTo(TaskStatus.RUNNING);
        } finally {
            release.countDown();
        }
        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(mgr.get(id).status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(mgr.get(id).result()).isEqualTo("result text");
    }

    @Test
    void stopSetsCancelled() throws Exception {
        TaskManager mgr = new TaskManager();
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        mgr.subscribeDone(task -> finished.countDown());
        String id = mgr.launch(() -> {
            release.await(5, TimeUnit.SECONDS);
            return "done";
        }, "slow");
        mgr.stop(id);
        release.countDown();
        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(mgr.get(id).status()).isEqualTo(TaskStatus.CANCELLED);
    }

    @Test
    void stoppingAnAdoptedTaskSignalsTheOriginalExecution() throws Exception {
        var tasks = new TaskManager();
        var cancelled = new AtomicBoolean();
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        tasks.subscribeDone(task -> finished.countDown());
        String id = tasks.adoptRunning("adopted", cancelled, () -> {
            release.await(10, TimeUnit.SECONDS);
            return "done";
        }, null, null);
        try {
            tasks.stop(id);
            assertThat(cancelled).isTrue();
        } finally {
            release.countDown();
        }
        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(tasks.get(id).status()).isEqualTo(TaskStatus.CANCELLED);
    }

    @Test
    void listReturnsAllTasks() {
        TaskManager mgr = new TaskManager();
        mgr.launch(() -> "a", "t1");
        mgr.launch(() -> "b", "t2");
        assertThat(mgr.list()).hasSize(2);
    }
}
