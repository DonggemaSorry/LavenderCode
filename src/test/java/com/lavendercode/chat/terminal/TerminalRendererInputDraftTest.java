package com.lavendercode.chat.terminal;

import com.lavendercode.core.permission.HitlRequest;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;
import org.jline.utils.AttributedString;
import org.jline.utils.Curses;
import org.jline.utils.InfoCmp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;

class TerminalRendererInputDraftTest {

    private Terminal terminal;
    private TerminalRenderer renderer;
    private CapturedOutput output;

    private static final class CapturedOutput extends ByteArrayOutputStream {
        int flushes;

        @Override
        public void flush() {
            flushes++;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        output = new CapturedOutput();
        terminal = new DumbTerminal("test", "xterm", new ByteArrayInputStream(new byte[0]),
            output, StandardCharsets.UTF_8) {
            @Override
            public String getStringCapability(InfoCmp.Capability capability) {
                return switch (capability) {
                    case enter_alt_charset_mode, exit_alt_charset_mode -> null;
                    default -> super.getStringCapability(capability);
                };
            }
        };
        terminal.setSize(new Size(80, 24));
        renderer = new TerminalRenderer(
            terminal,
            new LinkedBlockingQueue<>(),
            Theme.dark(),
            "test",
            "model",
            new InputAreaLayout()
        );
    }

    @AfterEach
    void tearDown() throws Exception {
        if (terminal != null) {
            terminal.close();
        }
    }

    @Test
    void completionMenuRedrawPreservesCurrentDraft() {
        renderer.handle(new RenderEvent.UpdateInputDraft("hello", 5));

        renderer.handle(new RenderEvent.CompletionMenu(
            List.of(new RenderEvent.CompletionEntry("help", "show help")),
            0,
            true
        ));

        assertThat(renderer.currentDraft()).isEqualTo("hello");
        assertThat(renderer.currentCursorIndex()).isEqualTo(5);
    }

    @Test
    void statusUpdatePreservesCurrentDraft() {
        renderer.handle(new RenderEvent.UpdateInputDraft("still typing", 12));

        renderer.handle(new RenderEvent.StatusUpdate("", "model", null, 0));

        assertThat(renderer.currentDraft()).isEqualTo("still typing");
        assertThat(renderer.currentCursorIndex()).isEqualTo(12);
    }

    @Test
    void updateInputDraftCanClearDraft() {
        renderer.handle(new RenderEvent.UpdateInputDraft("hello", 5));
        renderer.handle(new RenderEvent.UpdateInputDraft("", 0));

        assertThat(renderer.currentDraft()).isEmpty();
        assertThat(renderer.currentCursorIndex()).isZero();
    }

    @Test
    void rendersModeAndProgressOnASeparateLineFromDraft() {
        renderer.handle(new RenderEvent.UpdateInputDraft("draft text", 10));
        output.reset();

        renderer.handle(new RenderEvent.StatusUpdate("plan", "deepseek-chat", "正在读取文件", 42));

        String screen = output.toString(StandardCharsets.UTF_8)
            .replaceAll("\\x1b\\[[0-?]*[ -/]*[@-~]", "");
        assertThat(screen.lines().toList()).anySatisfy(line ->
            assertThat(line).contains("plan", "deepseek-chat", "正在读取文件").doesNotContain("draft text"));
        assertThat(screen.lines().toList()).anySatisfy(line ->
            assertThat(line).contains("draft text").doesNotContain("deepseek-chat"));
    }

    @Test
    void restoresDraftAndStatusWhenAFrameOnlyAddsStreamingContent() {
        renderer.handle(new RenderEvent.StatusUpdate("default", "deepseek-chat", "正在回复", 42));
        renderer.handle(new RenderEvent.UpdateInputDraft("my next question", 16));
        output.reset();

        renderer.handle(new RenderEvent.AppendToMessage("first words"));

        assertThat(output.toString(StandardCharsets.UTF_8))
            .contains("first words", "deepseek-chat", "my next question");
    }

    @Test
    void completionMenuIsSafeWhenTerminalReportsZeroColumns() {
        terminal.setSize(new Size(0, 24));

        renderer.handle(new RenderEvent.CompletionMenu(
            List.of(new RenderEvent.CompletionEntry("help", "show help")), 0, true));

        assertThat(output.toString(StandardCharsets.UTF_8)).contains("/help");
    }

    @Test
    void flushesTheCompletedLineAndInputTogether() {
        renderer.handle(new RenderEvent.AppendToMessage("first words"));
        int before = output.flushes;

        renderer.handle(new RenderEvent.FinalizeMessage());

        assertThat(output.flushes - before).isEqualTo(1);
    }

    @Test
    void keepsParametersAndTheSelectedChoiceVisibleInAShortTerminal() {
        terminal.setSize(new Size(80, 6));

        renderer.handle(new RenderEvent.PermissionPrompt(
            new HitlRequest("Bash", "git status\ngit diff", "Needs confirmation", 2),
            new CompletableFuture<>()));

        assertThat(output.toString(StandardCharsets.UTF_8))
            .contains("Bash", "git status git diff", "3. 拒绝本次");
    }

    @Test
    void labelsAndFramesAnEmptyInputArea() {
        renderer.handle(new RenderEvent.UpdateInputDraft("", 0));

        assertThat(paintedText()).contains("╭─ 输入 ", "│ ", "╰─");
    }

    @Test
    void keepsWrappedAndMultilineChineseDraftInsideTheFrame() {
        terminal.setSize(new Size(20, 14));
        String draft = "一二三四五六七八九十\n下一行";

        renderer.handle(new RenderEvent.UpdateInputDraft(draft, draft.length()));

        var body = paintedText().lines().filter(line -> line.startsWith("│")).toList();
        assertThat(body).hasSize(3);
        assertThat(body).allSatisfy(line -> {
            assertThat(line).endsWith("│");
            assertThat(new AttributedString(line).columnLength()).isEqualTo(19);
        });
        assertThat(body.getLast()).contains("下一行");
    }

    @Test
    void placesTheCaretInsideAWrappedDraftInANarrowTerminal() {
        terminal.setSize(new Size(12, 16));
        renderer.handle(new RenderEvent.UpdateInputDraft("甲乙丙丁戊己庚", 1));

        String column = Curses.tputs(terminal.getStringCapability(InfoCmp.Capability.column_address), 4);
        String cursorVisible = Curses.tputs(terminal.getStringCapability(InfoCmp.Capability.cursor_visible));
        assertThat(output.toString(StandardCharsets.UTF_8)).endsWith(column + cursorVisible);

        output.reset();
        renderer.handle(new RenderEvent.AppendToMessage("new"));
        String down = Curses.tputs(terminal.getStringCapability(InfoCmp.Capability.parm_down_cursor), 1);
        assertThat(output.toString(StandardCharsets.UTF_8)).startsWith(down).contains("new");
    }

    @Test
    void erasesFromTheBottomOfTheFrameWhenTheCursorIsInsideIt() {
        renderer.handle(new RenderEvent.UpdateInputDraft("draft", 5));
        output.reset();

        renderer.handle(new RenderEvent.AppendToMessage("new output"));

        String down = Curses.tputs(terminal.getStringCapability(InfoCmp.Capability.parm_down_cursor), 1);
        String erase = Curses.tputs(terminal.getStringCapability(InfoCmp.Capability.clr_eol));
        assertThat(output.toString(StandardCharsets.UTF_8)).startsWith(down).contains(erase, "draft");
    }

    private String paintedText() {
        return AttributedString.stripAnsi(output.toString(StandardCharsets.UTF_8));
    }
}
