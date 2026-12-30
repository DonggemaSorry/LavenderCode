package com.lavendercode.core.context;

import com.lavendercode.chat.session.SessionManager;
import com.lavendercode.chat.terminal.RoundResult;
import com.lavendercode.core.prompt.PromptContext;
import com.lavendercode.core.provider.Message;
import com.lavendercode.core.provider.Role;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolDefinition;
import com.lavendercode.core.tool.ToolResult;
import java.util.List;
import java.util.function.Consumer;

public final class DefaultContextManager implements ContextManager {
    private final SessionManager sessionManager;
    private final Layer1Offloader layer1;
    private final CompactionService compactionService;
    private final TokenEstimator tokenEstimator;
    private final FileReadTracker fileReadTracker;
    private final int contextWindow;
    private PromptContext prompt;
    private int maxOutput;
    private int overhead;
    private int previousOverhead;
    private final AutoCompactCircuitBreaker circuitBreaker;

    public DefaultContextManager(SessionManager sessionManager,
                                 Layer1Offloader layer1,
                                 CompactionService compactionService,
                                 TokenEstimator tokenEstimator,
                                 FileReadTracker fileReadTracker,
                                 int contextWindow,
                                 AutoCompactCircuitBreaker circuitBreaker) {
        this.sessionManager = sessionManager;
        this.layer1 = layer1;
        this.compactionService = compactionService;
        this.tokenEstimator = tokenEstimator;
        this.fileReadTracker = fileReadTracker;
        this.contextWindow = contextWindow;
        this.circuitBreaker = circuitBreaker;
    }

    @Override
    public void prepareRequest(PromptContext prompt, int maxOutput) {
        this.prompt = prompt;
        this.maxOutput = maxOutput;
    }

    @Override
    public ManageOutcome manageContext(CompactTrigger trigger, List<ToolDefinition> toolDefs) {
        if (trigger != CompactTrigger.AUTO) {
            return ManageOutcome.UNCHANGED;
        }
        layer1.offloadAndSnip();
        overhead = TokenEstimator.promptTokens(prompt, toolDefs);
        if ((long) overhead + maxOutput >= contextWindow) return ManageOutcome.OVERFLOW;
        int estimate = tokenEstimator.estimateRequest(sessionManager.getHistory(), overhead, previousOverhead);
        int threshold = ContextWindowDefaults.autoCompactThreshold(contextWindow, maxOutput);
        if (estimate >= threshold && !circuitBreaker.isTripped()) {
            CompactResult result = compactionService.compact(CompactTrigger.AUTO, toolDefs);
            if (result.success()) {
                return ManageOutcome.COMPACTED;
            }
            return ManageOutcome.SKIPPED;
        }
        return ManageOutcome.LAYER1_ONLY;
    }

    @Override
    public CompactResult runCompaction(CompactTrigger trigger, List<ToolDefinition> toolDefs) {
        return compactionService.compact(trigger, toolDefs);
    }

    @Override
    public void onUsage(RoundResult result) {
        if (result.hasError()) return;
        // Usage already includes the assistant reply. ReActLoop appends it after this callback.
        var covered = new java.util.ArrayList<>(sessionManager.getHistory());
        covered.add(result.noTools() ? new Message(Role.ASSISTANT, result.fullText())
            : Message.assistantWithTools(result.toolCalls()));
        previousOverhead = overhead;
        tokenEstimator.replaceAnchor(result.inputTokens(), 0, 0, result.outputTokens());
        tokenEstimator.syncCharCount(covered);
    }

    @Override
    public void recordFileReads(List<ToolCall> calls, List<ToolResult> results) {
        fileReadTracker.record(calls, results);
    }

    @Override
    public void resetAnchor() {
        previousOverhead = 0;
        tokenEstimator.resetAnchor();
    }

    @Override
    public boolean isPromptTooLong(String errorMessage) {
        return PromptTooLongDetector.isPromptTooLong(errorMessage, 0);
    }

    @Override
    public void setEventSink(Consumer<ContextEvent> sink) {
        compactionService.setEventSink(sink);
    }
}
