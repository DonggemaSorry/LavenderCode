package com.lavendercode.core.context;

import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.chat.session.SessionManager;
import com.lavendercode.core.provider.Message;
import com.lavendercode.core.provider.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DefaultContextManagerTest {
    @Test void fixedPromptThatCannotFitDoesNotTriggerFutileSummaries() {
        var sm = new InMemorySessionManager();
        sm.addUserMessage("inspect");
        var service = mock(CompactionService.class);
        var manager = buildManager(sm, mock(Layer1Offloader.class), service, new TokenEstimator(), 8192);
        manager.prepareRequest(new com.lavendercode.core.prompt.PromptContext("x".repeat(16_384), "", List.of()), 4096);
        assertThat(manager.manageContext(CompactTrigger.AUTO, List.of())).isEqualTo(ManageOutcome.OVERFLOW);
        verifyNoInteractions(service);
    }

    @Test void alreadyAccountedSchemaIsNotAddedTwiceAndANewReminderCounts() {
        var sm = new InMemorySessionManager();
        sm.addUserMessage("hello");
        var service = mock(CompactionService.class);
        var manager = buildManager(sm, mock(Layer1Offloader.class), service, new TokenEstimator(), 100_000);
        var tools = List.of(new com.lavendercode.core.tool.ToolDefinition("test", "x".repeat(42_000), java.util.Map.of()));
        var prompt = new com.lavendercode.core.prompt.PromptContext("stable", "env", List.of());
        manager.prepareRequest(prompt, 4096);
        manager.manageContext(CompactTrigger.AUTO, tools);
        manager.onUsage(new com.lavendercode.chat.terminal.RoundResult("end", List.of(), 60_000, 50, 0, 0, null));
        sm.addAssistantMessage("end");
        assertThat(manager.manageContext(CompactTrigger.AUTO, tools)).isEqualTo(ManageOutcome.LAYER1_ONLY);
        verifyNoInteractions(service);
        manager.prepareRequest(new com.lavendercode.core.prompt.PromptContext("stable", "env",
                List.of("任务".repeat(8_000))), 4096);
        when(service.compact(eq(CompactTrigger.AUTO), anyList())).thenReturn(CompactResult.ok(80_000, 900));
        assertThat(manager.manageContext(CompactTrigger.AUTO, tools)).isEqualTo(ManageOutcome.COMPACTED);
    }

    @Test void largeToolSchemasCountAgainstBudgetEvenWithShortHistory() {
        var sm = new InMemorySessionManager();
        sm.addUserMessage("short");
        var service = mock(CompactionService.class);
        when(service.compact(eq(CompactTrigger.AUTO), anyList())).thenReturn(CompactResult.ok(12_000, 400));
        var manager = buildManager(sm, mock(Layer1Offloader.class), service, new TokenEstimator(), 40_000);
        var tools = List.of(new com.lavendercode.core.tool.ToolDefinition("fixture", "x".repeat(130_000), java.util.Map.of()));
        assertThat(manager.manageContext(CompactTrigger.AUTO, tools)).isEqualTo(ManageOutcome.COMPACTED);
    }

    @Test void smallWindowDoesNotRequestASummaryForEveryShortMessage() {
        var sm = new InMemorySessionManager();
        sm.addUserMessage("short");
        var service = mock(CompactionService.class);
        when(service.compact(eq(CompactTrigger.AUTO), anyList())).thenReturn(CompactResult.ok(100, 50));
        var manager = buildManager(sm, mock(Layer1Offloader.class), service, new TokenEstimator(), 8192);
        assertThat(manager.manageContext(CompactTrigger.AUTO, List.of())).isEqualTo(ManageOutcome.LAYER1_ONLY);
        verifyNoInteractions(service);
    }

    @Test void repeatedThresholdChecksDoNotDiscardNewMessagesOrDoubleCountCachedInput() {
        var sm = new InMemorySessionManager();
        sm.addUserMessage("start");
        var estimator = new TokenEstimator();
        var manager = buildManager(sm, mock(Layer1Offloader.class), mock(CompactionService.class), estimator, 128_000);
        manager.onUsage(new com.lavendercode.chat.terminal.RoundResult("", List.of(), 300, 0, 0, 170, null));
        assertThat(estimator.getAnchorTotal()).isEqualTo(300);
        sm.addUserMessage("x".repeat(350));
        manager.manageContext(CompactTrigger.AUTO, List.of());
        assertThat(estimator.estimateMessages(sm.getHistory())).isEqualTo(400);
    }
    @TempDir
    Path projectRoot;

    private DefaultContextManager buildManager(SessionManager sm,
                                               Layer1Offloader layer1,
                                               CompactionService compaction,
                                               TokenEstimator estimator,
                                               int contextWindow) {
        return new DefaultContextManager(
            sm, layer1, compaction, estimator, new FileReadTracker(),
            contextWindow, new AutoCompactCircuitBreaker());
    }

    @Test
    void manageContextRunsLayer1BeforeThresholdCheck() {
        SessionManager sm = new InMemorySessionManager();
        sm.addUserMessage("short");
        Layer1Offloader layer1 = mock(Layer1Offloader.class);
        when(layer1.offloadAndSnip()).thenReturn(0);
        CompactionService compaction = mock(CompactionService.class);
        TokenEstimator estimator = new TokenEstimator();

        DefaultContextManager mgr = buildManager(sm, layer1, compaction, estimator, 128_000);
        ManageOutcome outcome = mgr.manageContext(CompactTrigger.AUTO, List.of());

        verify(layer1).offloadAndSnip();
        verify(compaction, never()).compact(any(), anyList());
        assertThat(outcome).isEqualTo(ManageOutcome.LAYER1_ONLY);
    }

    @Test
    void manageContextTriggersCompactionWhenOverThreshold() {
        SessionManager sm = new InMemorySessionManager();
        sm.addUserMessage("x".repeat(100_000));
        Layer1Offloader layer1 = mock(Layer1Offloader.class);
        when(layer1.offloadAndSnip()).thenReturn(0);
        CompactionService compaction = mock(CompactionService.class);
        when(compaction.compact(eq(CompactTrigger.AUTO), anyList()))
            .thenReturn(CompactResult.ok(90_000, 40_000));
        TokenEstimator estimator = new TokenEstimator();
        estimator.replaceAnchor(90_000, 0, 0, 0);

        DefaultContextManager mgr = buildManager(sm, layer1, compaction, estimator, 100_000);
        ManageOutcome outcome = mgr.manageContext(CompactTrigger.AUTO, List.of());

        verify(compaction).compact(CompactTrigger.AUTO, List.of());
        assertThat(outcome).isEqualTo(ManageOutcome.COMPACTED);
    }

    @Test
    void runCompactionDelegatesToService() {
        SessionManager sm = new InMemorySessionManager();
        Layer1Offloader layer1 = mock(Layer1Offloader.class);
        CompactionService compaction = mock(CompactionService.class);
        when(compaction.compact(CompactTrigger.MANUAL, List.of()))
            .thenReturn(CompactResult.ok(50_000, 20_000));
        TokenEstimator estimator = new TokenEstimator();

        DefaultContextManager mgr = buildManager(sm, layer1, compaction, estimator, 128_000);
        CompactResult result = mgr.runCompaction(CompactTrigger.MANUAL, List.of());

        assertThat(result.success()).isTrue();
        assertThat(result.tokensAfter()).isEqualTo(20_000);
    }

    @Test
    void nonAutoManageContextReturnsUnchanged() {
        SessionManager sm = new InMemorySessionManager();
        Layer1Offloader layer1 = mock(Layer1Offloader.class);
        CompactionService compaction = mock(CompactionService.class);
        TokenEstimator estimator = new TokenEstimator();
        DefaultContextManager mgr = buildManager(sm, layer1, compaction, estimator, 128_000);

        assertThat(mgr.manageContext(CompactTrigger.MANUAL, List.of())).isEqualTo(ManageOutcome.UNCHANGED);
        verifyNoInteractions(layer1);
    }
}
