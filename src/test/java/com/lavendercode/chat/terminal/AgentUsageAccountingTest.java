package com.lavendercode.chat.terminal;

import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.config.*;
import com.lavendercode.core.context.*;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.subagent.*;
import com.lavendercode.core.task.*;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentUsageAccountingTest {
    @TempDir Path root;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final ContextManager context = mock(ContextManager.class);
    private final LlmConfig config = new LlmConfig(List.of(
        ProviderConfig.of("test","openai","test-model","http://localhost","offline-key",null)), new Options());
    private final AtomicReference<Consumer<ContextEvent>> events = new AtomicReference<>();
    private NetworkOrchestrator app;
    private final InMemorySessionManager session = new InMemorySessionManager();
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicReference<String> scenario = new AtomicReference<>("normal");
    private final LlmProvider model = new LlmProvider() {
        public String protocol(){return "openai";}
        public StreamEventIterator streamChat(List<Message> history, LlmConfig cfg) {
            int n = attempts.incrementAndGet();
            return switch (scenario.get()) {
                case "retry" -> n == 1 ? stream(new StreamEvent.Usage(20,2),
                    new StreamEvent.StreamError("busy",503)) : stream(new StreamEvent.Usage(10,1),new StreamEvent.ContentDelta("ok"),done());
                case "absent" -> stream(new StreamEvent.ContentDelta("ok"), done());
                case "truncated" -> stream(new StreamEvent.ContentDelta("partial"),new StreamEvent.Usage(10,2));
                case "open-failed" -> throw new IllegalStateException("no connection");
                case "zero" -> stream(new StreamEvent.Usage(0,0),new StreamEvent.ContentDelta("ok"),done());
                case "failure" -> stream(new StreamEvent.Usage(17,3),new StreamEvent.StreamError("error",400));
                default -> stream(new StreamEvent.Usage(10,1,2,3),new StreamEvent.Usage(10,5,2,3),new StreamEvent.ContentDelta("ok"),done());
            };
        }
    };
    private static StreamEvent done(){ return new StreamEvent.StreamComplete(); }
    private static StreamEventIterator stream(StreamEvent... events) {
        return new StreamEventIterator() {
            final java.util.Iterator<StreamEvent> it=List.of(events).iterator();
            public boolean hasNext(){return it.hasNext();}
            public StreamEvent next(){return it.next();}
            public void close(){}
        };
    }
    @BeforeEach void init() {
        doAnswer(inv -> { events.set(inv.getArgument(0));return null; }).when(context).setEventSink(any());
        var render = new LinkedBlockingQueue<RenderEvent>();
        app=new NetworkOrchestrator(new DeltaBuffer(scheduler,render),render,new LinkedBlockingQueue<>(),
            session,model,"mock","test-model",config,scheduler,root,context);
    }
    @AfterEach void shutdown() { scheduler.shutdownNow(); }

    private Callable<String> child() {
        var svc=app.subAgentServices();
        var role=svc.catalog().resolve("general-purpose");
        return SubAgentLauncher.buildWork(svc,role,"task",false,true,List.of(),new AtomicBoolean());
    }
    private String status(){return BuiltinCommandRegistrar.formatStatus(new CommandContextImpl(app,null,root));}
    private void mainRequest(){
        var loop=new ReActLoop(model,new InMemorySessionManager(),null,app.tokenAccumulator,3,2,null);
        loop.setConfig(config,List.of());
        loop.run("answer",e->{});
    }

    @Test void concurrentChildrenCountLastCumulativeUsageOnceWithoutAddingCacheAgain() throws Exception {
        var jobs=new java.util.ArrayList<Future<String>>();
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            for(int i=0;i<32;i++)jobs.add(pool.submit(child()));
            for(var job:jobs)job.get(5,TimeUnit.SECONDS);
        }
        assertThat(attempts.get()).isEqualTo(32);
        assertThat(app.tokenAccumulator.getTotalInput()).isEqualTo(320);
        assertThat(app.tokenAccumulator.getTotalOutput()).isEqualTo(160);
        assertThat(status()).contains("子 Agent","32/32","general-purpose","test-model");
    }
    @Test void includesFailedRetryAndSummaryUsageOnceAndLabelsMissingReports() throws Exception {
        scenario.set("retry");
        mainRequest();
        assertThat(attempts.get()).isEqualTo(2);
        scenario.set("normal");
        child().call();
        events.get().accept(new ContextEvent.Compacted(4000,400,new SummaryUsage(2,1,40,6)));
        events.get().accept(new ContextEvent.CompactFailed("not usable",new SummaryUsage(1,1,50,7)));
        when(context.runCompaction(eq(CompactTrigger.MANUAL),anyList()))
            .thenReturn(new CompactResult(true,5000,700,null,new SummaryUsage(1,1,60,8)));
        app.handleCompact();
        assertThat(app.tokenAccumulator.getTotalInput()).isEqualTo(190);
        assertThat(app.tokenAccumulator.getTotalOutput()).isEqualTo(29);
        assertThat(status()).contains("主请求","重试","摘要","子 Agent","6/7","219");
    }
    @Test void errorUsageAndZeroAreSeparateFromMissingUsage() throws Exception {
        scenario.set("failure");
        assertThatThrownBy(() -> child().call()).isInstanceOf(TaskFailure.class);
        scenario.set("absent"); child().call();
        scenario.set("zero"); child().call();
        assertThat(app.tokenAccumulator.getTotal()).isEqualTo(20);
        assertThat(status()).contains("2/3","未上报");
    }
    @Test void childCreatedBeforeClearNeverBillsTheNewSession() throws Exception {
        var old=child();
        app.tokenAccumulator.reset();
        old.call();
        assertThat(app.tokenAccumulator.getTotal()).isZero();
        child().call();
        assertThat(app.tokenAccumulator.getTotal()).isEqualTo(15);
    }
    @Test void foregroundHandoffCountsOneRequestNotOnePerListener() throws Exception {
        var svc=app.subAgentServices();
        var def=svc.catalog().resolve("general-purpose");
        var response=new CompletableFuture<String>();
        var ready=new CompletableFuture<BackgroundTask>();
        svc.taskManager().subscribeDone(ready::complete);
        svc.foregroundTracker().register(new ForegroundSubAgentTracker.ForegroundRun("a",def,"check",new AtomicBoolean(),response,null,null));
        svc.foregroundTracker().adoptToBackground(svc.taskManager(),"a");
        response.complete(child().call());
        assertThat(ready.get(3,TimeUnit.SECONDS).status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(app.tokenAccumulator.getTotal()).isEqualTo(15);
    }

    @Test void lateCompletionCountsForTheSessionButNotTheNextTask() throws Exception {
        var old=child();
        app.tokenAccumulator.startTask();
        old.call();
        assertThat(app.tokenAccumulator.getTotal()).isZero();
        assertThat(status()).contains("本次会话 15","当前任务 0");
        child().call();
        assertThat(status()).contains("本次会话 30","当前任务 15");
    }

    @Test void exceptionBeforeOpeningStreamIsOneUnreportedAttempt() {
        scenario.set("open-failed");
        assertThatThrownBy(() -> child().call()).hasMessageContaining("no connection");
        assertThat(status()).contains("0/1","未上报");
    }

    @Test void longSessionDoesNotWrapTokenCounters() {
        app.tokenAccumulator.add(Integer.MAX_VALUE, 0);
        app.tokenAccumulator.add(10, 20);
        assertThat(app.tokenAccumulator.getTotal()).isEqualTo(Integer.MAX_VALUE);
        assertThat(status()).contains("2147483677");
    }

    @Test void truncatedMainAnswerCannotCloseCheckpointButItsReportedTokensStillCount() {
        scenario.set("truncated");
        var progress = new TaskProgress(null, "answer", root);
        var loop = new ReActLoop(model, session, null, app.tokenAccumulator, 3, 2, null);
        loop.setConfig(config, List.of());
        loop.setTaskProgress(progress);
        var received = new java.util.ArrayList<AgentEvent>();
        loop.run("answer", received::add);
        assertThat(progress.finished()).isFalse();
        assertThat(received.getLast()).isInstanceOf(AgentEvent.Error.class);
        assertThat(app.tokenAccumulator.getTotal()).isEqualTo(12);
        assertThat(attempts.get()).isOne();
    }

    @Test void resumeCompactsOnlyRestoredMessagesAndAccountsForTheSummary() throws Exception {
        var dir = Files.createDirectories(root.resolve(".lavendercode/sessions/next"));
        String message = "restored ".repeat(60000);
        Files.writeString(dir.resolve("conversation.jsonl"),
            "{\"role\":\"user\",\"content\":\"" + message + "\"}\n");
        app.tokenAccumulator.add(20, 3);
        session.addUserMessage("previous conversation");
        var summarized = new AtomicReference<String>();
        when(context.runCompaction(eq(CompactTrigger.MANUAL), anyList())).thenAnswer(inv -> {
            summarized.set(session.getHistory().getFirst().content().substring(0, 8));
            return new CompactResult(true, 155000, 500, null, new SummaryUsage(1, 1, 21, 5));
        });
        app.handleResumeSession("next");
        verify(context, times(1)).runCompaction(eq(CompactTrigger.MANUAL), anyList());
        assertThat(summarized.get()).isEqualTo("restored");
        assertThat(status()).contains("本次会话 26", "摘要 26");
    }
}
