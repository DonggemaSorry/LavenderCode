package com.lavendercode.chat.terminal;

import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.Options;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.provider.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class StreamingChatServiceTest {

    @Test
    void shouldConvertStreamEventsToDeltaEvents() throws Exception {
        LlmProvider provider = mock(LlmProvider.class);
        StreamEventIterator iterator = mock(StreamEventIterator.class);
        when(iterator.hasNext()).thenReturn(true, true, false);
        when(iterator.next())
            .thenReturn(new StreamEvent.ContentDelta("hello"))
            .thenReturn(new StreamEvent.ContentDelta(" world"));
        when(provider.streamChat(anyList(), any())).thenReturn(iterator);

        LlmConfig config = new LlmConfig(
            List.of(ProviderConfig.of("openai-compatible", "openai-compatible", "model", "http://localhost", "key", null)),
            null
        );

        List<DeltaEvent> received = new ArrayList<>();
        CountDownLatch latch = new CountDownLatch(3);

        StreamingChatService service = new StreamingChatService();
        service.submit(provider, List.of(), config, delta -> {
            received.add(delta);
            latch.countDown();
        });

        latch.await(2, TimeUnit.SECONDS);

        assertThat(received).hasSize(3);
        assertThat(received.get(0)).isInstanceOf(DeltaEvent.Content.class);
        assertThat(((DeltaEvent.Content) received.get(0)).text()).isEqualTo("hello");
        assertThat(received.get(1)).isInstanceOf(DeltaEvent.Content.class);
        assertThat(received.get(2)).isInstanceOf(DeltaEvent.Complete.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aStreamErrorEndsTheRequestWithoutReportingCompletion(boolean withTools) throws Exception {
        LlmProvider provider = mock(LlmProvider.class);
        StreamEventIterator iterator = mock(StreamEventIterator.class);
        when(iterator.hasNext()).thenReturn(true, false);
        when(iterator.next()).thenReturn(new StreamEvent.StreamError("fail", 500));
        if (withTools) {
            when(provider.streamChat(anyList(), any(), anyList())).thenReturn(iterator);
        } else {
            when(provider.streamChat(anyList(), any())).thenReturn(iterator);
        }

        List<DeltaEvent> received = new ArrayList<>();
        CountDownLatch closed = new CountDownLatch(1);
        doAnswer(invocation -> {
            closed.countDown();
            return null;
        }).when(iterator).close();

        StreamingChatService service = new StreamingChatService();
        try {
            if (withTools) {
                service.submit(provider, List.of(), null, List.of(), received::add);
            } else {
                service.submit(provider, List.of(), null, received::add);
            }

            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(received).containsExactly(new DeltaEvent.Error("fail", 500));
        } finally {
            service.shutdown();
        }
    }

    @Test
    void cancelShouldStopProcessing() throws Exception {
        LlmProvider provider = mock(LlmProvider.class);
        StreamEventIterator iterator = mock(StreamEventIterator.class);
        when(iterator.hasNext()).thenReturn(true);
        when(provider.streamChat(anyList(), any())).thenReturn(iterator);

        CountDownLatch started = new CountDownLatch(1);
        StreamingChatService service = new StreamingChatService();
        RequestContext ctx = service.submit(provider, List.of(), null, delta -> {
            started.countDown();
            try { Thread.sleep(1000); } catch (Exception ignored) {}
        });

        started.await(1, TimeUnit.SECONDS);
        assertThat(ctx.isCancelled()).isFalse();
        service.cancel(ctx);
        assertThat(ctx.isCancelled()).isTrue();
    }

    @Test
    void shutdownShouldStopIoPool() throws Exception {
        StreamingChatService service = new StreamingChatService();
        service.shutdown();
    }
}
