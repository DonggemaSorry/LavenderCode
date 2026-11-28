package com.lavendercode.chat.terminal;

import com.lavendercode.core.provider.Role;
import org.jline.terminal.Size;
import org.jline.terminal.impl.DumbTerminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStyle;
import org.jline.utils.InfoCmp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class StreamPrinterTest {
    private static final String CURSOR_UP = "\u001b[A";
    private static final String CLEAR_TO_END = "\u001b[K";
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final MessageBlock block = new MessageBlock(Role.ASSISTANT);
    private DumbTerminal terminal;
    private StreamPrinter printer;

    @BeforeEach
    void setUp() throws IOException {
        startTerminal("dumb");
    }

    private void startTerminal(String type) throws IOException {
        terminal = new DumbTerminal("test", type, new ByteArrayInputStream(new byte[0]),
                output, StandardCharsets.UTF_8) {
            @Override
            public String getStringCapability(InfoCmp.Capability capability) {
                return switch (capability) {
                    case cursor_up -> CURSOR_UP;
                    case cursor_down -> "\u001b[B";
                    case carriage_return -> "\r";
                    case clr_eol -> CLEAR_TO_END;
                    case enter_alt_charset_mode, exit_alt_charset_mode -> null;
                    default -> super.getStringCapability(capability);
                };
            }
        };
        terminal.setSize(new Size(80, 24));
        printer = new StreamPrinter(terminal);
    }

    @AfterEach
    void tearDown() throws IOException {
        terminal.close();
    }

    @Test
    void newlineCommitsPreviouslyDisplayedLineWithoutRepaintingIt() {
        assertThat(append("alpha", 77)).isEqualTo("│ alpha");
        assertThat(append("\n", 77)).isEqualTo("\n");
        assertThat(printer.hasPartialLine()).isFalse();
        assertThat(append("beta", 77)).isEqualTo("│ beta");
    }

    @Test
    void unchangedPlainLineCommitsWithoutRepaintingOnAColorTerminal() throws IOException {
        terminal.close();
        startTerminal("xterm-256color");
        assertThat(append("alpha", 77)).contains("\u001b[", "alpha");

        assertThat(append("\n", 77)).isEqualTo("\n");
    }

    @Test
    void userLabelAndEveryBodyLineUseTheUserColor() throws IOException {
        terminal.close();
        startTerminal("xterm-256color");
        var theme = Theme.dark();
        var sample = AttributedString.fromAnsi(
            theme.apply(StyleCatalog.USER_MESSAGE, "sample").toAnsi(terminal));

        printer.printUserMessage("first\nsecond\r\nthird");
        String[] lines = output.toString(StandardCharsets.UTF_8).split("\r\n", -1);

        assertThat(lines).hasSize(4);
        var first = AttributedString.fromAnsi(lines[0]);
        assertThat(first.toString()).isEqualTo("You: first");
        assertThat(first.styleAt(0)).isEqualTo(sample.styleAt(0).bold());
        assertThat(first.styleAt(5)).isEqualTo(sample.styleAt(0));
        for (int i = 1; i <= 2; i++) {
            var continued = AttributedString.fromAnsi(lines[i]);
            assertThat(continued.toString()).isEqualTo(i == 1 ? "second" : "third");
            assertThat(continued.styleAt(0)).isEqualTo(sample.styleAt(0));
        }
    }

    @Test
    void assistantUsesTheThemeRailAndRetainsMarkdownStyles() throws IOException {
        terminal.close();
        startTerminal("xterm-256color");
        var theme = Theme.dark();
        var rail = AttributedString.fromAnsi(
            theme.apply(StyleCatalog.ASSISTANT_BORDER, "│").toAnsi(terminal));
        var user = AttributedString.fromAnsi(
            theme.apply(StyleCatalog.USER_MESSAGE, "sample").toAnsi(terminal));

        var row = AttributedString.fromAnsi(append("**bold** plain\n", 77));

        assertThat(row.toString()).isEqualTo("│ bold plain\n");
        assertThat(row.styleAt(0)).isEqualTo(rail.styleAt(0));
        assertThat(row.styleAt(2)).isEqualTo(row.styleAt(7).bold());
        assertThat(row.styleAt(7)).isNotEqualTo(user.styleAt(0));
    }

    @Test
    void rolesStayDistinctWithAnEightColorPalette() throws IOException {
        terminal.close();
        startTerminal("ansi");
        assertThat(terminal.getNumericCapability(InfoCmp.Capability.max_colors)).isEqualTo(8);

        printer.printUserMessage("question");
        var user = AttributedString.fromAnsi(output.toString(StandardCharsets.UTF_8));
        var assistant = AttributedString.fromAnsi(append("answer\n", 77));

        assertThat(user.styleAt(5)).isEqualTo(AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN));
        assertThat(assistant.styleAt(0)).isEqualTo(AttributedStyle.DEFAULT.foreground(AttributedStyle.MAGENTA));
        assertThat(assistant.styleAt(2)).isEqualTo(AttributedStyle.DEFAULT.foreground(AttributedStyle.WHITE));
    }

    @Test
    void userMessagesStillHaveATextLabelOnAColorlessTerminal() {
        printer.printUserMessage("first\nsecond");

        assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("You: first\r\nsecond\r\n");
    }

    @Test
    void closingMarkdownCanReplaceAllRowsOfItsWrappedPreview() {
        assertThat(append("**abcde**", 5)).isEqualTo("│ **abc\n│ de**");

        String closed = append("\n", 5);

        assertThat(closed).startsWith(CURSOR_UP).contains("│ abcde", CLEAR_TO_END);
        assertThat(printer.hasPartialLine()).isFalse();
        assertThat(append("next", 5)).isEqualTo("│ next");
    }

    @Test
    void closingFirstTableRowRemovesItsPreviewWhileBufferingTheTable() {
        assertThat(append("| a | b |", 77)).contains("| a | b |");
        assertThat(append("\n", 77)).contains(CLEAR_TO_END);
        assertThat(printer.hasPartialLine()).isFalse();
        assertThat(append("| --- | --- |\n| 1 | 2 |\n\n", 77)).contains("1", "2");
    }

    @Test
    void longMutablePreviewStaysInViewAndCommitsAllRowsOnClosure() {
        terminal.setSize(new Size(80, 6));
        assertThat(append("abcdefghi", 3)).isEqualTo("│ def\n│ ghi");

        assertThat(append("\n", 3)).contains("│ abc", "│ def", "│ ghi");
        assertThat(printer.hasPartialLine()).isFalse();
    }

    private String append(String delta, int width) {
        output.reset();
        block.append(delta, width);
        printer.appendIncremental(block);
        return output.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
}
