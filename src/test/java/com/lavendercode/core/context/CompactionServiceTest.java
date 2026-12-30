package com.lavendercode.core.context;

import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.chat.session.SessionManager;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.Options;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.tool.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CompactionServiceTest {
    @TempDir
    Path projectRoot;

    private static StreamEventIterator summaryIterator(String text) {
        StreamEventIterator iter = mock(StreamEventIterator.class);
        List<StreamEvent> events = List.of(
            new StreamEvent.ContentDelta(text),
            new StreamEvent.StreamComplete()
        );
        AtomicInteger hasNext = new AtomicInteger(0);
        AtomicInteger next = new AtomicInteger(0);
        when(iter.hasNext()).thenAnswer(inv -> hasNext.getAndIncrement() < events.size());
        when(iter.next()).thenAnswer(inv -> events.get(next.getAndIncrement()));
        return iter;
    }

    private static StreamEventIterator errorIterator(String message, int status) {
        StreamEventIterator iter = mock(StreamEventIterator.class);
        AtomicInteger calls = new AtomicInteger(0);
        when(iter.hasNext()).thenAnswer(inv -> calls.getAndIncrement() == 0);
        when(iter.next()).thenReturn(new StreamEvent.StreamError(message, status));
        return iter;
    }

    private CompactionService buildService(SessionManager sm, LlmProvider provider) {
        SessionPaths paths = new SessionPaths(projectRoot, "test-session");
        ReplacementLedger ledger = new ReplacementLedger();
        Layer1Offloader layer1 = new Layer1Offloader(sm, () -> paths, ledger);
        TokenEstimator estimator = new TokenEstimator();
        FileReadTracker tracker = new FileReadTracker();
        AutoCompactCircuitBreaker breaker = new AutoCompactCircuitBreaker();
        LlmConfig config = new LlmConfig(
            List.of(ProviderConfig.of("openai", "openai", "gpt-4", "http://localhost", "key", null)),
            new Options());
        return new CompactionService(sm, provider, config, layer1, estimator, tracker, breaker, 128_000);
    }

    @Test void skipsAnOversizedActivePromptBeforeOpeningSummaryAndKeepsOriginal() {
        var sm = new InMemorySessionManager();
        sm.addUserMessage("x".repeat(500_000));
        var before = List.copyOf(sm.getHistory());
        var provider = mock(LlmProvider.class);
        var result = buildService(sm, provider).compact(CompactTrigger.MANUAL, List.of());
        assertThat(result.success()).isFalse();
        assertThat(result.summaryUsage().requests()).isZero();
        assertThat(sm.getHistory()).isEqualTo(before);
        verifyNoInteractions(provider);
    }

    @Test void largeOldTurnDoesNotCrowdOutTheActiveRequestOrReturnInTheTail() {
        var sm = new InMemorySessionManager();
        sm.addUserMessage("x".repeat(500_000));
        sm.addUserMessage("preserve public API");
        var provider = mock(LlmProvider.class);
        when(provider.streamChat(anyList(), any(), anyList())).thenAnswer(invocation -> {
            List<Message> input = invocation.getArgument(0);
            assertThat(new TokenEstimator().estimateMessages(input)).isLessThan(105_000);
            assertThat(input.getLast().content()).isEqualTo("preserve public API");
            return summaryIterator("<summary>latest request</summary>");
        });
        var result = buildService(sm, provider).compact(CompactTrigger.MANUAL, List.of());
        assertThat(result.success()).isTrue();
        assertThat(result.tokensAfter()).isLessThan(105_000);
        assertThat(sm.getHistory().getLast().content()).isEqualTo("preserve public API");
    }

    @Test
    void failedOpeningOfSummaryStreamCountsAsOneAttemptWithoutUsage() {
        SessionManager sm = new InMemorySessionManager();
        sm.addUserMessage("keep");
        LlmProvider provider = mock(LlmProvider.class);
        when(provider.streamChat(anyList(), any(), eq(List.of())))
            .thenThrow(new IllegalStateException("unavailable"));
        CompactResult result = buildService(sm, provider).compact(CompactTrigger.MANUAL, List.of());
        assertThat(result.success()).isFalse();
        assertThat(result.summaryUsage()).isEqualTo(new SummaryUsage(1, 0, 0, 0));
        assertThat(sm.getHistory().getFirst().content()).isEqualTo("keep");
    }

    @Test
    void summaryRequestHasNoTools() {
        SessionManager sm = new InMemorySessionManager();
        sm.addUserMessage("hello");
        LlmProvider provider = mock(LlmProvider.class);
        StreamEventIterator iter = summaryIterator(
            "<analysis>x</analysis><summary>## 1. Intent\nok</summary>");
        when(provider.streamChat(anyList(), any(), eq(List.of()))).thenReturn(iter);

        CompactionService service = buildService(sm, provider);
        CompactResult result = service.compact(CompactTrigger.MANUAL, List.of());

        assertThat(result.success()).isTrue();
        verify(provider).streamChat(anyList(), any(), eq(List.of()));
        assertThat(sm.getHistory().get(0).content()).contains("## Conversation Summary");
        assertThat(result.tokensAfter()).isPositive()
            .isEqualTo(new TokenEstimator().estimateMessages(sm.getHistory()));
    }

    @Test void emptyOrInterruptedSummaryLeavesExistingHistoryIntact() {
        var sm = new InMemorySessionManager();
        sm.addUserMessage("preserve the API");
        var before = List.copyOf(sm.getHistory());
        var provider = mock(LlmProvider.class);
        var broken = mock(StreamEventIterator.class);
        when(broken.hasNext()).thenReturn(true, false);
        when(broken.next()).thenReturn(new StreamEvent.ContentDelta("truncated"));
        var blank = summaryIterator("<summary> </summary>");
        when(provider.streamChat(anyList(), any(), eq(List.of()))).thenReturn(broken, blank);
        var service = buildService(sm, provider);
        for (int n = 0; n < 2; n++) {
            assertThat(service.compact(CompactTrigger.MANUAL, List.of()).success()).isFalse();
            assertThat(sm.getHistory()).isEqualTo(before);
        }
        verify(broken).close();
    }

    @Test void keepsLatestUserConstraintAndCompleteToolRoundAfterCompaction() {
        var sm = new InMemorySessionManager();
        sm.addUserMessage("Keep the API unchanged");
        for (int i = 0; i < 6; i++) {
            String id = "tool-" + i;
            sm.addToolMessages(List.of(new com.lavendercode.core.tool.ToolCall(id, "read_file", Map.of("path", "a"))),
                List.of(com.lavendercode.core.tool.ToolResult.success("ok", "x".repeat(9000))));
        }
        var provider = mock(LlmProvider.class);
        var summary = summaryIterator("<summary>short</summary>");
        when(provider.streamChat(anyList(), any(), eq(List.of()))).thenReturn(summary);
        var result = buildService(sm, provider).compact(CompactTrigger.AUTO, List.of());
        assertThat(result.success()).isTrue();
        assertThat(sm.getHistory()).anyMatch(m -> "Keep the API unchanged".equals(m.content()));
        assertThat(sm.getHistory().getLast().toolCallId()).isEqualTo("tool-5");
        assertThat(sm.getHistory().get(sm.getHistory().size() - 2).toolCalls().getFirst().id()).isEqualTo("tool-5");
        assertThat(result.tokensAfter()).isPositive().isLessThan(result.tokensBefore());
    }

    @Test
    void reportsSummaryUsageSeparatelyAndOnlyCountsFinalUsagePerRequest() {
        var sm = new InMemorySessionManager();
        sm.addUserMessage("first question");
        sm.addUserMessage("keep this constraint");
        var provider = mock(LlmProvider.class);
        var retry = mock(StreamEventIterator.class);
        when(retry.hasNext()).thenReturn(true, true, false);
        when(retry.next()).thenReturn(new StreamEvent.Usage(90, 1), new StreamEvent.StreamError("prompt_too_long", 400));
        var done = mock(StreamEventIterator.class);
        when(done.hasNext()).thenReturn(true, true, true, true, false);
        when(done.next()).thenReturn(new StreamEvent.ContentDelta("<summary>ok</summary>"),
            new StreamEvent.Usage(100, 2), new StreamEvent.Usage(100, 7), new StreamEvent.StreamComplete());
        when(provider.streamChat(anyList(), any(), eq(List.of()))).thenReturn(retry, done);
        var service = buildService(sm, provider);
        var events = new ArrayList<ContextEvent>();
        service.setEventSink(events::add);
        var result = service.compact(CompactTrigger.AUTO, List.of());
        assertThat(result.success()).isTrue();
        assertThat(result.summaryUsage()).isEqualTo(new SummaryUsage(2, 2, 190, 8));
        assertThat(((ContextEvent.Compacted) events.getLast()).summaryUsage()).isEqualTo(result.summaryUsage());
    }

    @Test
    void autoFailureTripsCircuitBreaker() {
        SessionManager sm = new InMemorySessionManager();
        for (int i = 0; i < 5; i++) {
            sm.addUserMessage("user-" + i);
        }
        LlmProvider provider = mock(LlmProvider.class);
        when(provider.streamChat(anyList(), any(), eq(List.of())))
            .thenAnswer(inv -> errorIterator("prompt_too_long", 400));

        CompactionService service = buildService(sm, provider);
        List<CompactResult> results = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            results.add(service.compact(CompactTrigger.AUTO, List.of()));
        }
        assertThat(results).allMatch(r -> !r.success());
        CompactResult blocked = service.compact(CompactTrigger.AUTO, List.of());
        assertThat(blocked.success()).isFalse();
        assertThat(blocked.error()).contains("circuit breaker");
    }
}
