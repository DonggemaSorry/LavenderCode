package com.lavendercode.chat.terminal;

import com.lavendercode.core.provider.StreamEvent;
import com.lavendercode.core.provider.StreamEventIterator;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolCallAccumulator;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class RoundCollector {
    private final Consumer<AgentEvent> sink;
    private final StringBuilder fullText = new StringBuilder();
    private final ToolCallAccumulator accumulator = new ToolCallAccumulator();
    private final List<ToolCall> completedCalls = new ArrayList<>();
    private int inputTokens = 0, outputTokens = 0;
    private int cacheCreationTokens = 0, cacheReadTokens = 0;
    private StreamEvent.StreamError failure;
    private boolean outputEmitted;

    public RoundCollector(Consumer<AgentEvent> sink) {
        this.sink = sink;
    }

    public RoundResult consume(StreamEventIterator iter, AtomicBoolean cancelFlag) {
        // finally 兜底关闭：任何退出路径都必须释放 HTTP 连接（close 幂等）
        try {
            while (!cancelFlag.get() && iter.hasNext()) {
                if (cancelFlag.get()) break;
                StreamEvent se = iter.next();
                switch (se) {
                    case StreamEvent.ContentDelta cd -> {
                        fullText.append(cd.text());
                        outputEmitted |= !cd.text().isEmpty();
                        sink.accept(new AgentEvent.Content(cd.text()));
                    }
                    case StreamEvent.ToolCallStart tcs -> {
                        accumulator.start(tcs.toolCallId(), tcs.toolName());
                        outputEmitted = true;
                        sink.accept(new AgentEvent.ToolCallStart(tcs.toolCallId(), tcs.toolName()));
                    }
                    case StreamEvent.ToolCallDelta tcd -> {
                        outputEmitted = true;
                        accumulator.append(tcd.toolCallId(), tcd.jsonFragment());
                    }
                    case StreamEvent.ToolCallEnd tce -> {
                        ToolCall call = accumulator.finishCall(tce.toolCallId(), tce.toolName(), tce.parameters());
                        completedCalls.add(call);
                        outputEmitted = true;
                        sink.accept(new AgentEvent.ToolCallEnd(call));
                    }
                    case StreamEvent.Usage u -> {
                        inputTokens = u.inputTokens();
                        outputTokens = u.outputTokens();
                        cacheCreationTokens = u.cacheCreationTokens();
                        cacheReadTokens = u.cacheReadTokens();
                    }
                    case StreamEvent.StreamError err -> {
                        failure = err;
                        completedCalls.clear();
                        return finish();
                    }
                    case StreamEvent.StreamComplete sc -> {
                        if (accumulator.incomplete() || (completedCalls.isEmpty() && fullText.toString().isBlank())) {
                            completedCalls.clear();
                            String reason = accumulator.incomplete() ? "工具参数或调用标识不完整" : "模型没有返回有效文本或工具调用";
                            failure = new StreamEvent.StreamError(reason, 0, false, false,
                                    StreamEvent.OutputStop.INCOMPLETE);
                        }
                        return finish();
                    }
                    case StreamEvent.ThinkingDelta td -> { /* discard */ }
                }
            }
            if (!cancelFlag.get()) {
                failure = new StreamEvent.StreamError("响应中途结束，未收到完成事件", 0);
            }
            return finish();
        } finally {
            iter.close();
        }
    }

    private RoundResult finish() {
        return new RoundResult(fullText.toString(), List.copyOf(completedCalls),
                               inputTokens, outputTokens,
                               cacheCreationTokens, cacheReadTokens, failure, outputEmitted);
    }
}
