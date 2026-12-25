package com.lavendercode.core.context;

import com.lavendercode.core.provider.Message;
import com.lavendercode.core.provider.Role;
import java.util.List;

public final class RecentTailSelector {
    private final TokenEstimator estimator;

    public RecentTailSelector(TokenEstimator estimator) {
        this.estimator = estimator;
    }

    public List<Message> select(List<Message> history) {
        int tokens = 0;
        int start = history.size();
        while (start > 0) {
            Message message = history.get(--start);
            tokens += estimator.estimateUnanchored(List.of(message));
            // Never split a tool round between the assistant and any of its results.
            if (message.role() != Role.TOOL && tokens >= ContextConstants.RECENT_TAIL_MIN_TOKENS
                    && history.size() - start >= ContextConstants.RECENT_TAIL_MIN_MESSAGES) break;
        }
        while (start < history.size() && history.get(start).role() == Role.TOOL) start++;
        return List.copyOf(history.subList(start, history.size()));
    }
}
