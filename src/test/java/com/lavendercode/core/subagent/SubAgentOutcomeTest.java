package com.lavendercode.core.subagent;

import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.Options;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.task.*;
import com.lavendercode.core.tool.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.*;

class SubAgentOutcomeTest {
    @TempDir Path root;
    private final TaskManager tasks = new TaskManager();
    private final AtomicInteger closed = new AtomicInteger();

    private SubAgentServices services(String kind) {
        var catalog = new AgentCatalog();
        catalog.register(new AgentDefinition("reviewer", "", List.of(), List.of(), "inherit", 1,
            null, false, "", "", AgentCatalog.Source.PROJECT));
        LlmProvider fake = new LlmProvider() {
            public String protocol() { return "offline"; }
            public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
                List<StreamEvent> events = switch (kind) {
                    case "provider" -> List.of(new StreamEvent.StreamError("offline-503", 503));
                    case "timeout" -> List.of(new StreamEvent.StreamError("deadline", 408));
                    case "socket" -> List.of(StreamEvent.StreamError.connectionFailure(new java.net.SocketTimeoutException()));
                    case "eof" -> List.of(new StreamEvent.ContentDelta("partial"));
                    case "limit" -> List.of(new StreamEvent.ToolCallEnd("id","unknown", Map.of()),
                        new StreamEvent.StreamComplete());
                    default -> List.of(new StreamEvent.ContentDelta("Error: legitimate answer"), new StreamEvent.StreamComplete());
                };
                return new StreamEventIterator() {
                    final Iterator<StreamEvent> it = events.iterator();
                    public StreamEvent next() {return it.next();}
                    public boolean hasNext(){return it.hasNext();}
                    public void close(){closed.incrementAndGet();}
                };
            }
        };
        return new SubAgentServices(catalog, fake, null, root, new Options(), null, null, tasks,
            null, new ForegroundSubAgentTracker(), List::of);
    }

    @ParameterizedTest
    @CsvSource({"provider,FAILED,SUBAGENT_ERROR","eof,FAILED,SUBAGENT_ERROR",
        "limit,LIMIT_REACHED,SUBAGENT_LIMIT","timeout,TIMED_OUT,TIMEOUT","socket,TIMED_OUT,TIMEOUT"})
    void foregroundAndBackgroundAgreeOnFailure(String kind, String status, String code) throws Exception {
        var tool = new AgentTool(services(kind));
        var input = new HashMap<String,Object>(Map.of("prompt","review", "description","check","subagent_type","reviewer"));
        var result = tool.execute(input);
        assertThat(result.success()).isFalse();
        assertThat(result.errorCategory()).isEqualTo(code);
        var done = new CompletableFuture<BackgroundTask>();
        tasks.subscribeDone(done::complete);
        input.put("run_in_background",true);
        assertThat(tool.execute(input).success()).isTrue();
        var task = done.get(5, TimeUnit.SECONDS);
        assertThat(task.status().name()).isEqualTo(status);
        assertThat(task.result()).isNull();
        assertThat(task.error()).isNotBlank();
        assertThat(task.conversation()).isNotEmpty();
        assertThat(tasks.findByName("check")).isNull();
        assertThat(TaskNotificationFormatter.format(task)).contains(status.toLowerCase(Locale.ROOT));
        assertThat(new TaskGetTool(tasks).execute(Map.of("task_id",task.id())).content()).contains("status="+status);
        assertThat(closed.get()).isEqualTo(2);
    }

    @Test void legitimateAnswerIsNotClassifiedByItsPrefix() throws Exception {
        var tool = new AgentTool(services("success"));
        var done = new CompletableFuture<BackgroundTask>();
        tasks.subscribeDone(done::complete);
        tool.execute(Map.of("prompt","x","description","check","subagent_type","reviewer","run_in_background",true));
        var task = done.get(5,TimeUnit.SECONDS);
        assertThat(task.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(task.result()).isEqualTo("Error: legitimate answer");
    }

    @Test void adoptionPreservesLimitCause() throws Exception {
        var svc = services("limit");
        var tracker = svc.foregroundTracker();
        var done = new CompletableFuture<BackgroundTask>();
        tasks.subscribeDone(done::complete);
        var def = svc.catalog().resolve("reviewer");
        var flag = new AtomicBoolean();
        var future = new CompletableFuture<String>();
        var run = new ForegroundSubAgentTracker.ForegroundRun("check",def,"review",flag,future,null,null);
        tracker.register(run);
        tracker.adoptToBackground(tasks,"check");
        try {
            future.complete(SubAgentLauncher.runDefinedInline(svc,def,"review",flag));
        } catch (RuntimeException e) {
            future.completeExceptionally(e);
        }
        assertThat(done.get(5,TimeUnit.SECONDS).status().name()).isEqualTo("LIMIT_REACHED");
    }

    @Test void newestFailedRunCannotSilentlyResumeOlderSuccess() throws Exception {
        var completed = new LinkedBlockingQueue<BackgroundTask>();
        tasks.subscribeDone(completed::add);
        tasks.launch(() -> "previous","same");
        assertThat(completed.poll(5,TimeUnit.SECONDS)).isNotNull();
        tasks.launch(() -> { throw new IllegalStateException("latest failed"); },"same");
        assertThat(completed.poll(5,TimeUnit.SECONDS)).isNotNull();
        assertThat(tasks.findByName("same")).isNull();
    }
}
