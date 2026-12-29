package com.lavendercode.chat.terminal;

import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.provider.LlmProvider;
import com.lavendercode.core.provider.Message;
import com.lavendercode.core.provider.Role;
import com.lavendercode.core.task.BackgroundTask;
import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.team.Mailbox;
import com.lavendercode.core.team.TeamManager;
import com.lavendercode.core.team.TeammateContext;
import com.lavendercode.core.tool.TeamSendMessageTool;
import com.lavendercode.core.tool.SendMessageTool;
import com.lavendercode.core.tool.TaskGetTool;
import com.lavendercode.core.tool.TaskListTool;
import com.lavendercode.core.tool.TaskStopTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TaskSessionIsolationTest {
    @TempDir Path root;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final BlockingQueue<BackgroundTask> completed = new LinkedBlockingQueue<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private NetworkOrchestrator app;
    private TaskManager tasks;
    private InMemorySessionManager session;

    @BeforeEach
    void setUp() throws Exception {
        for (String id : List.of("first", "second")) {
            Path dir = Files.createDirectories(root.resolve(".lavendercode/sessions").resolve(id));
            Files.writeString(dir.resolve("conversation.jsonl"),
                "{\"role\":\"user\",\"content\":\"" + id + "\"}\n");
        }
        var render = new LinkedBlockingQueue<RenderEvent>();
        var config = new LlmConfig(List.of(ProviderConfig.of("demo", "openai", "offline",
            "http://127.0.0.1", "placeholder", null)), null);
        session = new InMemorySessionManager();
        app = new NetworkOrchestrator(new DeltaBuffer(timer, render), render, new LinkedBlockingQueue<>(),
            session, mock(LlmProvider.class), "demo", "offline", config, timer, root, null);
        tasks = app.subAgentServices().taskManager();
        tasks.subscribeDone(completed::add);
        resume("first");
    }

    private void resume(String id) {
        app.handleResumeSession(id);
        assertThat(session.getHistory().getFirst().content()).isEqualTo(id);
    }

    private BackgroundTask finished() throws Exception {
        var task = completed.poll(10, TimeUnit.SECONDS);
        assertThat(task).isNotNull();
        return task;
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        timer.shutdownNow();
    }

    @ParameterizedTest
    @CsvSource({"clear,false", "clear,true", "resume,false", "resume,true"})
    void resultsWaitForTheirOriginalSession(String action, boolean late) throws Exception {
        tasks.launch(() -> {
            if (late && !release.await(10, TimeUnit.SECONDS)) throw new TimeoutException();
            return "first-only";
        }, "build");
        if (!late) finished();
        if ("clear".equals(action)) {
            new CommandContextImpl(app, null, root).clearAndNewSession();
        } else {
            resume("second");
        }
        release.countDown();
        if (late) finished();
        assertThat(app.taskNotificationQueue().drain()).isEmpty();
        resume("first");
        assertThat(app.taskNotificationQueue().drain()).singleElement().asString().contains("first-only");
        assertThat(app.taskNotificationQueue().drain()).isEmpty();
    }

    @Test
    void runningTaskCannotBeListedReadOrStoppedByAnotherSession() throws Exception {
        String id = tasks.launch(() -> { release.await(10, TimeUnit.SECONDS); return "private"; }, "private-job");
        var input = Map.<String, Object>of("task_id", id);
        resume("second");
        assertThat(new TaskListTool(tasks).execute(Map.of()).content()).doesNotContain(id, "private-job");
        assertThat(new TaskGetTool(tasks).execute(input).errorCategory()).isEqualTo("NOT_FOUND");
        assertThat(new TaskStopTool(tasks).execute(input).errorCategory()).isEqualTo("NOT_FOUND");
        resume("first");
        assertThat(new TaskListTool(tasks).execute(Map.of()).content()).contains(id);
        assertThat(new TaskGetTool(tasks).execute(input).success()).isTrue();
        assertThat(new TaskStopTool(tasks).execute(input).success()).isTrue();
        release.countDown();
        assertThat(finished().cancelFlag().get()).isTrue();
    }

    @Test
    void sameNameDoesNotLeakFollowUpHistoryOrShadowTheOriginal() throws Exception {
        tasks.launch(() -> "old", "job", List.of(new Message(Role.USER, "private")));
        var first = finished();
        resume("second");
        assertThat(tasks.findByName("job")).isNull();
        var follow = new SendMessageTool(tasks, app.subAgentServices());
        assertThat(follow.execute(Map.of("name", "job", "message", "again")).errorCategory())
            .isEqualTo("NOT_FOUND");
        tasks.launch(() -> "new", "job");
        assertThat(finished().id()).isNotEqualTo(first.id());
        assertThat(tasks.findByName("job").result()).isEqualTo("new");
        resume("first");
        assertThat(tasks.findByName("job")).isEqualTo(first);
    }

    @Test
    void lateNestedDelegationInheritsTheSubmittingSession() throws Exception {
        tasks.launch(() -> {
            if (!release.await(10, TimeUnit.SECONDS)) throw new TimeoutException();
            tasks.launch(() -> "nested-result", "nested");
            return "outer-result";
        }, "outer");
        resume("second");
        release.countDown();
        finished();
        finished();
        assertThat(app.taskNotificationQueue().drain()).isEmpty();
        assertThat(tasks.findByName("nested")).isNull();
        resume("first");
        assertThat(app.taskNotificationQueue().drain()).hasSize(2);
        assertThat(tasks.findByName("nested").result()).isEqualTo("nested-result");
    }

    @Test
    void missingTranscriptLeavesHistoryAndTaskScopeIntact() throws Exception {
        tasks.launch(() -> "keep-result", "job");
        finished();
        app.handleResumeSession("no-such-session");
        assertThat(session.getHistory()).extracting(Message::content).contains("first");
        assertThat(app.taskNotificationQueue().drain()).singleElement().asString().contains("keep-result");
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void leadMailboxDoesNotClaimOtherSessionsMessages() throws Exception {
        var teams = new TeamManager(root, null, tasks, null);
        String key = "LAVENDERCODE_TEAM_BACKEND";
        String previous = System.setProperty(key, "in-process");
        Mailbox mailbox;
        try {
            mailbox = new Mailbox(teams.create("demo", "").configDir());
        } finally {
            if (previous == null) System.clearProperty(key);
            else System.setProperty(key, previous);
        }
        var tool = new TeamSendMessageTool(teams);
        var received = new ArrayList<InputEvent.TeamUpdate>();
        try (var watcher = new LeadMailWatcher(teams, received::add)) {
            tasks.launch(() -> {
                if (!release.await(10, TimeUnit.SECONDS)) throw new TimeoutException();
                TeammateContext.set(new TeammateContext("demo", "worker", "member-id", false));
                try {
                    var sent = tool.execute(Map.of("to", "lead", "summary", "work", "message", "first-only"));
                    return sent.success() ? "sent" : sent.summary();
                } finally {
                    TeammateContext.clear();
                }
            }, "worker");
            resume("second");
            release.countDown();
            assertThat(finished().result()).isEqualTo("sent");
            watcher.pollOnce();
            assertThat(received).isEmpty();
            assertThat(mailbox.readUnread("lead")).hasSize(1);
            resume("first");
            watcher.pollOnce();
            watcher.pollOnce();
            assertThat(received).singleElement().satisfies(update -> {
                assertThat(update.sessionId()).isEqualTo("first");
                assertThat(update.reminder()).contains("first-only");
            });
            resume("second");
            app.handleTeamUpdate(received.getFirst());
            assertThat(app.isAgentRunning()).isFalse();
            assertThat(session.getHistory()).extracting(Message::content).containsExactly("second");
            assertThat(mailbox.readUnread("lead")).isEmpty();
        }
    }

    @Test
    void cancellationAndCompletionRaceDeliverExactlyOnceToTheOwningSession() throws Exception {
        String id = tasks.launch(() -> {
            release.await(10, TimeUnit.SECONDS);
            return "first-only";
        }, "racing");
        resume("second");
        var stop = Thread.startVirtualThread(() -> tasks.stop(id));
        release.countDown();
        stop.join();
        var done = finished();
        assertThat(done.sessionId()).isEqualTo("first");
        var queue = app.taskNotificationQueue();
        queue.offer(done);
        assertThat(queue.drain()).isEmpty();
        resume("first");
        assertThat(queue.drain()).hasSize(1);
        assertThat(queue.drain()).isEmpty();
    }

    @Test
    void repeatedDeliveryIsIdempotent() throws Exception {
        tasks.launch(() -> "only-once", "job");
        BackgroundTask task = finished();
        var queue = app.taskNotificationQueue();
        queue.offer(task);
        assertThat(queue.drain()).singleElement().asString().contains("only-once");
        queue.offer(task);
        assertThat(queue.drain()).isEmpty();
    }
}
