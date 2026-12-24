package com.lavendercode.core.memory;

import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.provider.LlmProvider;
import com.lavendercode.core.provider.Message;
import com.lavendercode.core.provider.Role;
import com.lavendercode.core.provider.StreamEvent;
import com.lavendercode.core.provider.StreamEventIterator;
import com.lavendercode.core.prompt.PromptContext;
import com.lavendercode.core.tool.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MemoryServiceUpdateTest {

    @TempDir
    Path projectRoot;

    @TempDir
    Path userHome;

    @Test
    void appliesCreateUpdateDeleteFromLlmJson() throws Exception {
        MemoryService service = new MemoryService(projectRoot, userHome);
        String createJson = """
            ```json
            [
              {
                "action": "create",
                "level": "project",
                "type": "project_knowledge",
                "title": "Build command",
                "slug": "build_command",
                "filename": "project_knowledge_build_command.md",
                "content": "Use mvn test for verification.\\nMore detail."
              }
            ]
            ```
            """;

        List<MemoryAction> create = service.parseActions(createJson);
        service.applyActions(create);

        Path note = projectRoot.resolve(".lavendercode/memory/project_knowledge_build_command.md");
        Path index = projectRoot.resolve(".lavendercode/memory/MEMORY.md");
        String createdNote = Files.readString(note);
        assertThat(createdNote).contains(
            "type: project_knowledge",
            "title: Build command",
            "created: ",
            "updated: ",
            "Use mvn test for verification.");
        String originalCreated = frontmatterValue(createdNote, "created");
        String originalUpdated = frontmatterValue(createdNote, "updated");
        assertThat(originalCreated).isNotBlank();
        assertThat(originalUpdated).isNotBlank();
        assertThat(Files.readString(index))
            .contains("- [project_knowledge] Build command — Use mvn test for verification.");

        Thread.sleep(10);
        service.applyActions(service.parseActions("""
            [
              {
                "action": "update",
                "level": "project",
                "type": "project_knowledge",
                "title": "Build command",
                "slug": "build_command",
                "filename": "project_knowledge_build_command.md",
                "content": "Use mvn -q test before completion."
              }
            ]
            """));

        String updatedNote = Files.readString(note);
        assertThat(updatedNote).contains("Use mvn -q test before completion.");
        assertThat(frontmatterValue(updatedNote, "created")).isEqualTo(originalCreated);
        assertThat(frontmatterValue(updatedNote, "updated")).isNotEqualTo(originalUpdated);
        assertThat(Files.readString(index))
            .doesNotContain("Use mvn test for verification.")
            .contains("- [project_knowledge] Build command — Use mvn -q test before completion.");

        service.applyActions(service.parseActions("""
            [
              {
                "action": "delete",
                "level": "project",
                "type": "project_knowledge",
                "title": "Build command",
                "slug": "build_command",
                "filename": "project_knowledge_build_command.md",
                "content": ""
              }
            ]
            """));

        assertThat(note).doesNotExist();
        assertThat(Files.readString(index)).doesNotContain("Build command");
    }

    @Test
    void shouldUpdateForKeywordsAndEveryFiveTurns() {
        MemoryService service = new MemoryService(projectRoot, userHome);

        assertThat(service.shouldUpdate(0, "remember this")).isTrue();
        assertThat(service.shouldUpdate(1, "请记住我的偏好")).isTrue();
        assertThat(service.shouldUpdate(2, "这个要加入记忆")).isTrue();
        assertThat(service.shouldUpdate(3, "别忘了这个约束")).isTrue();
        assertThat(service.shouldUpdate(4, "plain message")).isFalse();
        assertThat(service.shouldUpdate(5, "plain message")).isTrue();
        assertThat(service.shouldUpdate(0, "plain message")).isFalse();
    }

    @Test
    void providerFailureIsReportedAfterWritingItsRedactedLog() throws Exception {
        MemoryService.UpdateFailure failure = requestFailure(new ThrowingProvider());

        assertThat(failure.invalidResponse()).isFalse();
        assertThat(failure.logPath()).isEqualTo(diagnosticPath());
        assertThat(Files.readString(failure.logPath()))
            .contains("during request", "IllegalStateException", "\tat ", "requestMemoryActions")
            .doesNotContain("private_provider_body");
    }

    @Test
    void applyFailureIsReportedAsAnUpdateError() throws Exception {
        Path memory = projectRoot.resolve(".lavendercode/memory");
        Files.createDirectories(memory.getParent());
        Files.writeString(memory, "blocks the memory directory");
        LlmProvider provider = responseProvider("""
            [{"action":"create","level":"project","type":"project_knowledge","slug":"build"}]
            """);

        MemoryService.UpdateFailure failure = requestFailure(provider);

        assertThat(failure.invalidResponse()).isFalse();
        assertThat(failure.logPath()).isEqualTo(diagnosticPath());
        assertThat(Files.readString(failure.logPath())).contains("during apply", "FileAlreadyExistsException");
    }

    @Test
    void parseFailureIsReportedAsAnInvalidResponseAfterWritingItsLog() throws Exception {
        MemoryService.UpdateFailure failure = requestFailure(responseProvider("[{\"type\":\"bad_type\"}]"));

        assertThat(failure.invalidResponse()).isTrue();
        assertThat(failure.logPath()).isEqualTo(diagnosticPath());
        assertThat(Files.readString(failure.logPath()))
            .contains("during parse", "InvalidFormatException at JSON line 1, column ", "MemoryService.parseActions")
            .doesNotContain("bad_type");
    }

    @Test
    void truncatedResponseIsReportedWithoutWritingMemories() throws Exception {
        MemoryService.UpdateFailure failure = requestFailure(responseProvider("[{\"type\":\"project_knowledge\""));

        assertThat(failure.invalidResponse()).isTrue();
        assertThat(failure.logPath()).isEqualTo(diagnosticPath());
        assertThat(projectRoot.resolve(".lavendercode/memory")).doesNotExist();
    }

    @Test
    void emptyOrNonArrayOutputCannotStandForNoActions() throws Exception {
        MemoryService service = new MemoryService(projectRoot, userHome);

        assertThat(service.parseActions("[]")).isEmpty();
        assertThatThrownBy(() -> service.parseActions("")).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> service.parseActions("No memories to update")).isInstanceOf(IOException.class);
    }

    @Test
    void rejectsNumericMemoryTypesAndTrailingArrays() {
        MemoryService service = new MemoryService(projectRoot, userHome);

        assertThatThrownBy(() -> service.parseActions("[{\"type\":0}]")).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> service.parseActions("[] []")).isInstanceOf(IOException.class);
    }

    @Test
    void logWriteFailureStillReportsTheOriginalFailureWithoutAPath() throws Exception {
        Path logDirectory = diagnosticPath().getParent();
        Files.createDirectories(logDirectory.getParent());
        Files.writeString(logDirectory, "blocks the log directory");

        MemoryService.UpdateFailure failure = requestFailure(responseProvider("[{\"type\":\"bad_type\"}]"));

        assertThat(failure.invalidResponse()).isTrue();
        assertThat(failure.logPath()).isNull();
    }

    @Test
    void waitsForAnotherJvmHoldingTheDiagnosticFileLock() throws Exception {
        Path log = diagnosticPath();
        Files.createDirectories(log.getParent());
        Path ready = projectRoot.resolve("log-lock-ready");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String testClasses = Path.of(LogLockHolder.class.getProtectionDomain()
            .getCodeSource().getLocation().toURI()).toString();
        Process holder = new ProcessBuilder(java, "-cp", testClasses, LogLockHolder.class.getName(),
            log.toString(), ready.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            // JVM startup can dominate this test on a busy host. Only start measuring
            // the lock behavior once the child confirms that it holds the lock.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!Files.exists(ready) && System.nanoTime() < deadline) {
                if (holder.waitFor(25, TimeUnit.MILLISECONDS)) {
                    throw new AssertionError("Lock holder exited before taking the lock: " + holder.exitValue());
                }
            }
            assertThat(ready).as("child JVM acquired the diagnostic log lock").exists();
            var provider = new ThrowingProvider();
            var notices = new LinkedBlockingQueue<MemoryService.UpdateFailure>();
            new MemoryService(projectRoot, userHome).maybeUpdateAsync(
                provider, config(), List.of(), 5, "", notices::add);
            assertThat(provider.entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(notices.poll(250, TimeUnit.MILLISECONDS)).isNull();

            holder.getOutputStream().close();
            assertThat(holder.waitFor(2, TimeUnit.SECONDS)).isTrue();
            assertThat(holder.exitValue()).isZero();

            MemoryService.UpdateFailure failure = notices.poll(2, TimeUnit.SECONDS);
            assertThat(failure).isNotNull();
            assertThat(failure.logPath()).isEqualTo(log);
            assertThat(Files.readString(log)).contains("IllegalStateException");
        } finally {
            holder.destroyForcibly();
            holder.waitFor(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void invalidResponseIsLoggedWithoutResponseOrPromptTextAndWithoutJul() throws Exception {
        MemoryService service = new MemoryService(projectRoot, userHome);
        LlmProvider provider = responseProvider("""
            [{"action":"create","level":"project","type":"private_response_value",
              "slug":"other_response_value","content":"private_response_text"}]
            """);
        Logger logger = Logger.getLogger(MemoryService.class.getName());
        AtomicReference<LogRecord> record = new AtomicReference<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord logRecord) {
                record.set(logRecord);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            service.maybeUpdateAsync(
                provider, config(), List.of(new Message(Role.USER, "private_prompt_text")), 1, "remember this");

            String log = awaitDiagnostic();
            assertThat(log).contains("InvalidFormatException", "\tat ");
            assertThat(log).doesNotContain(
                "private_response_value", "other_response_value", "private_response_text", "private_prompt_text");
            assertThat(record.get()).isNull();
        } finally {
            logger.removeHandler(handler);
        }
    }

    @Test
    void maybeUpdateAsyncReturnsImmediatelyAndCallsProviderWithoutTools() throws Exception {
        MemoryService service = new MemoryService(projectRoot, userHome);
        BlockingProvider provider = new BlockingProvider("""
            [
              {
                "action": "create",
                "level": "user",
                "type": "user_preference",
                "title": "Shell",
                "slug": "shell",
                "filename": "user_preference_shell.md",
                "content": "Prefers concise output."
              }
            ]
            """);

        long started = System.nanoTime();
        service.maybeUpdateAsync(
            provider, config(), List.of(new Message(Role.USER, "hello")), 5, "hello");
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(elapsed).isLessThan(Duration.ofMillis(200));
        assertThat(provider.entered.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(provider.toolCount).isEqualTo(0);
        String types = Arrays.stream(MemoryNoteType.values()).map(Enum::name).collect(Collectors.joining("|"));
        assertThat(provider.promptContext.stablePrompt()).contains("JSON array only", "type (" + types + ")");

        provider.release.countDown();
        awaitFile(userHome.resolve(".lavendercode/memory/user_preference_shell.md"));
        awaitCurrentIndex(service, "Shell");
        assertThat(service.currentIndex()).contains("Shell");
    }

    private String awaitDiagnostic() throws Exception {
        Path path = diagnosticPath();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(path)) {
                try {
                    String text = Files.readString(path);
                    if (text.contains("\tat ")) return text;
                } catch (IOException ignored) {
                    // A concurrent writer can briefly hold the file lock.
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for a diagnostic in " + path);
    }

    private MemoryService.UpdateFailure requestFailure(LlmProvider provider) throws InterruptedException {
        MemoryService service = new MemoryService(projectRoot, userHome);
        var notices = new LinkedBlockingQueue<MemoryService.UpdateFailure>();
        service.maybeUpdateAsync(provider, config(), List.of(), 5, "", notices::add);
        MemoryService.UpdateFailure failure = notices.poll(2, TimeUnit.SECONDS);
        assertThat(failure).isNotNull();
        assertThat(notices.poll(100, TimeUnit.MILLISECONDS)).isNull();
        return failure;
    }

    private Path diagnosticPath() {
        return projectRoot.resolve(".lavendercode/logs/memory.log");
    }

    private static LlmProvider responseProvider(String text) {
        var provider = new BlockingProvider(text);
        provider.release.countDown();
        return provider;
    }

    private static void awaitFile(Path path) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (Files.exists(path)) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for " + path);
    }

    private static void awaitCurrentIndex(MemoryService service, String text) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (service.currentIndex().contains(text)) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for current index to contain " + text);
    }

    private static String frontmatterValue(String note, String key) {
        return note.lines()
            .filter(line -> line.startsWith(key + ": "))
            .map(line -> line.substring((key + ": ").length()))
            .findFirst()
            .orElse("");
    }

    private static LlmConfig config() {
        return new LlmConfig(
            List.of(ProviderConfig.of("test", "openai-compatible", "gpt-4", "http://localhost", "key", null)),
            null);
    }

    private static final class ThrowingProvider implements LlmProvider {
        private final CountDownLatch entered = new CountDownLatch(1);

        @Override
        public String protocol() {
            return "openai-compatible";
        }

        @Override
        public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
            entered.countDown();
            throw new IllegalStateException("private_provider_body");
        }

        @Override
        public StreamEventIterator streamChat(List<Message> history, LlmConfig config,
                                              List<ToolDefinition> toolDefs,
                                              PromptContext promptContext) {
            return streamChat(history, config);
        }
    }

    public static class LogLockHolder {
        public static void main(String[] args) throws Exception {
            try (FileChannel channel = FileChannel.open(Path.of(args[0]),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                var lock = channel.lock()) {
                Files.createFile(Path.of(args[1]));
                System.in.read();
            }
        }
    }

    private static final class BlockingProvider implements LlmProvider {
        private final String text;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile int toolCount = -1;
        private volatile PromptContext promptContext;

        private BlockingProvider(String text) {
            this.text = text;
        }

        @Override
        public String protocol() {
            return "openai-compatible";
        }

        @Override
        public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
            throw new UnsupportedOperationException("prompt context required");
        }

        @Override
        public StreamEventIterator streamChat(List<Message> history, LlmConfig config,
                                              List<ToolDefinition> toolDefs,
                                              PromptContext promptContext) {
            this.toolCount = toolDefs.size();
            this.promptContext = promptContext;
            entered.countDown();
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return iterator(text);
        }
    }

    private static StreamEventIterator iterator(String text) {
        return new StreamEventIterator() {
            private int index;

            @Override
            public boolean hasNext() {
                return index < 2;
            }

            @Override
            public StreamEvent next() {
                index++;
                if (index == 1) {
                    return new StreamEvent.ContentDelta(text);
                }
                return new StreamEvent.StreamComplete();
            }

            @Override
            public void close() {
            }
        };
    }
}
