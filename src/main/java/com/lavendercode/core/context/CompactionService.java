package com.lavendercode.core.context;

import com.lavendercode.chat.session.SessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.tool.ToolDefinition;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public final class CompactionService {
    private final SessionManager sessionManager;
    private final LlmProvider provider;
    private final LlmConfig config;
    private final Layer1Offloader layer1;
    private final TokenEstimator tokenEstimator;
    private final FileReadTracker fileReadTracker;
    private final AutoCompactCircuitBreaker circuitBreaker;
    private final int contextWindow;
    private final RecentTailSelector tailSelector;
    private final RecoverySegmentBuilder recoveryBuilder;
    private Consumer<ContextEvent> eventSink = e -> {};

    public CompactionService(SessionManager sessionManager,
                             LlmProvider provider,
                             LlmConfig config,
                             Layer1Offloader layer1,
                             TokenEstimator tokenEstimator,
                             FileReadTracker fileReadTracker,
                             AutoCompactCircuitBreaker circuitBreaker,
                             int contextWindow) {
        this.sessionManager = sessionManager;
        this.provider = provider;
        this.config = config;
        this.layer1 = layer1;
        this.tokenEstimator = tokenEstimator;
        this.fileReadTracker = fileReadTracker;
        this.circuitBreaker = circuitBreaker;
        this.contextWindow = contextWindow;
        this.tailSelector = new RecentTailSelector(tokenEstimator);
        this.recoveryBuilder = new RecoverySegmentBuilder(fileReadTracker);
    }

    public void setEventSink(Consumer<ContextEvent> sink) {
        this.eventSink = sink != null ? sink : e -> {};
    }

    public CompactResult compact(CompactTrigger trigger, List<ToolDefinition> toolDefs) {
        int tokensBefore = tokenEstimator.estimateMessages(sessionManager.getHistory());

        if (trigger == CompactTrigger.EMERGENCY) {
            layer1.offloadAndSnip();
        }
        if (trigger == CompactTrigger.AUTO && circuitBreaker.isTripped()) {
            return CompactResult.fail(tokensBefore, "Auto compact circuit breaker is open");
        }

        if (trigger == CompactTrigger.AUTO || trigger == CompactTrigger.EMERGENCY) {
            eventSink.accept(new ContextEvent.Compacting(
                trigger == CompactTrigger.EMERGENCY
                    ? "上下文撞墙,自动压缩中..."
                    : "正在压缩上下文..."));
        }

        List<StreamEvent.Usage> attempts = new ArrayList<>();
        try {
            List<Message> history = sessionManager.getHistory();
            String summaryText = requestSummary(history, attempts);
            String parsed = SummaryResponseParser.extractSummary(summaryText);
            if (parsed.isBlank()) throw new CompactionException("摘要为空，保留原上下文");

            List<Message> newHistory = rebuild(history, parsed, toolDefs);
            int tokensAfter = tokenEstimator.estimateUnanchored(newHistory);
            var usage = SummaryUsage.total(attempts);
            sessionManager.replaceHistory(newHistory);
            tokenEstimator.resetAnchor();

            if (trigger == CompactTrigger.AUTO) {
                circuitBreaker.recordSuccess();
            }
            if (trigger != CompactTrigger.MANUAL) {
                eventSink.accept(new ContextEvent.Compacted(tokensBefore, tokensAfter, usage));
            }
            return new CompactResult(true, tokensBefore, tokensAfter, null, usage);
        } catch (CompactionException e) {
            var usage = SummaryUsage.total(attempts);
            if (trigger == CompactTrigger.AUTO) {
                circuitBreaker.recordFailure();
            }
            if (trigger != CompactTrigger.MANUAL) {
                eventSink.accept(new ContextEvent.CompactFailed(e.getMessage(), usage));
            }
            return new CompactResult(false, tokensBefore, tokensBefore, e.getMessage(), usage);
        }
    }

    private int inputBudget(List<ToolDefinition> tools) {
        var options = config.options();
        var prompt = new com.lavendercode.core.prompt.PromptContext(options.systemPrompt(), "", List.of());
        return ContextWindowDefaults.manualSummaryInputLimit(contextWindow, options.maxTokens())
            - TokenEstimator.promptTokens(prompt, tools);
    }

    private List<Message> rebuild(List<Message> history, String parsed, List<ToolDefinition> tools) {
        var tail = new ArrayList<>(tailSelector.select(history));
        if (tail.stream().noneMatch(m -> m.role() == Role.USER)) {
            history.reversed().stream().filter(m -> m.role() == Role.USER).findFirst().ifPresent(m -> tail.addFirst(m));
        }
        var prefix = new ArrayList<Message>();
        prefix.add(new Message(Role.USER, "## Conversation Summary\n" + parsed));
        prefix.addAll(recoveryBuilder.build(tools));
        int limit = inputBudget(tools);
        // Recovery snapshots are optional. The summary boundary and latest user turn are mandatory.
        int activeTokens = tail.reversed().stream().filter(m -> m.role() == Role.USER).findFirst()
            .map(m -> tokenEstimator.estimateUnanchored(List.of(m))).orElse(0);
        if ((long) tokenEstimator.estimateUnanchored(prefix) + activeTokens > limit) {
            prefix.subList(1, prefix.size() - 1).clear();
        }
        prefix.addAll(ContextSlice.fit(tail, limit - tokenEstimator.estimateUnanchored(prefix), tokenEstimator));
        return prefix;
    }

    private String requestSummary(List<Message> history, List<StreamEvent.Usage> attempts) {
        int budget = inputBudget(List.of()) - tokenEstimator.estimateUnanchored(buildSummaryInput(List.of()));
        var selected = ContextSlice.fit(history, budget, tokenEstimator);
        if (selected.isEmpty() && !history.isEmpty()) throw new CompactionException("没有可完整保留的消息组");
        List<List<Message>> groups = MessageGroupDropper.group(selected);
        int ptlAttempts = 0;

        while (true) {
            List<Message> input = buildSummaryInput(MessageGroupDropper.flatten(groups));
            SummaryStreamResult result = streamSummary(input, attempts);

            if (result.error == null) {
                return result.text;
            }
            if (!PromptTooLongDetector.isPromptTooLong(result.error, result.statusCode)) {
                throw new CompactionException(result.error);
            }

            ptlAttempts++;
            if (ptlAttempts <= ContextConstants.PTL_DIRECT_RETRY_LIMIT) {
                groups = MessageGroupDropper.dropOldest(groups, 1);
            } else if (groups.isEmpty()) {
                throw new CompactionException("Summary request failed: " + result.error);
            } else {
                groups = MessageGroupDropper.dropOldest(groups, MessageGroupDropper.ratioDropCount(groups.size()));
            }
            if (groups.isEmpty()) {
                throw new CompactionException("Summary request failed after dropping all message groups");
            }
        }
    }

    private List<Message> buildSummaryInput(List<Message> history) {
        List<Message> messages = new ArrayList<>();
        messages.add(new Message(Role.USER, SummaryPromptBuilder.compactionInstruction()));
        messages.addAll(history);
        return messages;
    }

    private SummaryStreamResult streamSummary(List<Message> messages, List<StreamEvent.Usage> attempts) {
        StringBuilder text = new StringBuilder();
        UsageLedger.Meter meter = attempts::add;
        try (var iter = meter.open(() -> provider.streamChat(messages, config, List.of()))) {
            while (iter.hasNext()) {
                StreamEvent se = iter.next();
                switch (se) {
                    case StreamEvent.ContentDelta cd -> text.append(cd.text());
                    case StreamEvent.StreamError err -> {
                        return new SummaryStreamResult(text.toString(), err.message(), err.statusCode());
                    }
                    case StreamEvent.StreamComplete sc -> {
                        return new SummaryStreamResult(text.toString(), null, 0);
                    }
                    default -> { }
                }
            }
        } catch (RuntimeException e) {
            throw new CompactionException("摘要请求中断，保留原上下文", e);
        }
        throw new CompactionException("摘要流提前结束，保留原上下文");
    }

    private record SummaryStreamResult(String text, String error, int statusCode) {}
}
