package com.lavendercode.chat.terminal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.chat.session.SessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.memory.MemoryService;
import com.lavendercode.core.permission.HitlChoice;
import com.lavendercode.core.permission.ToolMetadata;
import com.lavendercode.core.prompt.PromptContext;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.tool.ReadFileTool;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolRegistry;
import com.lavendercode.core.tool.WriteFileTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class NetworkOrchestratorTest {

    private BlockingQueue<InputEvent> inputQueue;
    private BlockingQueue<RenderEvent> renderQueue;
    private ScheduledExecutorService scheduler;
    private DeltaBuffer deltaBuffer;
    private SessionManager sessionManager;
    private LlmProvider provider;
    private NetworkOrchestrator orchestrator;
    private LlmConfig config;

    @TempDir
    Path projectRoot;

    @BeforeEach
    void setUp() {
        inputQueue = new LinkedBlockingQueue<>();
        renderQueue = new LinkedBlockingQueue<>();
        scheduler = Executors.newSingleThreadScheduledExecutor();
        deltaBuffer = new DeltaBuffer(scheduler, renderQueue);
        sessionManager = new InMemorySessionManager();
        provider = mock(LlmProvider.class);
        when(provider.protocol()).thenReturn("openai-compatible");
        config = new LlmConfig(
            List.of(ProviderConfig.of("openai-compatible", "openai-compatible", "gpt-4", "http://localhost", "key", null)), null);

        orchestrator = new NetworkOrchestrator(
            deltaBuffer, renderQueue, inputQueue,
            sessionManager, provider, "test-provider", "gpt-4", config,
            scheduler, projectRoot
        );
        var defs = BuiltinCommandRegistrar.builtinCommands();
        var registry = new com.lavendercode.core.command.CommandRegistry(defs);
        BuiltinCommandRegistrar.bindRegistry(registry);
        var ctx = new CommandContextImpl(orchestrator, null, null);
        orchestrator.bindCommandSystem(registry, ctx);
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdownNow();
        new Thread(() -> {
            try { inputQueue.put(new InputEvent.Shutdown()); } catch (InterruptedException e) {}
        }).start();
    }

    private RenderEvent pollUntil(Class<? extends RenderEvent> type) throws InterruptedException {
        RenderEvent event;
        while ((event = renderQueue.poll(2, TimeUnit.SECONDS)) != null) {
            if (type.isInstance(event)) return event;
        }
        return null;
    }

    @Test
    void sendMessageShouldPutAddUserMessage() throws Exception {
        new Thread(orchestrator::run).start();

        inputQueue.put(new InputEvent.SendMessage("hello"));

        RenderEvent event = pollUntil(RenderEvent.AddUserMessage.class);
        assertThat(event).isNotNull();
        assertThat(((RenderEvent.AddUserMessage) event).text()).isEqualTo("hello");
    }

    @Test
    void mainAgentStopsAfterOneHundredTwentyToolRounds() throws Exception {
        Files.writeString(projectRoot.resolve("example.txt"), "example");
        var readTool = new ReadFileTool(10);
        var previousTool = ToolRegistry.get(readTool.name());
        ToolRegistry.register(readTool);

        // A different requested range each round still reaches the global ceiling.
        var offsets = new java.util.concurrent.atomic.AtomicInteger();
        when(provider.streamChat(anyList(), any(), anyList(), any()))
            .thenAnswer(invocation -> streamIterator(List.of(
                new StreamEvent.ToolCallEnd("read-example", readTool.name(),
                    Map.of("path", "example.txt", "offset", offsets.incrementAndGet())),
                new StreamEvent.StreamComplete())));

        Thread thread = Thread.startVirtualThread(orchestrator::run);
        try {
            inputQueue.put(new InputEvent.SendMessage("read the example"));

            assertThat(pollUntil(RenderEvent.AddSystemMessage.class))
                .isEqualTo(new RenderEvent.AddSystemMessage("[已达迭代上限]"));
            verify(provider, times(120)).streamChat(anyList(), any(), anyList(), any());
        } finally {
            inputQueue.offer(new InputEvent.Shutdown());
            thread.join(2_000);
            if (previousTool == null) {
                ToolRegistry.unregister(readTool.name());
            } else {
                ToolRegistry.register(previousTool);
            }
        }
    }

    @Test
    void unchangedReadLoopStopsAtFourInsteadOfTheGlobalCeiling() throws Exception {
        Files.writeString(projectRoot.resolve("example.txt"), "example");
        var previous = ToolRegistry.get("read_file");
        ToolRegistry.register(new ReadFileTool());
        when(provider.streamChat(anyList(), any(), anyList(), any())).thenAnswer(i -> streamIterator(List.of(
                new StreamEvent.ToolCallEnd("read", "read_file", Map.of("path", "example.txt")),
                new StreamEvent.StreamComplete())));
        Thread thread = Thread.startVirtualThread(orchestrator::run);
        try {
            inputQueue.put(new InputEvent.SendMessage("read"));
            assertThat(pollUntil(RenderEvent.AddSystemMessage.class)).isInstanceOfSatisfying(
                    RenderEvent.AddSystemMessage.class, msg -> assertThat(msg.text()).contains("反复相同"));
            verify(provider, times(4)).streamChat(anyList(), any(), anyList(), any());
        } finally {
            inputQueue.offer(new InputEvent.Shutdown());
            thread.join(2_000);
            if (previous == null) ToolRegistry.unregister("read_file");
            else ToolRegistry.register(previous);
        }
    }

    @Test void firstVisibleChunkReachesTheQueueWithoutWaitingForTimerOrEndOfStream() throws Exception {
        var release = new CountDownLatch(1);
        var blocked = new CountDownLatch(1);
        scheduler.execute(() -> {
            blocked.countDown();
            try { release.await(8, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        assertThat(blocked.await(3, TimeUnit.SECONDS)).isTrue();
        when(provider.streamChat(any(), any(), any(), any())).thenReturn(new StreamEventIterator() {
            int n;
            public boolean hasNext() { return n < 5; }
            public StreamEvent next() {
                if (++n == 5) {
                    try { release.await(8, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                    return new StreamEvent.StreamComplete();
                }
                return new StreamEvent.ContentDelta(List.of(" ", "first", " and ", "last").get(n - 1));
            }
            public void close() {}
        });
        Thread thread = Thread.startVirtualThread(orchestrator::run);
        try {
            inputQueue.put(new InputEvent.SendMessage("show"));
            assertThat(pollUntil(RenderEvent.AppendToMessage.class)).isEqualTo(new RenderEvent.AppendToMessage(" first"));
            release.countDown();
            assertThat(pollUntil(RenderEvent.AppendToMessage.class)).isEqualTo(new RenderEvent.AppendToMessage(" and last"));
            assertThat(pollUntil(RenderEvent.FinalizeMessage.class)).isNotNull();
        } finally {
            release.countDown();
            inputQueue.offer(new InputEvent.Shutdown());
            thread.join(3000);
        }
    }

    @Test
    void modelClaimWithNoToolEvidenceIsLabelledAsAnAnswer() throws Exception {
        when(provider.streamChat(any(), any(), any(), any()))
                .thenReturn(completingIterator("已经修复，全部测试通过"));
        Thread thread = Thread.startVirtualThread(orchestrator::run);
        try {
            inputQueue.put(new InputEvent.SendMessage("check"));
            var statuses = new java.util.ArrayList<String>();
            RenderEvent event;
            while ((event = renderQueue.poll(4, TimeUnit.SECONDS)) != null && !(event instanceof RenderEvent.FinalizeMessage)) {
                if (event instanceof RenderEvent.StatusUpdate update && update.statusText() != null)
                    statuses.add(update.statusText());
            }
            assertThat(event).isInstanceOf(RenderEvent.FinalizeMessage.class);
            assertThat(statuses.getLast()).contains("回答结束").doesNotContain("验收通过", "已完成");
        } finally {
            inputQueue.offer(new InputEvent.Shutdown());
            thread.join(2_000);
        }
    }

    @Test
    void completionReportsActualFileWritesAndMissingVerification() throws Exception {
        var tool = new WriteFileTool();
        var previous = ToolRegistry.get(tool.name());
        ToolRegistry.register(tool);
        orchestrator.modeManager.cycleMode();
        var write = streamIterator(List.of(new StreamEvent.ToolCallEnd("write", tool.name(),
            Map.of("path", "result.txt", "content", "hello")), new StreamEvent.StreamComplete()));
        var done = completingIterator("已完成");
        when(provider.streamChat(anyList(), any(), anyList(), any())).thenReturn(write, done);
        Thread thread = Thread.startVirtualThread(orchestrator::run);
        try {
            inputQueue.put(new InputEvent.SendMessage("write a file"));

            assertThat(pollUntil(RenderEvent.AddSystemMessage.class))
                .isInstanceOfSatisfying(RenderEvent.AddSystemMessage.class, event ->
                    assertThat(event.text()).contains("result.txt", "尚未验证"));
            assertThat(Files.readString(projectRoot.resolve("result.txt"))).isEqualTo("hello");
        } finally {
            inputQueue.offer(new InputEvent.Shutdown());
            thread.join(2_000);
            if (previous == null) ToolRegistry.unregister(tool.name());
            else ToolRegistry.register(previous);
        }
    }

    @Test
    void restoredTaskWithUnconfirmedOperationsRequiresExplicitInspection() throws Exception {
        Path previous = projectRoot.resolve(".lavendercode/sessions/previous");
        Files.createDirectories(previous);
        Files.writeString(previous.resolve("conversation.jsonl"), "");
        new ObjectMapper().writeValue(previous.resolve("task-progress.json").toFile(), Map.of(
            "request", "finish the fix", "directory", projectRoot.toAbsolutePath().normalize().toString(),
            "finished", false, "completedBatches", 1,
            "completed", List.of("write_file result.txt · 成功"),
            "pending", List.of("execute_command mvn test"), "uncertain", List.of(),
            "evidence", Map.of("files", List.of("result.txt"), "checks", List.of(), "checksBeforeLastEdit", 0)));

        orchestrator.handleResumeSession("previous");
        assertThat(renderQueue).anySatisfy(event -> assertThat(event)
            .isInstanceOfSatisfying(RenderEvent.AddSystemMessage.class, message ->
                assertThat(message.text()).contains("finish the fix", "result.txt", "/continue --checked")));
        verify(provider, never()).streamChat(anyList(), any(), anyList(), any());

        renderQueue.clear();
        var response = completingIterator("done");
        when(provider.streamChat(anyList(), any(), anyList(), any())).thenReturn(response);
        Thread thread = Thread.startVirtualThread(orchestrator::run);
        try {
            inputQueue.put(new InputEvent.ExecuteCommand("/continue"));
            assertThat(pollUntil(RenderEvent.AddSystemMessage.class))
                .isInstanceOfSatisfying(RenderEvent.AddSystemMessage.class, event ->
                    assertThat(event.text()).contains("核查", "mvn test"));
            verify(provider, never()).streamChat(anyList(), any(), anyList(), any());

            inputQueue.put(new InputEvent.ExecuteCommand("/continue --checked"));
            assertThat(pollUntil(RenderEvent.FinalizeMessage.class)).isNotNull();
            var checkpoint = new ObjectMapper().readTree(previous.resolve("task-progress.json").toFile());
            // --checked acknowledges the interrupted command, it cannot certify a passing test.
            assertThat(checkpoint.path("finished").asBoolean()).isFalse();
            assertThat(checkpoint.path("pending").size()).isZero();
            assertThat(checkpoint.path("inspected").toString()).contains("mvn test");
            assertThat(pollUntil(RenderEvent.AddSystemMessage.class))
                .isInstanceOfSatisfying(RenderEvent.AddSystemMessage.class, event ->
                    assertThat(event.text()).contains("/continue", "尚未验证"));
            assertThat(sessionManager.getHistory().stream().map(Message::content))
                .anySatisfy(content -> assertThat(content).contains("finish the fix", "result.txt", "mvn test"));
        } finally {
            inputQueue.offer(new InputEvent.Shutdown());
            thread.join(2_000);
        }
    }

    @Test
    void clearCommandShouldPutClearChat() throws Exception {
        new Thread(orchestrator::run).start();

        inputQueue.put(new InputEvent.ExecuteCommand("/clear"));

        RenderEvent event = pollUntil(RenderEvent.ClearChat.class);
        assertThat(event).isNotNull();
        assertThat(event).isInstanceOf(RenderEvent.ClearChat.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"clear", "resume"})
    void changingConversationDiscardsInteractiveApprovals(String action) throws Exception {
        var pipeline = orchestrator.subAgentServices().parentPipeline();
        var ctx = ToolMetadata.from(
            new ToolCall("1", "execute_command", Map.of("command", "git status")), projectRoot);
        var cancel = new AtomicBoolean();
        Thread thread = Thread.startVirtualThread(orchestrator::run);
        try {
            var first = CompletableFuture.supplyAsync(() -> pipeline.evaluate(ctx, cancel));
            var firstPrompt = (RenderEvent.PermissionPrompt) pollUntil(RenderEvent.PermissionPrompt.class);
            assertThat(firstPrompt).isNotNull();
            inputQueue.put(new InputEvent.HitlChoice(firstPrompt.future(), HitlChoice.ALLOW_SESSION));
            assertThat(first.get(2, TimeUnit.SECONDS).allowed()).isTrue();
            var repeat = CompletableFuture.supplyAsync(() -> pipeline.evaluate(ctx, cancel));
            assertThat(repeat.get(2, TimeUnit.SECONDS).allowed()).isTrue();

            if ("clear".equals(action)) {
                inputQueue.put(new InputEvent.ExecuteCommand("/clear"));
                assertThat(pollUntil(RenderEvent.ClearChat.class)).isNotNull();
            } else {
                var transcript = projectRoot.resolve(".lavendercode/sessions/prior/conversation.jsonl");
                Files.createDirectories(transcript.getParent());
                Files.writeString(transcript, "");
                inputQueue.put(new InputEvent.ResumeSession("prior"));
                assertThat(pollUntil(RenderEvent.FinalizeMessage.class)).isNotNull();
            }

            var afterSwitch = CompletableFuture.supplyAsync(() -> pipeline.evaluate(ctx, cancel));
            var nextPrompt = (RenderEvent.PermissionPrompt) pollUntil(RenderEvent.PermissionPrompt.class);
            assertThat(nextPrompt).isNotNull();
            inputQueue.put(new InputEvent.HitlChoice(firstPrompt.future(), HitlChoice.ALLOW_SESSION));
            inputQueue.put(new InputEvent.HitlChoice(nextPrompt.future(), HitlChoice.DENY));
            assertThat(afterSwitch.get(2, TimeUnit.SECONDS).denied()).isTrue();
            assertThat(projectRoot.resolve(".lavendercode/permissions.local.yaml")).doesNotExist();
        } finally {
            cancel.set(true);
            inputQueue.put(new InputEvent.Shutdown());
            thread.join(2_000);
        }
    }

    @Test
    void exitCommandShouldPutShutdown() throws Exception {
        new Thread(orchestrator::run).start();
        inputQueue.put(new InputEvent.ExecuteCommand("/exit"));

        RenderEvent event = pollUntil(RenderEvent.Shutdown.class);
        assertThat(event).isNotNull();
        assertThat(event).isInstanceOf(RenderEvent.Shutdown.class);
    }

    @Test
    void helpCommandShouldPutSystemMessage() throws Exception {
        new Thread(orchestrator::run).start();

        inputQueue.put(new InputEvent.ExecuteCommand("/help"));

        RenderEvent event = pollUntil(RenderEvent.AddSystemMessage.class);
        assertThat(event).isNotNull();
        assertThat(((RenderEvent.AddSystemMessage) event).text()).contains("/exit");
    }

    @Test
    void sendMessageInjectsFileInstructionsAndMemoryIntoSystemPrompt() throws Exception {
        when(provider.streamChat(any(), any(), any(), any())).thenReturn(completingIterator("ok"));
        NetworkOrchestrator withInstructions = new NetworkOrchestrator(
            deltaBuffer, renderQueue, inputQueue,
            sessionManager, provider, "test-provider", "gpt-4", config,
            scheduler, projectRoot,
            com.lavendercode.core.context.NoOpContextManager.INSTANCE,
            "File instructions.",
            () -> "Memory index."
        );
        Thread thread = new Thread(withInstructions::run);
        thread.start();

        inputQueue.put(new InputEvent.SendMessage("hello"));

        var promptCaptor = org.mockito.ArgumentCaptor.forClass(PromptContext.class);
        verify(provider, timeout(2_000)).streamChat(any(), any(), any(), promptCaptor.capture());
        String stablePrompt = promptCaptor.getValue().stablePrompt();
        assertThat(stablePrompt).containsSubsequence(
            "Text Output",
            "File instructions.",
            "Memory index.");

        inputQueue.put(new InputEvent.Shutdown());
        thread.join(2_000);
    }

    @Test
    void memoryUpdateBilledEvenIfItFailsAfterUsageWasReported() throws Exception {
        var failure = mock(StreamEventIterator.class);
        when(failure.hasNext()).thenReturn(true, true, false);
        when(failure.next()).thenReturn(new StreamEvent.Usage(9, 1), new StreamEvent.StreamError("bad", 400));
        var first = completingIterator("ok");
        when(provider.streamChat(any(), any(), any(), any())).thenReturn(first, failure);
        var recorded = new CountDownLatch(1);
        var memory = new MemoryService(projectRoot, projectRoot) {
            @Override public void maybeUpdateAsync(LlmProvider provider, LlmConfig config,
                    List<Message> recent, int turn, String prompt, Consumer<MemoryService.UpdateFailure> callback) {
                super.maybeUpdateAsync(provider, config, recent, turn, prompt, ignored -> recorded.countDown());
            }
        };
        var app = new NetworkOrchestrator(deltaBuffer, renderQueue, inputQueue, sessionManager, provider,
            "test-provider", "gpt-4", config, scheduler, projectRoot,
            com.lavendercode.core.context.NoOpContextManager.INSTANCE, "", memory);
        var thread = new Thread(app::run);
        thread.start();
        try {
            inputQueue.put(new InputEvent.SendMessage("remember this"));
            assertThat(recorded.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(app.tokenAccumulator.report()).contains("记忆 10");
        } finally {
            inputQueue.put(new InputEvent.Shutdown());
            thread.join(3000);
        }
    }

    @Test
    void completeEventTriggersMemoryUpdateWithLastUserMessage() throws Exception {
        when(provider.streamChat(any(), any(), any(), any())).thenReturn(completingIterator("ok"));
        RecordingMemoryService memoryService = new RecordingMemoryService(projectRoot);
        NetworkOrchestrator withMemory = new NetworkOrchestrator(
            deltaBuffer, renderQueue, inputQueue,
            sessionManager, provider, "test-provider", "gpt-4", config,
            scheduler, projectRoot,
            com.lavendercode.core.context.NoOpContextManager.INSTANCE,
            "File instructions.",
            memoryService
        );
        Thread thread = new Thread(withMemory::run);
        thread.start();

        inputQueue.put(new InputEvent.SendMessage("remember the build command"));

        assertThat(memoryService.called.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(memoryService.turnCount).isEqualTo(1);
        assertThat(memoryService.lastUserMessage).isEqualTo("remember the build command");
        assertThat(memoryService.history).isNotEmpty();

        inputQueue.put(new InputEvent.Shutdown());
        thread.join(2_000);
    }

    @Test
    void fifthTurnMemoryParseFailureShowsOneNoticeAfterTheChatAndLogsDetails() throws Exception {
        when(provider.streamChat(any(), any(), any(), any())).thenReturn(
            completingIterator("谢谢。"),
            completingIterator("[{\"type\":\"preference\"}]"));
        NetworkOrchestrator withMemory = new NetworkOrchestrator(
            deltaBuffer, renderQueue, inputQueue,
            sessionManager, provider, "test-provider", "gpt-4", config,
            scheduler, projectRoot,
            com.lavendercode.core.context.NoOpContextManager.INSTANCE,
            "",
            new MemoryService(projectRoot, projectRoot)
        );
        withMemory.turnCount = 4;
        Thread thread = new Thread(withMemory::run);
        thread.start();
        try {
            inputQueue.put(new InputEvent.SendMessage("嗯，好样的"));

            assertThat(pollUntil(RenderEvent.FinalizeMessage.class)).isNotNull();
            assertThat(pollUntil(RenderEvent.AddSystemMessage.class))
                .isInstanceOfSatisfying(RenderEvent.AddSystemMessage.class, event ->
                    assertThat(event.text())
                        .contains("记忆未更新", ".lavendercode/logs/memory.log")
                        .doesNotContain("InvalidFormatException", "\n", "\r"));
            assertThat(Files.readString(projectRoot.resolve(".lavendercode/logs/memory.log")))
                .contains("InvalidFormatException", "MemoryService.parseActions");
            assertThat(sessionManager.getHistory()).anySatisfy(message -> {
                assertThat(message.role()).isEqualTo(Role.ASSISTANT);
                assertThat(message.content()).isEqualTo("谢谢。");
            });
        } finally {
            inputQueue.offer(new InputEvent.Shutdown());
            thread.join(2_000);
        }
    }

    private static StreamEventIterator completingIterator(String... chunks) {
        var events = new ArrayList<StreamEvent>();
        for (String chunk : chunks) {
            events.add(new StreamEvent.ContentDelta(chunk));
        }
        events.add(new StreamEvent.StreamComplete());
        return streamIterator(events);
    }

    private static StreamEventIterator streamIterator(List<StreamEvent> events) {
        var iterator = events.iterator();
        return new StreamEventIterator() {
            @Override
            public boolean hasNext() {
                return iterator.hasNext();
            }

            @Override
            public StreamEvent next() {
                return iterator.next();
            }

            @Override
            public void close() {
            }
        };
    }

    private static final class RecordingMemoryService extends MemoryService {
        private final CountDownLatch called = new CountDownLatch(1);
        private volatile int turnCount;
        private volatile String lastUserMessage;
        private volatile List<Message> history = List.of();

        private RecordingMemoryService(Path projectRoot) {
            super(projectRoot, projectRoot);
        }

        @Override
        public void maybeUpdateAsync(LlmProvider provider, LlmConfig config,
                                     List<Message> recentMessages,
                                     int turnCount,
                                     String lastUserMessage,
                                     Consumer<MemoryService.UpdateFailure> onFailure) {
            this.history = recentMessages;
            this.turnCount = turnCount;
            this.lastUserMessage = lastUserMessage;
            called.countDown();
        }
    }
}
