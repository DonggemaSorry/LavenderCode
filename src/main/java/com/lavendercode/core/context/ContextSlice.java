package com.lavendercode.core.context;

import com.lavendercode.core.provider.Message;
import com.lavendercode.core.provider.Role;
import java.util.ArrayList;
import java.util.List;

/** Fit the newest whole rounds, reserving the active user request even across long tool chains. */
final class ContextSlice {
    private ContextSlice() {}

    static List<Message> fit(List<Message> messages, int budget, TokenEstimator estimator) {
        int active = messages.size() - 1;
        while (active >= 0 && messages.get(active).role() != Role.USER) active--;
        if (active >= 0) budget -= estimator.estimateUnanchored(List.of(messages.get(active)));
        if (budget < 0) throw new CompactionException("最新用户要求与固定提示超过预算，保留原上下文，请缩短输入");

        int start = messages.size();
        while (start > 0) {
            int i = start - 1;
            while (i > 0 && messages.get(i).role() == Role.TOOL) i--;
            if (messages.get(i).role() == Role.TOOL) break;
            // Don't detach tool results from their assistant message.
            if (i < start - 1 && messages.get(i).role() != Role.ASSISTANT) break;
            int cost = i == active ? 0 : estimator.estimateUnanchored(messages.subList(i, start));
            if (cost > budget) break;
            budget -= cost;
            start = i;
        }
        var kept = new ArrayList<Message>();
        if (active >= 0 && active < start) kept.add(messages.get(active));
        kept.addAll(messages.subList(start, messages.size()));
        return kept;
    }
}
