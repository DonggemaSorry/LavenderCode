package com.lavendercode.core.context;

import com.lavendercode.core.provider.CacheUsage;
import com.lavendercode.core.provider.StreamEvent;
import java.util.List;

/** Provider-reported summary usage only. Missing usage is not evidence of a free request. */
public record SummaryUsage(int requests, int reported, long inputTokens, long outputTokens, CacheUsage cache) {
    public SummaryUsage(int requests, int reported, long inputTokens, long outputTokens) {
        this(requests, reported, inputTokens, outputTokens, CacheUsage.NONE);
    }

    static final SummaryUsage NONE = new SummaryUsage(0, 0, 0, 0);

    static SummaryUsage total(List<StreamEvent.Usage> attempts) {
        int reported = 0;
        CacheUsage cache = CacheUsage.NONE;
        long input = 0, output = 0;
        for (var usage : attempts) {
            if (usage == null) continue;
            reported++;
            cache = cache.plus(CacheUsage.from(usage));
            input += usage.inputTokens();
            output += usage.outputTokens();
        }
        return new SummaryUsage(attempts.size(), reported, input, output, cache);
    }

    public String description() {
        if (requests == 0) return "";
        if (reported == 0) return " · 摘要用量未返回";
        return " · 摘要用量 " + reported + "/" + requests + " 次已上报，输入 " + inputTokens + "，输出 " + outputTokens;
    }
}
