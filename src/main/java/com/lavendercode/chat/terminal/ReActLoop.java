package com.lavendercode.chat.terminal;

import com.lavendercode.chat.session.SessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.context.CompactTrigger;
import com.lavendercode.core.context.ContextManager;
import com.lavendercode.core.prompt.PromptContext;
import com.lavendercode.core.hook.HookEngine;
import com.lavendercode.core.hook.HookEvent;
import com.lavendercode.core.hook.HookPayload;
import com.lavendercode.chat.terminal.TaskNotificationQueue;
import com.lavendercode.core.prompt.ReminderInjector;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.tool.*;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Logger;

public class ReActLoop {
    private static final int MAX_IDENTICAL_FAILED_ROUNDS = 3;
    private static final int MAX_STREAM_RETRIES = 2;
    private static final long STREAM_RETRY_DELAY_MS = 500;

    private final LlmProvider provider;
    private final SessionManager sessionManager;
    private final BatchingToolExecutor batchExecutor;
    private final TokenAccumulator tokenAccumulator;
    private final ContextManager contextManager;
    private final int maxIterations;
    private final int maxUnknownRounds;
    private final AtomicBoolean cancelFlag = new AtomicBoolean(false);
    private static final Logger logger = Logger.getLogger(ReActLoop.class.getName());
    private List<ToolDefinition> toolDefs = List.of();
    private LlmConfig config = null;
    private String stablePrompt;
    private String environmentInfo;
    private PermissionModeManager modeManager;
    private HookEngine hookEngine;
    private TaskNotificationQueue taskNotificationQueue;
    private LeadMailQueue leadMailQueue;
    private TaskProgress taskProgress;

    void setTaskProgress(TaskProgress taskProgress) {
        this.taskProgress = taskProgress;
    }

    public void setHookEngine(HookEngine hookEngine) { this.hookEngine = hookEngine; }

    public void setTaskNotificationQueue(TaskNotificationQueue taskNotificationQueue) {
        this.taskNotificationQueue = taskNotificationQueue;
    }

    public void setLeadMailQueue(LeadMailQueue leadMailQueue) {
        this.leadMailQueue = leadMailQueue;
    }

    public ReActLoop(LlmProvider provider, SessionManager sessionManager,
                     BatchingToolExecutor batchExecutor, TokenAccumulator tokenAccumulator,
                     int maxIterations, int maxUnknownRounds, ContextManager contextManager) {
        this.provider = provider;
        this.sessionManager = sessionManager;
        this.batchExecutor = batchExecutor;
        this.tokenAccumulator = tokenAccumulator;
        this.contextManager = contextManager != null ? contextManager : com.lavendercode.core.context.NoOpContextManager.INSTANCE;
        this.maxIterations = maxIterations;
        this.maxUnknownRounds = maxUnknownRounds;
    }

    public void setConfig(LlmConfig config, List<ToolDefinition> toolDefs) {
        this.config = config;
        this.toolDefs = toolDefs != null ? toolDefs : List.of();
    }

    public void setConfig(LlmConfig config, List<ToolDefinition> toolDefs,
                          String stablePrompt, String environmentInfo,
                          PermissionModeManager modeManager) {
        this.config = config;
        this.toolDefs = toolDefs != null ? toolDefs : List.of();
        this.stablePrompt = stablePrompt;
        this.environmentInfo = environmentInfo;
        this.modeManager = modeManager;
    }

    public void cancel() {
        synchronized (cancelFlag) {
            cancelFlag.set(true);
            cancelFlag.notifyAll();
        }
    }

