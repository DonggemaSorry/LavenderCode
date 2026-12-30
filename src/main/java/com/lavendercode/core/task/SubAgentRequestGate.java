package com.lavendercode.core.task;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Shared per orchestrator. Only provider I/O holds a slot, never tool execution or a child join. */
public final class SubAgentRequestGate {
    private final int limit;
    private final Semaphore slots;
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();

    public SubAgentRequestGate(int limit) {
        if (limit <= 0) throw new IllegalArgumentException("subagent request limit must be positive");
        this.limit = limit;
        slots = new Semaphore(limit, true);
    }

    public <T> T run(AtomicBoolean cancelled, Supplier<T> request) {
        try {
            while (!cancelled.get()) {
                if (!slots.tryAcquire(50, TimeUnit.MILLISECONDS)) continue;
                try {
                    if (cancelled.get() || Thread.currentThread().isInterrupted()) break;
                    peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                    try {
                        return request.get();
                    } finally {
                        active.decrementAndGet();
                    }
                } finally {
                    slots.release();
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        throw new TaskFailure(TaskStatus.CANCELLED, "等待子 Agent 请求时取消");
    }

    public String report() {
        return "本次运行子 Agent 请求 · 进行中 " + active.get() + "/" + limit
            + " · 峰值 " + peak.get() + " · 排队约 " + slots.getQueueLength();
    }
}
