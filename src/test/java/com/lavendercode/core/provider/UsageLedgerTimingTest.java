package com.lavendercode.core.provider;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class UsageLedgerTimingTest {
    @Test void includesOpeningDelayAndUsesNearestRanksOfOnlyTheLast256FinishedStreams() {
        var clock = new AtomicLong();
        var ledger = new UsageLedger(clock::get);
        var meter = ledger.main(false);
        for (int i = 1; i <= 260; i++) {
            int delay = i;
            try (var stream = meter.open(() -> {
                clock.addAndGet(delay);
                return new StreamEventIterator() {
                    public boolean hasNext() { return true; }
                    public StreamEvent next() { return new StreamEvent.ContentDelta("x"); }
                    public void close() { clock.addAndGet(100); }
                };
            })) {
                stream.next();
                clock.addAndGet(200);
                stream.next();
            }
        }
        var window = ledger.snapshot().taskTiming();
        assertThat(window.attempts()).isEqualTo(256);
        assertThat(window.text().samples()).isEqualTo(256);
        assertThat(window.text().p50Nanos()).isEqualTo(132);
        assertThat(window.text().p95Nanos()).isEqualTo(248);
        assertThat(window.tool().samples()).isZero();
        assertThat(ledger.current().requests()).isEqualTo(260);
        ledger.startTask();
        meter.record(new StreamEvent.Usage(12, 1, 0, 1));
        assertThat(ledger.snapshot().taskTiming().attempts()).isZero();
        assertThat(ledger.snapshot().sessionTiming().attempts()).isEqualTo(256);
        assertThat(ledger.snapshot().session().requests()).isEqualTo(261);
    }
}