    public void run(String userMessage, Consumer<AgentEvent> sink) {
        sessionManager.addUserMessage(userMessage);
        if (cancelFlag.get()) {
            sink.accept(new AgentEvent.Stopped(AgentEvent.StopReason.USER_CANCELLED, "用户中断"));
            return;
        }
        int iteration = 0;
        var allowedTools = toolDefs.stream().map(ToolDefinition::name)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        int unknownStreak = 0;
        var guidance = allowedTools.contains("edit_file") || allowedTools.contains("write_file")
            ? new RepairGuidance() : null;
        int failedRoundStreak = 0;
        List<FailedToolCall> previousFailures = List.of();

        while (true) {
            iteration++;
            sink.accept(new AgentEvent.RoundStart(iteration));

            // ch05: build PromptContext per round
            PromptContext promptCtx = null;
            if (stablePrompt != null) {
                Optional<String> reminder = ReminderInjector.inject(
                    iteration, modeManager != null && modeManager.isPlanMode(),
                    hookEngine != null ? hookEngine.reminderQueue() : null,
                    taskNotificationQueue, leadMailQueue);
                promptCtx = new PromptContext(stablePrompt, environmentInfo,
                    reminder.map(List::of).orElse(List.of()));
            }

            contextManager.manageContext(CompactTrigger.AUTO, toolDefs);

            // PreUserMessage hook
            if (hookEngine != null) {
                var payload = HookPayload.builder(HookEvent.PreUserMessage)
                    .sessionId("")
                    .cwd(Path.of(System.getProperty("user.dir")))
                    .mode(modeManager != null && modeManager.isPlanMode() ? "plan" : "default")
                    .put("prompt", userMessage)
                    .build();
                hookEngine.dispatch(HookEvent.PreUserMessage, payload, cancelFlag);
            }

            // 1. Stream collect
            boolean emergencyRetried = false;
            int streamRetries = 0;
            RoundResult result;
            while (true) {
                if (cancelFlag.get()) {
                    sink.accept(new AgentEvent.Stopped(AgentEvent.StopReason.USER_CANCELLED, "用户中断"));
                    return;
                }
                var history = sessionManager.getHistory();
                if (guidance != null && iteration > 1) {
                    history = guidance.forRequest(history, maxIterations - iteration + 1);
                }
                StreamEventIterator iter = (promptCtx != null)
                    ? provider.streamChat(history, config, toolDefs, promptCtx)
                    : provider.streamChat(history, config, toolDefs);
                RoundCollector collector = new RoundCollector(sink);
                result = collector.consume(iter, cancelFlag);

                if (!result.hasError() || result.outputEmitted() || cancelFlag.get()) {
                    break;
                }
                if (contextManager.isPromptTooLong(result.error())) {
                    if (emergencyRetried) {
                        break;
                    }
                    contextManager.runCompaction(CompactTrigger.EMERGENCY, toolDefs);
                    contextManager.resetAnchor();
                    emergencyRetried = true;
                    continue;
                }
                if (!result.failure().isRetryable() || streamRetries >= MAX_STREAM_RETRIES) {
                    break;
                }
                if (!waitForStreamRetry(++streamRetries)) {
                    break;
                }
            }

            // ch05: cache hit info to debug log only
            if (result.cacheReadTokens() > 0 || result.cacheCreationTokens() > 0) {
                logger.fine("Round " + iteration + " cache: creation="
                    + result.cacheCreationTokens() + " read=" + result.cacheReadTokens());
            }

            // 2. Cancel during streaming — discard, don't write
            if (cancelFlag.get()) {
                sink.accept(new AgentEvent.Stopped(AgentEvent.StopReason.USER_CANCELLED, "用户中断"));
                return; // AC10
            }

            // 3. Stream error
            if (result.hasError()) {
                sink.accept(new AgentEvent.Error(result.error()));
                return; // AC5
            }

            // 4. Token usage
            tokenAccumulator.add(result.inputTokens(), result.outputTokens());
            contextManager.onUsage(result);
            sink.accept(new AgentEvent.Usage(tokenAccumulator.getTotalInput(), tokenAccumulator.getTotalOutput()));

            // 5. Natural completion
            if (result.noTools()) {
                sessionManager.addAssistantMessage(result.fullText());
                if (taskProgress != null) {
                    taskProgress.complete();
                }
                sink.accept(new AgentEvent.Complete());
                dispatchStopHook(iteration);
                return; // AC2
            }

            // 6. Unknown tools check
            if (allUnknown(result.toolCalls())) {
                unknownStreak++;
            } else {
                unknownStreak = 0;
            }

            // 7. Execute tools
            if (taskProgress != null) {
                taskProgress.beforeBatch(result.toolCalls());
            }
            List<ToolResult> toolResults = batchExecutor.execute(result.toolCalls(), sink, cancelFlag,
                taskProgress, allowedTools);
            for (int i = 0; i < result.toolCalls().size(); i++) {
                ToolCall tc = result.toolCalls().get(i);
                sink.accept(new AgentEvent.ToolResultReady(tc.id(), toolResults.get(i)));
            }

            contextManager.recordFileReads(result.toolCalls(), toolResults);
            if (guidance != null) guidance.observe(result.toolCalls(), toolResults);

            // 8. Atomic write to history
            sessionManager.addToolMessages(result.toolCalls(), toolResults);
            if (taskProgress != null) {
                taskProgress.afterBatch(result.toolCalls(), toolResults);
            }

            // 9. Cancel after execution
            if (cancelFlag.get()) {
                sink.accept(new AgentEvent.Stopped(AgentEvent.StopReason.USER_CANCELLED, "用户中断"));
                return; // AC10
            }

            if (ToolResult.requiresReview(result.toolCalls(), toolResults)
                    || (taskProgress != null && !taskProgress.unconfirmedOperations().isEmpty())) {
                sink.accept(new AgentEvent.Stopped(AgentEvent.StopReason.UNCERTAIN_TOOL_EFFECT,
                    taskProgress == null ? "工具操作结果待核查，请先确认实际影响"
                        : "工具操作结果待核查。确认实际影响后输入 /continue --checked 继续"));
                dispatchStopHook(iteration);
                return;
            }

            // 10. Max iterations (checked before unknown tools — system limit takes priority)
            if (iteration >= maxIterations) {
                sink.accept(new AgentEvent.Stopped(AgentEvent.StopReason.MAX_ITERATIONS, "已达迭代上限"));
                dispatchStopHook(iteration);
                return; // AC3
            }

            // 11. Unknown tools stop
            if (unknownStreak >= maxUnknownRounds) {
                sink.accept(new AgentEvent.Stopped(AgentEvent.StopReason.UNKNOWN_TOOLS, "连续请求未知工具"));
                dispatchStopHook(iteration);
                return; // AC4
            }

            List<FailedToolCall> failures = unknownStreak == 0
                ? failedBatch(result.toolCalls(), toolResults) : List.of();
            if (failures.isEmpty()) {
                failedRoundStreak = 0;
            } else {
                failedRoundStreak = failures.equals(previousFailures) ? failedRoundStreak + 1 : 1;
            }
            previousFailures = failures;
            if (failedRoundStreak >= MAX_IDENTICAL_FAILED_ROUNDS) {
                var lastFailure = failures.getLast();
                sink.accept(new AgentEvent.Stopped(AgentEvent.StopReason.REPEATED_TOOL_FAILURE,
                    "同一批工具连续失败 " + failedRoundStreak + " 轮，最后一次："
                        + lastFailure.name() + "「" + lastFailure.summary() + "」"));
                dispatchStopHook(iteration);
                return;
            }

            sink.accept(new AgentEvent.RoundEnd(iteration));
        }
    }

