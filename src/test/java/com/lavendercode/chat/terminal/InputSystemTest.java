package com.lavendercode.chat.terminal;

import org.jline.terminal.impl.DumbTerminal;
import org.jline.utils.NonBlockingInputStream;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class InputSystemTest {

    @Test
    void executeCommandRecordHoldsRawInput() {
        var event = new InputEvent.ExecuteCommand("/exit");
        assertThat(event.rawInput()).isEqualTo("/exit");
    }

    @Test
    void cancelAgentRecordExists() {
        var event = new InputEvent.CancelAgent();
        assertThat(event).isInstanceOf(InputEvent.class);
    }

    @Test
    void scrollEventRecordHoldsCommand() {
        var event = new InputEvent.ScrollEvent("up");
        assertThat(event.command()).isEqualTo("up");
    }

    @Test
    void arrowsAndDeleteEditTheMiddleOfTheDraftWithoutCancelling() throws Exception {
        assertThat(readEvents("abcd\033[D\033OD\033[C\033[3~X\r"))
            .containsExactly(new InputEvent.SendMessage("abcX"), new InputEvent.Shutdown());
    }

    @Test
    void homeAndEndMoveWithinTheCurrentLine() throws Exception {
        assertThat(readEvents("first\nsecond\033OH>\033[D\033[D\033[HX\033[F!\r"))
            .containsExactly(new InputEvent.SendMessage("Xfirst!\n>second"), new InputEvent.Shutdown());
    }

    @Test
    void backspaceAndDeleteRemoveWholeEmojiInAChineseDraft() throws Exception {
        assertThat(readEvents("\033[200~甲👩‍💻👍🏽乙\033[201~\033[D\177\033[D\033[3~中\r"))
            .containsExactly(new InputEvent.SendMessage("甲中乙"), new InputEvent.Shutdown());
    }

    @Test
    void onlyStandaloneEscapeCancels() throws Exception {
        assertThat(readEvents("a\033[99~\033[99z\033OPb\r\033"))
            .containsExactly(new InputEvent.SendMessage("ab"), new InputEvent.CancelAgent(), new InputEvent.Shutdown());
    }

    @Test
    void resumeHandsOffTheTerminalBeforeReadingTheNextDraft() throws Exception {
        var inputQueue = new LinkedBlockingQueue<InputEvent>();
        var renderQueue = new LinkedBlockingQueue<RenderEvent>();
        var input = scriptedKeys("/resume\rselected-session\r");
        try (var terminal = new DumbTerminal("test", "dumb", input, new ByteArrayOutputStream(),
            StandardCharsets.UTF_8)) {
            var inputSystem = new InputSystem(terminal, inputQueue, renderQueue, new InputAreaLayout(),
                null, mock(NetworkOrchestrator.class), Path.of("sessions"));
            var worker = Thread.startVirtualThread(inputSystem::run);
            try {
                var command = (InputEvent.ExecuteCommand) inputQueue.poll(2, TimeUnit.SECONDS);
                assertThat(command).isNotNull();
                assertThat(command.rawInput()).isEqualTo("/resume");
                assertThat(inputQueue.poll(900, TimeUnit.MILLISECONDS)).isNull();
                command.terminalReleased().countDown();
                assertThat(inputQueue.poll(2, TimeUnit.SECONDS)).isEqualTo(new InputEvent.SendMessage("selected-session"));
            } finally {
                inputSystem.requestShutdown();
                worker.interrupt();
                worker.join(2_000);
            }
        }
    }

    private static List<InputEvent> readEvents(String keys) throws Exception {
        var inputQueue = new LinkedBlockingQueue<InputEvent>();
        var renderQueue = new LinkedBlockingQueue<RenderEvent>() {
            @Override
            public void put(RenderEvent event) throws InterruptedException {
                if (event instanceof RenderEvent.UpdateInputDraft draft && draft.done() != null) {
                    draft.done().countDown();
                }
                super.put(event);
            }
        };
        var input = scriptedKeys(keys);
        try (var terminal = new DumbTerminal("test", "dumb", input, new ByteArrayOutputStream(),
            StandardCharsets.UTF_8)) {
            new InputSystem(terminal, inputQueue, renderQueue, new InputAreaLayout()).run();
        }
        return List.copyOf(inputQueue);
    }

    // All bytes are already available. A JLine helper thread scheduled after the ESC timeout
    // would turn a complete cursor sequence into a standalone cancel event on a busy machine.
    private static NonBlockingInputStream scriptedKeys(String keys) {
        byte[] bytes = keys.getBytes(StandardCharsets.UTF_8);
        return new NonBlockingInputStream() {
            private int offset;

            @Override public int read(long timeout, boolean peek) {
                if (offset == bytes.length) return EOF;
                int value = Byte.toUnsignedInt(bytes[offset]);
                if (!peek) offset++;
                return value;
            }
        };
    }
}
