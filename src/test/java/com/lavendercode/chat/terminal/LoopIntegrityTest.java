package com.lavendercode.chat.terminal;

import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.subagent.SubAgentLoopRunner;
import com.lavendercode.core.task.TaskFailure;
import com.lavendercode.core.task.TaskStatus;
import com.lavendercode.core.tool.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.*;

class LoopIntegrityTest {
    @TempDir Path root;
    private final List<AgentEvent> events = new ArrayList<>();

    @BeforeEach void setup() throws Exception {
        ToolRegistry.clear();
        ToolRegistry.register(new ReadFileTool());
        ToolRegistry.register(new WriteFileTool());
        for (String name : List.of("a", "b", "c")) Files.writeString(root.resolve(name), name);
    }

    @AfterEach void clear() { ToolRegistry.clear(); }

    private static final class Script implements LlmProvider {
        private final IntFunction<List<StreamEvent>> turns;
        int requests;
        Script(IntFunction<List<StreamEvent>> turns) { this.turns = turns; }
        public String protocol() { return "local"; }
        public StreamEventIterator streamChat(List<Message> messages, LlmConfig config) {
            var items = new ArrayList<>(turns.apply(++requests));
            items.add(new StreamEvent.StreamComplete());
            var iterator = items.iterator();
            return new StreamEventIterator() {
                public boolean hasNext() { return iterator.hasNext(); }
                public StreamEvent next() { return iterator.next(); }
                public void close() {}
            };
        }
    }

    private AgentEvent main(Script provider) {
        var loop = new ReActLoop(provider, new InMemorySessionManager(),
                PermissionTestSupport.bypassExecutor(5, 5, root), new TokenAccumulator(), 12, 3, null);
        loop.setConfig(null, ToolRegistry.export());
        loop.run("work", events::add);
        return events.getLast();
    }

    private String child(Script provider) {
        var batch = PermissionTestSupport.bypassExecutor(5, 5, root);
        return new SubAgentLoopRunner(provider, null, (calls, flag) -> batch.execute(calls, e -> {}, flag), 12)
                .runToCompletion(new InMemorySessionManager(), ToolRegistry.export(), "work", new AtomicBoolean());
    }

    private static StreamEvent.ToolCallEnd read(int round, String name) {
        return new StreamEvent.ToolCallEnd("r" + round, "read_file", Map.of("path", name));
    }

    private static StreamEvent.ToolCallEnd write(String id, String name) {
        return new StreamEvent.ToolCallEnd(id, "write_file", Map.of("path", name, "content", "new"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "blank", "duplicate", "conflict", "bad_args", "incomplete"})
    void malformedTurnCannotWriteOrDeclareSuccess(String mode) {
        Script script = new Script(i -> i > 1 ? List.of(new StreamEvent.ContentDelta("done")) : switch (mode) {
            case "empty" -> List.of();
            case "blank" -> List.of(new StreamEvent.ContentDelta("   "));
            case "duplicate" -> List.of(write("same", "x"), write("same", "y"));
            case "conflict" -> List.of(new StreamEvent.ToolCallStart("w", "write_file"),
                    new StreamEvent.ToolCallDelta("w", "{\"path\":\"x\",\"content\":\"new\"}"), read(1, "a"),
                    new StreamEvent.ToolCallEnd("w", "read_file", Map.of()));
            case "bad_args" -> List.of(write("valid", "x"), new StreamEvent.ToolCallStart("r", "read_file"),
                    new StreamEvent.ToolCallDelta("r", "{\"path\":\"a\"} {}"), readEnd("r"));
            default -> List.of(write("valid", "x"), new StreamEvent.ToolCallStart("r", "read_file"));
        });
        assertThat(main(script)).isInstanceOfSatisfying(AgentEvent.Stopped.class,
                stop -> assertThat(stop.reason()).isEqualTo(AgentEvent.StopReason.MODEL_INCOMPLETE));
        assertThat(script.requests).isOne();
        script.requests = 0;
        assertThatThrownBy(() -> child(script)).isInstanceOfSatisfying(TaskFailure.class,
                stop -> assertThat(stop.status()).isEqualTo(TaskStatus.INCOMPLETE));
        assertThat(script.requests).isOne();
        assertThat(root.resolve("x")).doesNotExist();
        assertThat(root.resolve("y")).doesNotExist();
    }

    private static StreamEvent.ToolCallEnd readEnd(String id) {
        return new StreamEvent.ToolCallEnd(id, "read_file", Map.of("path", "a"));
    }

    @ParameterizedTest
    @CsvSource({"a,4", "ab,6", "abc,9"})
    void sameUnchangedReadsStopMainAndChildEvenWhenIdsChange(String sequence, int limit) {
        var script = new Script(i -> List.of(read(i, "" + sequence.charAt((i-1) % sequence.length()))));
        assertThat(main(script)).isInstanceOfSatisfying(AgentEvent.Stopped.class,
                stop -> assertThat(stop.reason().name()).isEqualTo("NO_PROGRESS"));
        assertThat(script.requests).isEqualTo(limit);
        script.requests = 0;
        assertThatThrownBy(() -> child(script)).isInstanceOfSatisfying(TaskFailure.class,
                failure -> assertThat(failure.status()).isEqualTo(TaskStatus.LIMIT_REACHED));
        assertThat(script.requests).isEqualTo(limit);
    }

    @Test void rereadingNewBytesOrWritingBreaksTheCycle() {
        var script = new Script(i -> {
            if (i == 4) return List.of(write("w", "a"));
            if (i == 8) return List.of(new StreamEvent.ContentDelta("checked"));
            return List.of(read(i, "a"));
        });
        assertThat(main(script)).isInstanceOf(AgentEvent.Complete.class);
        assertThat(script.requests).isEqualTo(8);
        assertThat(root.resolve("a")).hasContent("new");
    }

    @Test void childDoesNotRepeatTheSameDeniedActionUntilItsTurnLimit() {
        var script = new Script(i -> List.of(new StreamEvent.ToolCallEnd("id"+i, "nonexistent", Map.of())));
        assertThatThrownBy(() -> child(script)).isInstanceOf(TaskFailure.class);
        assertThat(script.requests).isEqualTo(3);
    }
}
