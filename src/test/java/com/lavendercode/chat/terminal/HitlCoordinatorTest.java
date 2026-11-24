package com.lavendercode.chat.terminal;

import com.lavendercode.core.permission.HitlChoice;
import com.lavendercode.core.permission.HitlRequest;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class HitlCoordinatorTest {
    @Test
    void awaitDecisionCompletesWhenChoiceSubmitted() throws Exception {
        var queue = new LinkedBlockingQueue<RenderEvent>();
        var coord = new HitlCoordinator(queue);
        var req = new HitlRequest("Write", "src/a.java", "default 模式需确认", 0);
        var future = CompletableFuture.supplyAsync(() ->
            coord.awaitDecision(req, () -> false));
        var prompt = (RenderEvent.PermissionPrompt) queue.poll(1, TimeUnit.SECONDS);
        assertThat(prompt).isNotNull();
        assertThat(coord.visiblePrompt()).isNull();
        prompt.markShown();
        assertThat(coord.visiblePrompt()).isSameAs(prompt);
        coord.complete(prompt.future(), HitlChoice.ALLOW_ONCE);
        assertThat(future.get(2, TimeUnit.SECONDS)).isEqualTo(HitlChoice.ALLOW_ONCE);
    }

    @Test
    void overlappingRequestsAreShownInOrderAndRejectAChoiceForTheOldPrompt() throws Exception {
        var queue = new LinkedBlockingQueue<RenderEvent>();
        var coord = new HitlCoordinator(queue);
        var firstCancelled = new AtomicBoolean();
        var first = CompletableFuture.supplyAsync(() -> coord.awaitDecision(
            new HitlRequest("Bash", "git status", "", 0), firstCancelled::get));
        var firstPrompt = (RenderEvent.PermissionPrompt) queue.poll(1, TimeUnit.SECONDS);
        assertThat(firstPrompt).isNotNull();
        firstPrompt.markShown();

        var second = CompletableFuture.supplyAsync(() -> coord.awaitDecision(
            new HitlRequest("Bash", "git log", "", 0), () -> false));
        firstCancelled.set(true);
        assertThat(first.get(2, TimeUnit.SECONDS)).isEqualTo(HitlChoice.DENY);
        assertThat(queue.poll(1, TimeUnit.SECONDS)).isInstanceOf(RenderEvent.PermissionPromptDismiss.class);
        var secondPrompt = (RenderEvent.PermissionPrompt) queue.poll(1, TimeUnit.SECONDS);
        assertThat(secondPrompt).isNotNull();
        secondPrompt.markShown();

        coord.complete(firstPrompt.future(), HitlChoice.ALLOW_SESSION);
        assertThat(secondPrompt.future()).isNotDone();
        coord.complete(secondPrompt.future(), HitlChoice.DENY);
        assertThat(second.get(2, TimeUnit.SECONDS)).isEqualTo(HitlChoice.DENY);
    }
}
