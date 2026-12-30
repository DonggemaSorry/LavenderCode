package com.lavendercode.chat.terminal;

import com.lavendercode.core.tool.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class ToolExecutionSafetyTest {
    @TempDir Path root;
    private final ToolCall write = new ToolCall("w", "write_file", Map.of("path", "dir/a", "content", "late"));
    private final ToolCall edit = new ToolCall("e", "edit_file",
        Map.of("path", "a", "old_string", "before", "new_string", "after"));

    @AfterEach void cleanup() {
        ToolRegistry.clear();
    }

    private BatchingToolExecutor executor(long seconds) {
        return PermissionTestSupport.bypassExecutor(seconds, seconds, root);
    }

    private ToolResult failWith(RuntimeException error) {
        ToolRegistry.register(new ReadFileTool(100) {
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> params) {
                throw error;
            }
        });
        return executor(5).execute(List.of(new ToolCall("r", "read_file", Map.of("path", "a"))),
            e -> {}, new AtomicBoolean()).getFirst();
    }

    @Test void ordinaryErrorsAndExplicitTimeoutsKeepTheirCategories() {
        var invalid = failWith(new IllegalArgumentException("invalid range"));
        assertThat(invalid.errorCategory()).isEqualTo("INVALID_PARAMETER");
        assertThat(invalid.errorDetail()).contains("invalid range");
        var failure = failWith(new CompletionException(new IllegalStateException("disk error")));
        assertThat(failure.errorCategory()).isEqualTo("TOOL_ERROR");
        assertThat(failure.errorDetail()).contains("disk error");
        assertThat(failWith(new CancellationException()).errorCategory()).isEqualTo("CANCELLED");
        assertThat(failWith(new ToolTimeoutException("read_file", 2)).errorCategory()).isEqualTo("TIMEOUT");
    }

    @Test void unconfirmedMcpFailureStopsLaterMutationEvenInAChildWithoutProgress() {
        ToolRegistry.register(new WriteFileTool() {
            public String name() { return "mcp__test__store"; }
            public ToolResult execute(ToolContext ctx, Map<String, Object> params) {
                return ToolResult.error("MCP_TOOL_ERROR", "remote returned error after accepting", "check status");
            }
        });
        ToolRegistry.register(new WriteFileTool());
        var first = new ToolCall("1", "mcp__test__store", Map.of());
        var results = executor(5).execute(List.of(first, write), e -> {}, new AtomicBoolean());
        assertThat(results.getFirst().errorCategory()).isEqualTo("MCP_TOOL_ERROR");
        assertThat(results.getLast().errorCategory()).isEqualTo("SKIPPED_AFTER_UNCERTAIN");
        assertThat(root.resolve("dir/a")).doesNotExist();
    }

    @Test void failedScriptCanHaveEffectsButAnExplicitTestFailureStillProvidesFeedback() {
        ToolRegistry.register(new ExecuteCommandTool(true, 30, 500));
        var error = ToolResult.error("COMMAND_FAILED", "exit 1", "");
        assertThat(error.requiresReview(new ToolCall("c", "execute_command", Map.of("command", "mvn -o test")))).isFalse();
        assertThat(error.requiresReview(new ToolCall("c", "execute_command", Map.of("command", "update-project")))).isTrue();
    }

    @Test void exceptionAfterMutationIsNotAParameterRejection() throws Exception {
        ToolRegistry.register(new WriteFileTool() {
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                super.execute(ctx, args);
                throw new IllegalArgumentException("unexpected provider response after write");
            }
        });
        var second = new ToolCall("second", "write_file", Map.of("path", "other", "content", "never"));
        var results = executor(5).execute(List.of(write, second), e -> {}, new AtomicBoolean());
        assertThat(root.resolve("dir/a")).hasContent("late");
        assertThat(results.getFirst().requiresReview(write)).isTrue();
        assertThat(root.resolve("other")).doesNotExist();
    }

    @Test void timeoutInterruptsWorkerRevokesWritesAndStopsBatchWithoutCheckpoint() throws Exception {
        Files.writeString(root.resolve("a"), "before");
        var interrupted = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        ToolRegistry.register(new EditFileTool());
        ToolRegistry.register(new WriteFileTool() {
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> params) {
                try {
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        interrupted.countDown(); // simulate a plugin swallowing interruption
                    }
                    return super.execute(ctx.withCwd(root), params);
                } finally {
                    done.countDown();
                }
            }
        });
        List<ToolResult> results;
        try {
            results = executor(1).execute(List.of(write, edit), e -> {}, new AtomicBoolean());
        } finally {
            release.countDown();
        }
        assertThat(done.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(results).extracting(ToolResult::errorCategory).containsExactly("TIMEOUT", "SKIPPED_AFTER_UNCERTAIN");
        assertThat(interrupted.getCount()).isZero();
        assertThat(root.resolve("dir")).doesNotExist();
        assertThat(Files.readString(root.resolve("a"))).isEqualTo("before");
    }

    @Test void stopDuringExecutionInterruptsAndRecordsUncertainEditAcrossRestarts() throws Exception {
        Files.writeString(root.resolve("a"), "before");
        var started = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cancel = new AtomicBoolean();
        ToolRegistry.register(new EditFileTool() {
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> params) {
                started.countDown();
                try {
                    try { release.await(10, TimeUnit.SECONDS); }
                    catch (InterruptedException ignored) { }
                    return super.execute(ctx, params);
                } finally {
                    done.countDown();
                }
            }
        });
        Path session = Files.createDirectory(root.resolve("session"));
        var progress = new TaskProgress(session, "test", root);
        var calls = List.of(edit);
        progress.beforeBatch(calls);
        var task = new FutureTask<>(() -> executor(30).execute(calls, e -> {}, cancel, progress));
        Thread.startVirtualThread(task);
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            cancel.set(true);
            var results = task.get(3, TimeUnit.SECONDS);
            progress.afterBatch(calls, results);
            assertThat(results.getFirst().errorCategory()).isEqualTo("CANCELLED_UNCERTAIN");
            assertThat(TaskProgress.load(session).unconfirmedOperations()).containsExactly("edit_file a");
        } finally {
            release.countDown();
            assertThat(done.await(3, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(Files.readString(root.resolve("a"))).isEqualTo("before");
    }

    @Test void cancellationDuringApprovalDoesNotLaunchOrMarkUncertain() {
        var cancel = new AtomicBoolean();
        ToolRegistry.register(new WriteFileTool());
        var batch = new BatchingToolExecutor(5, 5, (ctx, flag) -> {
            flag.set(true);
            return com.lavendercode.core.permission.PermissionOutcome.allow();
        }, root);
        var progress = new TaskProgress(null, "test", root);
        var calls = List.of(write);
        progress.beforeBatch(calls);
        var results = batch.execute(calls, e -> {}, cancel, progress);
        progress.afterBatch(calls, results);
        assertThat(results.getFirst().errorCategory()).isEqualTo("CANCELLED");
        assertThat(progress.unconfirmedOperations()).isEmpty();
        assertThat(root.resolve("dir")).doesNotExist();
    }

    @Test void writesStayRevokedEvenAfterAnUncooperativeWorkerOutlivesItsCaller() throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        var cancel = new AtomicBoolean();
        ToolRegistry.register(new WriteFileTool() {
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> params) {
                started.countDown();
                try {
                    while (release.getCount() != 0) {
                        try { release.await(); } catch (InterruptedException ignored) { }
                    }
                    return super.execute(ctx, params);
                } finally {
                    done.countDown();
                }
            }
        });
        var task = new FutureTask<>(() -> executor(30).execute(List.of(write), e -> {}, cancel));
        Thread.startVirtualThread(task);
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            cancel.set(true);
            var result = task.get(3, TimeUnit.SECONDS).getFirst();
            assertThat(result.errorCategory()).isEqualTo("CANCELLED_UNCERTAIN");
            assertThat(result.errorDetail()).contains("仍在退出");
            assertThat(done.getCount()).isOne();
        } finally {
            release.countDown();
            assertThat(done.await(3, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(root.resolve("dir")).doesNotExist();
    }
}
