package com.lavendercode.chat.terminal;

import com.lavendercode.core.provider.StreamEvent;
import com.lavendercode.core.provider.StreamEventIterator;
import com.lavendercode.core.provider.UsageLedger;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderTimingTest {
    private static void attempt(UsageLedger.Meter meter, StreamEvent... events) {
        var it = List.of(events).iterator();
        var stream = meter.open(() -> new StreamEventIterator() {
            public boolean hasNext() { return it.hasNext(); }
            public StreamEvent next() { return it.next(); }
            public void close() {}
        });
        while (stream.hasNext()) stream.next();
        stream.close();
        stream.close();
    }

    @Test void countsOnlyFirstVisibleTextAndKeepsToolOnlyAttemptsOutOfTextPercentiles() {
        var counter = new TokenAccumulator();
        var ledger = counter.ledger();
        attempt(ledger.main(false), new StreamEvent.ThinkingDelta("thinking"),
                new StreamEvent.ContentDelta("  "), new StreamEvent.ToolCallStart("a","read_file"),
                new StreamEvent.ToolCallEnd("a", "read_file", Map.of()), new StreamEvent.StreamComplete());
        attempt(ledger.main(false), new StreamEvent.ContentDelta("a"), new StreamEvent.ContentDelta("b"),
                new StreamEvent.StreamComplete());
        assertThatThrownBy(() -> ledger.main(true).open(() -> { throw new IllegalStateException(); }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(counter.report()).contains("首字 TTFT 1/3", "首个工具 1/3", "P50", "P95", "未上报 3");
        counter.startTask();
        assertThat(counter.report().lines().findFirst().orElseThrow()).doesNotContain("TTFT 1/3");
        counter.reset();
        assertThat(counter.report()).doesNotContain("TTFT 1/3");
    }

    @Test void cacheReadDenominatorUsesOnlyReportedBreakdownsAndTheLastUsageFrame() {
        var counter = new TokenAccumulator();
        var ledger = counter.ledger();
        attempt(ledger.main(false), new StreamEvent.Usage(100, 2, 10, 60),
                new StreamEvent.Usage(100, 4, 10, 70));
        attempt(ledger.main(true), new StreamEvent.Usage(300, 1));
        attempt(ledger.child("review", "script"), new StreamEvent.Usage(100, 5, 0, 0));
        assertThat(counter.getTotal()).isEqualTo(510);
        assertThat(counter.report()).contains("缓存读取 70/200", "35.0%", "写入 10", "明细 2/3");
        var old = ledger.child("old", "script");
        counter.reset();
        attempt(old, new StreamEvent.ContentDelta("late"), new StreamEvent.Usage(90, 4, 0, 40));
        assertThat(counter.report()).doesNotContain("缓存读取 40", "TTFT 1/1");
    }

    @Test void inconsistentBreakdownsDoNotFabricateAHitRate() {
        var counter = new TokenAccumulator();
        var meter = counter.ledger().main(false);
        meter.record(new StreamEvent.Usage(10, 3, 0, 15));
        meter.record(new StreamEvent.Usage(10, 3, 1, -1));
        meter.record(new StreamEvent.Usage(0, 0, 0, 0));
        assertThat(counter.getTotal()).isEqualTo(26);
        assertThat(counter.report()).contains("明细 1/3").doesNotContain("%", "TTFT");
    }
}
