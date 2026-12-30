package com.lavendercode.core.subagent;

import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.config.*;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.task.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.*;

class SubAgentConcurrencyTest {
    @TempDir Path root;
    private final TaskManager tasks = new TaskManager();
    private final AgentDefinition def = new AgentDefinition("reader", "", List.of(), List.of(),
            "inherit", 2, null, false, null, "read only", null);
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();
    private final AtomicInteger starts = new AtomicInteger();
    private final CountDownLatch entered = new CountDownLatch(4);
    private final CountDownLatch release = new CountDownLatch(1);

    private final LlmProvider provider = new LlmProvider() {
        @Override public String protocol() { return "openai"; }
        @Override public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
            starts.incrementAndGet();
            if ("fail".equals(history.getLast().content())) throw new IllegalStateException("fixture");
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            entered.countDown();
            return new StreamEventIterator() {
                final Iterator<StreamEvent> events = List.<StreamEvent>of(
                    new StreamEvent.ContentDelta("ok"), new StreamEvent.StreamComplete()).iterator();
                public boolean hasNext() {
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("no release");
                    } catch (InterruptedException ex) { throw new AssertionError(ex); }
                    return events.hasNext();
                }
                public StreamEvent next() { return events.next(); }
                public void close() { active.decrementAndGet(); }
            };
        }
    };

    private SubAgentServices services() {
        var config = new LlmConfig(List.of(new ProviderConfig("offline", "openai", "test",
                "http://localhost", "unused", null, 8192)), new Options());
        return new SubAgentServices(new AgentCatalog(), provider, config, root, config.options(),
            null, null, tasks, null, null, List::of);
    }

    private String execute(String task, AtomicBoolean cancel) {
        return services().createRunner(def).runToCompletion(new InMemorySessionManager(), List.of(), task, cancel);
    }

    @Test void allRolesShareFourStreamSlotsAndWaitingCancellationIsNotBilled() throws Exception {
        assertThatThrownBy(() -> execute("fail", new AtomicBoolean())).hasMessage("fixture");
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = new ArrayList<Future<String>>();
            try {
                for (int i = 0; i < 4; i++) first.add(workers.submit(() -> execute("first", new AtomicBoolean())));
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                var cancelled = new AtomicBoolean();
                var queued = workers.submit(() -> execute("queued", cancelled));
                for (int i = 0; i < 12; i++) first.add(workers.submit(() -> execute("next", new AtomicBoolean())));
                assertThatThrownBy(() -> queued.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                cancelled.set(true);
                assertThatThrownBy(() -> queued.get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(TaskFailure.class);
                assertThat(starts).hasValue(5);
            } finally {
                release.countDown();
            }
            for (var reply : first) assertThat(reply.get(3, TimeUnit.SECONDS)).isEqualTo("ok");
        }
        assertThat(active).hasValue(0);
        assertThat(peak).hasValue(4);
        assertThat(tasks.usage().current().requests()).isEqualTo(17);
    }

    @Test void oversizedTaskFailsBeforeProviderInsteadOfTruncatingUserConstraints() {
        release.countDown();
        assertThatThrownBy(() -> execute("x".repeat(80_000), new AtomicBoolean()))
            .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.status()).isEqualTo(TaskStatus.LIMIT_REACHED));
        assertThat(starts).hasValue(0);
        assertThat(tasks.usage().current().requests()).isZero();
    }
}
