package com.lavendercode.chat.terminal;

import com.lavendercode.core.provider.RequestTiming;
import com.lavendercode.core.provider.StreamEvent;
import java.util.Locale;
import com.lavendercode.core.provider.UsageLedger;
import com.lavendercode.core.provider.UsageLedger.Counts;
import com.lavendercode.core.provider.UsageLedger.Kind;

public class TokenAccumulator {
    private final UsageLedger ledger = new UsageLedger();

    public UsageLedger ledger() { return ledger; }
    public void add(int in, int out) { ledger.main(false).record(new StreamEvent.Usage(in, out)); }
    public int getTotalInput() { return display(ledger.current().input()); }
    public int getTotalOutput() { return display(ledger.current().output()); }
    public int getTotal() { return display(ledger.current().total()); }
    public void startTask() { ledger.startTask(); }
    public void reset() { ledger.reset(); }

    // Existing terminal events carry int. The detailed report retains the full long counters.
    private static int display(long value) { return (int) Math.min(Integer.MAX_VALUE, value); }

    public String report() {
        var snapshot = ledger.snapshot();
        var out = new StringBuilder();
        append(out, "当前任务", snapshot.task());
        appendTiming(out, snapshot.taskTiming());
        append(out, "本次会话", snapshot.session());
        appendTiming(out, snapshot.sessionTiming());
        for (Kind kind : Kind.values()) {
            String name = switch (kind) {
                case MAIN -> "主请求";
                case RETRY -> "重试";
                case CHILD -> "子 Agent";
                case SUMMARY -> "摘要";
                case MEMORY -> "记忆";
            };
            append(out, "  " + name, snapshot.byKind().getOrDefault(kind, Counts.ZERO));
            if (kind == Kind.CHILD) {
                snapshot.children().forEach((role, counts) -> append(out, "    " + role, counts));
            }
        }
        return out.toString().stripTrailing();
    }

    private static void append(StringBuilder out, String label, Counts counts) {
        out.append(label).append(" ").append(counts.total()).append(" tokens（输入 ")
            .append(counts.input()).append("，输出 ").append(counts.output()).append("）");
        if (counts.requests() > 0) {
            out.append(" · 已上报 ").append(counts.reported()).append("/").append(counts.requests());
            if (counts.reported() < counts.requests()) {
                out.append("，未上报 ").append(counts.requests() - counts.reported());
            }
            var cache = counts.cache();
            if (cache.reports() > 0) {
                out.append(" · 缓存读取 ").append(cache.read()).append("/").append(cache.input());
                if (cache.input() > 0) {
                    out.append(String.format(Locale.ROOT, " (%.1f%%)", 100.0 * cache.read() / cache.input()));
                }
                out.append("，写入 ").append(cache.created());
            }
            out.append(" · 缓存明细 ").append(cache.reports()).append("/").append(counts.requests());
        }
        out.append('\n');
    }

    private static void appendTiming(StringBuilder out, RequestTiming.Window window) {
        if (window.attempts() == 0) return;
        out.append("  最近 ").append(window.attempts()).append(" 次流式请求");
        appendLatency(out, "首字 TTFT", window.text(), window.attempts());
        appendLatency(out, "首个工具", window.tool(), window.attempts());
        out.append('\n');
    }

    private static void appendLatency(StringBuilder out, String name, RequestTiming.Distribution d, int attempts) {
        out.append(" · ").append(name).append(" ").append(d.samples()).append("/").append(attempts);
        if (d.samples() > 0) {
            out.append(String.format(Locale.ROOT, " P50 %.2f ms P95 %.2f ms",
                d.p50Nanos() / 1e6, d.p95Nanos() / 1e6));
        }
    }
}
