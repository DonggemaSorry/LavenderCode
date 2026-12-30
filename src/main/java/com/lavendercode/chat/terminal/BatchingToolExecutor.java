package com.lavendercode.chat.terminal;

import com.lavendercode.core.hook.*;
import com.lavendercode.core.permission.*;
import com.lavendercode.core.subagent.SubAgentCallContext;
import com.lavendercode.core.team.TeammateContext;
import com.lavendercode.core.tool.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public class BatchingToolExecutor {
    private static final int MAX_PARALLEL_READS = 8;
    private final long defaultTimeoutSec;
    private final long commandTimeoutSec;
    private final PermissionEvaluator pipeline;
    private final Path projectRoot;
    private final HookEngine hookEngine;
    private final ToolContext toolContext;

    public BatchingToolExecutor(long defaultTimeoutSec, long commandTimeoutSec,
                                PermissionEvaluator pipeline, Path projectRoot) {
        this(defaultTimeoutSec, commandTimeoutSec, pipeline, projectRoot, null, ToolContext.empty());
    }

    public BatchingToolExecutor(long defaultTimeoutSec, long commandTimeoutSec,
                                PermissionEvaluator pipeline, Path projectRoot,
                                HookEngine hookEngine) {
        this(defaultTimeoutSec, commandTimeoutSec, pipeline, projectRoot, hookEngine, ToolContext.empty());
    }

    public BatchingToolExecutor(long defaultTimeoutSec, long commandTimeoutSec,
                                PermissionEvaluator pipeline, Path projectRoot,
                                HookEngine hookEngine, ToolContext toolContext) {
        this.defaultTimeoutSec = defaultTimeoutSec;
        this.commandTimeoutSec = commandTimeoutSec;
        this.pipeline = pipeline;
        this.projectRoot = projectRoot;
        this.hookEngine = hookEngine;
        this.toolContext = toolContext != null && toolContext.cwd().isPresent()
            ? toolContext : ToolContext.empty().withCwd(projectRoot);
    }

    public BatchingToolExecutor withToolContext(ToolContext ctx) {
        return new BatchingToolExecutor(defaultTimeoutSec, commandTimeoutSec,
            pipeline, projectRoot, hookEngine, ctx);
    }

    public List<ToolResult> execute(List<ToolCall> calls, java.util.function.Consumer<AgentEvent> sink,
                                     AtomicBoolean cancelFlag) {
        return execute(calls, sink, cancelFlag, null);
    }

    List<ToolResult> execute(List<ToolCall> calls, java.util.function.Consumer<AgentEvent> sink,
                             AtomicBoolean cancelFlag, TaskProgress progress) {
        return execute(calls, sink, cancelFlag, progress, null);
    }

    List<ToolResult> execute(List<ToolCall> calls, java.util.function.Consumer<AgentEvent> sink,
                             AtomicBoolean cancelFlag, TaskProgress progress, Set<String> allowed) {
        List<ToolResult> results = new ArrayList<>();
        List<ToolCall> currentBatch = new ArrayList<>();

        for (ToolCall tc : calls) {
            Tool tool = ToolRegistry.get(tc.name());
            boolean hidden = allowed != null && !allowed.contains(tc.name());
            if (hidden || tool == null || !tool.isReadOnly()) {
                if (!currentBatch.isEmpty()) {
                    results.addAll(executeConcurrent(currentBatch, sink, cancelFlag));
                    currentBatch.clear();
                }
                // Block unadvertised tools before hooks, prompts, or side effects.
                ToolResult result = hidden
                    ? ToolResult.error("PERMISSION_DENIED", "当前会话未开放该工具", tc.name())
                    : executeOne(tc, cancelFlag, progress);
                results.add(result);
                if (result.requiresReview(tc) || (progress != null && progress.hasUncertainSideEffect(tc, result))) {
                    while (results.size() < calls.size()) {
                        results.add(ToolResult.error("SKIPPED_AFTER_UNCERTAIN", "前一项操作结果待核查，本项未执行", ""));
                    }
                    return results;
                }
            } else {
                currentBatch.add(tc);
            }
        }
        if (!currentBatch.isEmpty()) {
            results.addAll(executeConcurrent(currentBatch, sink, cancelFlag));
        }
        return results;
    }

    private List<ToolResult> executeConcurrent(List<ToolCall> batch,
                                                java.util.function.Consumer<AgentEvent> sink,
                                                AtomicBoolean cancelFlag) {
        var caller = Caller.capture();
        try (var executor = Executors.newFixedThreadPool(Math.min(MAX_PARALLEL_READS, batch.size()),
                Thread.ofVirtual().name("tool-read-", 0).factory())) {
            List<Future<ToolResult>> futures = batch.stream()
                .map(tc -> executor.submit(() -> caller.run(() -> executeOne(tc, cancelFlag, null))))
                .toList();
            List<ToolResult> results = new ArrayList<>();
            for (int i = 0; i < futures.size(); i++) {
                try {
                    results.add(futures.get(i).get());
                } catch (InterruptedException e) {
                    cancelFlag.set(true);
                    futures.forEach(f -> f.cancel(true));
                    Thread.currentThread().interrupt();
                    for (; i < batch.size(); i++) results.add(ToolResult.cancelled(batch.get(i).name()));
                } catch (ExecutionException e) {
                    results.add(ToolResult.error("TOOL_ERROR", "工具执行失败", e.getMessage()));
                }
            }
            return results;
        }
    }

    // Both the read-batch worker and the timeout worker cross thread-local identity boundaries.
    private record Caller(TeammateContext member, SubAgentCallContext.Kind kind) {
        static Caller capture() {
            return new Caller(TeammateContext.get(), SubAgentCallContext.current());
        }

        ToolResult run(Callable<ToolResult> work) {
            var previous = TeammateContext.get();
            if (member == null) TeammateContext.clear();
            else TeammateContext.set(member);
            try {
                return SubAgentCallContext.run(kind, work);
            } finally {
                if (previous == null) TeammateContext.clear();
                else TeammateContext.set(previous);
            }
        }
    }

    private ToolResult executeOne(ToolCall tc, AtomicBoolean cancelFlag, TaskProgress progress) {
        if (cancelFlag.get()) {
            return ToolResult.cancelled(tc.name());
        }

        // PreToolUse hook
        if (hookEngine != null) {
            var payload = HookPayload.builder(HookEvent.PreToolUse)
                .sessionId("").cwd(projectRoot).mode("default")
                .put("tool_name", tc.name())
                .put("tool_input", tc.parameters())
                .build();
            var intercept = hookEngine.dispatch(HookEvent.PreToolUse, payload, cancelFlag);
            if (intercept.blocked()) {
                return ToolResult.error("HOOK_BLOCKED",
                    "[hook " + intercept.hookName() + "] " + intercept.reason(),
                    "hook intercept");
            }
        }

        Tool tool = ToolRegistry.get(tc.name());
        if (tool == null) {
            return ToolResult.error("TOOL_NOT_FOUND", "工具未注册·" + tc.name(), tc.name());
        }

        ToolCallContext ctx = ToolMetadata.from(tc, projectRoot, toolContext);
        PermissionOutcome outcome = pipeline.evaluate(ctx, cancelFlag);
        if (cancelFlag.get()) return ToolResult.cancelled(tc.name());
        if (outcome.denied()) {
            PermissionDecision.Deny deny = outcome.deny();
            return ToolResult.error(
                "PERMISSION_DENIED",
                deny.reason(),
                "source=" + deny.source() + "; " + deny.suggestion());
        }

        long timeout = "execute_command".equals(tc.name()) ? commandTimeoutSec : defaultTimeoutSec;
        try {
            boolean recording = progress != null && progress.beforeTool(tc);
            ToolResult result = null;
            try {
                var caller = Caller.capture();
                result = cancelFlag.get() ? ToolResult.cancelled(tc.name())
                    : ToolExecution.run(tool, toolContext, cancelFlag, timeout,
                        scoped -> caller.run(() -> tool.execute(scoped, tc.parameters())));
            } finally {
                if (recording) progress.afterTool(result);
            }

            // PostToolUse hook (fire and forget)
            if (hookEngine != null) {
                var postPayload = HookPayload.builder(HookEvent.PostToolUse)
                    .sessionId("").cwd(projectRoot).mode("default")
                    .put("tool_name", tc.name())
                    .put("tool_input", tc.parameters())
                    .put("tool_result", result.content() != null
                        ? result.content().substring(0, Math.min(result.content().length(), 500))
                        : "")
                    .put("is_error", !result.success())
                    .build();
                hookEngine.dispatch(HookEvent.PostToolUse, postPayload, cancelFlag);
            }

            return result;
        } catch (Exception e) {
            return ToolResult.error("TOOL_ERROR", e.getMessage() != null ? e.getMessage() : "未知错误", e.getClass().getSimpleName());
        }
    }
}
