package com.lavendercode.core.task;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;

class TaskManagerTest {

    @Test void completedTasksAreBoundedButLiveWorkersAndLatestAliasesSurvive() throws Exception {
        var tasks = new TaskManager();
        var release = new CountDownLatch(1);
        String live = tasks.launch(() -> {
            release.await(20, TimeUnit.SECONDS);
            return "running";
        }, "running");
        try {
            String first = tasks.launch(() -> "first", "repeat");
            assertThat(tasks.awaitTermination(first, 2000)).isTrue();
            for (int i = 0; i < 127; i++) {
                String id = tasks.launch(() -> "done", "task" + i);
                assertThat(tasks.awaitTermination(id, 2000)).isTrue();
            }
            String latest = tasks.launch(() -> "second", "repeat");
            assertThat(tasks.awaitTermination(latest, 2000)).isTrue();
            assertThat(tasks.list()).hasSize(129);
            assertThat(tasks.get(first)).isNull();
            assertThat(tasks.findByName("repeat").id()).isEqualTo(latest);
            assertThat(tasks.get(live).status()).isEqualTo(TaskStatus.RUNNING);
        } finally {
            release.countDown();
        }
        assertThat(tasks.awaitTermination(live, 2000)).isTrue();
        assertThat(tasks.list()).hasSize(128);
        assertThat(tasks.findByName("task0")).isNull();
    }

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
