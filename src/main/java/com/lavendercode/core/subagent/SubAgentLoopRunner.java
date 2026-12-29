package com.lavendercode.core.subagent;

import com.lavendercode.chat.session.SessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.provider.LlmProvider;
import com.lavendercode.core.provider.StreamEventIterator;
import com.lavendercode.core.provider.UsageLedger;
import com.lavendercode.core.team.IncomingMailHook;
import com.lavendercode.core.team.PlanApprovalState;
import com.lavendercode.core.team.TeammateContext;
import com.lavendercode.core.task.TaskFailure;
import com.lavendercode.core.task.TaskStatus;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolDefinition;
import com.lavendercode.core.tool.ToolRegistry;
import com.lavendercode.core.tool.ToolResult;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public final class SubAgentLoopRunner {

    @FunctionalInterface
    public interface ToolBatchExecutor {
        List<ToolResult> execute(List<ToolCall> calls, AtomicBoolean cancelFlag);
    }

    private final LlmProvider provider;
    private final LlmConfig config;
    private final ToolBatchExecutor toolExecutor;
    private final int maxTurns;
    private final boolean planMode;
    private final UsageLedger.Meter meter;

    public SubAgentLoopRunner(LlmProvider provider, LlmConfig config,
                              ToolBatchExecutor toolExecutor, int maxTurns) {
        this(provider, config, toolExecutor, maxTurns, false);
    }

    SubAgentLoopRunner(LlmProvider provider, LlmConfig config, ToolBatchExecutor toolExecutor,
                       int maxTurns, boolean planMode) {
        this(provider, config, toolExecutor, maxTurns, planMode, UsageLedger.Meter.NONE);
    }

    SubAgentLoopRunner(LlmProvider provider, LlmConfig config, ToolBatchExecutor toolExecutor,
                       int maxTurns, boolean planMode, UsageLedger.Meter meter) {
        this.provider = provider;
        this.meter = meter;
        this.config = config;
        this.toolExecutor = toolExecutor;
        this.maxTurns = maxTurns;
        this.planMode = planMode;
    }

    public String runToCompletion(SessionManager session, List<ToolDefinition> toolDefs,
                                  String task, AtomicBoolean cancelFlag) {
        session.addUserMessage(task);
        var member = TeammateContext.get();
        boolean teammate = member != null && !member.isLead();
        boolean planning = planMode;
        var planningTools = planMode ? toolDefs.stream().filter(d -> {
            var tool = ToolRegistry.get(d.name());
            return tool != null && (tool.isReadOnly() || (teammate && d.name().equals("TeamSendMessage")));
        }).toList() : List.<ToolDefinition>of();
        for (int iteration = 1; iteration <= maxTurns; iteration++) {
            if (cancelFlag.get()) {
                break;
            }
            IncomingMailHook.poll().ifPresent(session::addUserMessage);
            if (teammate && planMode) {
                if (PlanApprovalState.consumeApproved()) {
                    planning = false;
                    session.addUserMessage("<system-reminder>Plan 已获 Lead 批准，继续执行计划。</system-reminder>");
                } else {
                    String feedback = PlanApprovalState.consumeFeedback();
                    if (feedback != null) {
                        planning = true;
                        session.addUserMessage("Plan 被驳回，请根据反馈修改后重新提交: " + feedback);
                    }
                }
            }
            var available = planning ? planningTools : toolDefs;
            var allowed = available.stream().map(ToolDefinition::name).collect(java.util.stream.Collectors.toSet());
            StreamEventIterator iter = meter.open(() -> provider.streamChat(session.getHistory(), config, available));
            StreamRoundCollector collector = new StreamRoundCollector();
            StreamRoundCollector.SubAgentRoundResult result = collector.consume(iter, cancelFlag);

            if (cancelFlag.get()) break;
            if (result.hasError()) {
                TaskStatus status = switch (result.outputStop()) {
                    case TRUNCATED -> TaskStatus.TRUNCATED;
                    case FILTERED -> TaskStatus.FILTERED;
                    case INCOMPLETE -> TaskStatus.INCOMPLETE;
                    case null -> result.timedOut() ? TaskStatus.TIMED_OUT : TaskStatus.FAILED;
                };
                throw new TaskFailure(status, result.error());
            }
            String lastText = result.fullText();

            if (result.noTools()) {
                if (!lastText.isBlank()) {
                    session.addAssistantMessage(lastText);
                }
                return lastText;
            }

            // A model may request tools absent from its schema. Never dispatch those calls.
            List<ToolCall> permitted = result.toolCalls().stream()
                .filter(call -> allowed.contains(call.name())).toList();
            var replies = permitted.isEmpty() ? List.<ToolResult>of().iterator()
                : toolExecutor.execute(permitted, cancelFlag).iterator();
            List<ToolResult> toolResults = result.toolCalls().stream()
                .map(call -> allowed.contains(call.name()) ? replies.next()
                    : ToolResult.error("PERMISSION_DENIED", "工具未向当前子 Agent 开放", call.name()))
                .toList();
            session.addToolMessages(result.toolCalls(), toolResults);
            if (ToolResult.requiresReview(result.toolCalls(), toolResults)) {
                throw new IllegalStateException("子 Agent 工具操作结果待核查，已停止执行");
            }

            if (cancelFlag.get()) {
                break;
            }
        }
        if (cancelFlag.get()) throw new TaskFailure(TaskStatus.CANCELLED, "子 Agent 已取消");
        throw new TaskFailure(TaskStatus.LIMIT_REACHED, "子 Agent 达到最大轮数 " + maxTurns + "，任务未完成");
    }
}