    private boolean allUnknown(List<ToolCall> calls) {
        return calls.stream().allMatch(tc -> ToolRegistry.get(tc.name()) == null);
    }

    private boolean waitForStreamRetry(int retryNumber) {
        long deadline = System.nanoTime()
            + TimeUnit.MILLISECONDS.toNanos(STREAM_RETRY_DELAY_MS * retryNumber);
        synchronized (cancelFlag) {
            try {
                long remaining;
                while (!cancelFlag.get() && (remaining = deadline - System.nanoTime()) > 0) {
                    TimeUnit.NANOSECONDS.timedWait(cancelFlag, remaining);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelFlag.set(true);
            }
            return !cancelFlag.get();
        }
    }

    private List<FailedToolCall> failedBatch(List<ToolCall> calls, List<ToolResult> results) {
        if (results.stream().anyMatch(ToolResult::success)) {
            return List.of();
        }
        List<FailedToolCall> failures = new ArrayList<>(results.size());
        for (int i = 0; i < results.size(); i++) {
            ToolCall call = calls.get(i);
            ToolResult result = results.get(i);
            failures.add(new FailedToolCall(call.name(), call.parameters(), call.parseError(),
                result.errorCategory(), result.summary(), result.errorDetail()));
        }
        return failures;
    }

    private void dispatchStopHook(int iteration) {
        if (hookEngine == null) {
            return;
        }
        var stopPayload = HookPayload.builder(HookEvent.Stop)
            .sessionId("")
            .cwd(Path.of(System.getProperty("user.dir")))
            .mode(modeManager != null && modeManager.isPlanMode() ? "plan" : "default")
            .put("iter", iteration)
            .build();
        hookEngine.dispatch(HookEvent.Stop, stopPayload, cancelFlag);
    }

    private record FailedToolCall(String name, Map<String, Object> parameters, String parseError,
                                  String category, String summary, String detail) {}
}
