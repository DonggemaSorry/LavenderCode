package com.lavendercode.chat.terminal;

import com.lavendercode.core.permission.HitlChoice;
import com.lavendercode.core.permission.HitlGate;
import com.lavendercode.core.permission.HitlRequest;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

public final class HitlCoordinator implements HitlGate {
    private final BlockingQueue<RenderEvent> renderQueue;
    private CompletableFuture<HitlChoice> pending;
    private HitlRequest currentRequest;
    private RenderEvent.PermissionPrompt visiblePrompt;
    private int selectedIndex;

    public HitlCoordinator(BlockingQueue<RenderEvent> renderQueue) {
        this.renderQueue = renderQueue;
    }

    synchronized RenderEvent.PermissionPrompt visiblePrompt() {
        return visiblePrompt != null && !visiblePrompt.future().isDone() ? visiblePrompt : null;
    }

    synchronized void navigateSelection(CompletableFuture<HitlChoice> expected, int delta) {
        if (pending != expected || expected.isDone()) {
            return;
        }
        selectedIndex = Math.max(0, Math.min(2, selectedIndex + delta));
        offerPrompt();
    }

    @Override
    public HitlChoice awaitDecision(HitlRequest request, BooleanSupplier isCancelled) {
        CompletableFuture<HitlChoice> future = new CompletableFuture<>();
        try {
            synchronized (this) {
                // Finish drawing and dismissing one prompt before publishing the next.
                while (pending != null && !isCancelled.getAsBoolean()) {
                    wait(50);
                }
                if (isCancelled.getAsBoolean()) {
                    return HitlChoice.DENY;
                }
                pending = future;
                currentRequest = request;
                selectedIndex = request.selectedIndex();
                offerPrompt();
                while (!future.isDone() && !isCancelled.getAsBoolean()) {
                    wait(50);
                }
                return future.getNow(HitlChoice.DENY);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return HitlChoice.DENY;
        } finally {
            dismiss(future);
        }
    }

    synchronized void complete(CompletableFuture<HitlChoice> expected, HitlChoice choice) {
        if (pending == expected && expected != null) {
            expected.complete(choice);
            notifyAll();
        }
    }

    private synchronized void dismiss(CompletableFuture<HitlChoice> future) {
        if (pending == future) {
            future.complete(HitlChoice.DENY);
            pending = null;
            currentRequest = null;
            visiblePrompt = null;
            renderQueue.offer(new RenderEvent.PermissionPromptDismiss());
            notifyAll();
        }
    }

    private void offerPrompt() {
        HitlRequest request = new HitlRequest(currentRequest.toolName(), currentRequest.detail(),
            currentRequest.reason(), selectedIndex);
        renderQueue.offer(new RenderEvent.PermissionPrompt(request, pending, this::markVisible));
    }

    private synchronized void markVisible(RenderEvent.PermissionPrompt prompt) {
        if (pending == prompt.future() && !pending.isDone()) {
            visiblePrompt = prompt;
        }
    }
}
