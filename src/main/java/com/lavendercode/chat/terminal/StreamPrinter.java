package com.lavendercode.chat.terminal;

import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;
import org.jline.utils.InfoCmp;

import java.util.ArrayList;
import java.util.List;

/**
 * Incremental content printer for native-scroll mode.
 * Tracks printed state and only outputs new/changed content,
 * avoiding full-viewport redraws on every streaming delta.
 */
final class StreamPrinter {

    private static final AttributedStyle ROLE_SYSTEM =
        AttributedStyle.DEFAULT.foreground(AttributedStyle.YELLOW);
    private static final AttributedStyle TOOL_STYLE =
        AttributedStyle.DEFAULT.foreground(136, 136, 136);
    private static final AttributedStyle TOOL_OK_STYLE =
        AttributedStyle.DEFAULT.foreground(100, 200, 100);
    private static final AttributedStyle TOOL_ERR_STYLE =
        AttributedStyle.DEFAULT.foreground(220, 80, 80);

    private final Terminal terminal;
    private final TerminalFrame frame;
    private final boolean ownsFrame;
    private final AttributedString assistantPrefix;
    private final AttributedStyle userStyle;

    /** Number of block rows already committed to terminal history. */
    private int printedLineCount;
    private List<String> previewRows = List.of();

    StreamPrinter(Terminal terminal) {
        this(terminal, new TerminalFrame(terminal), Theme.dark(), true);
    }

    StreamPrinter(Terminal terminal, TerminalFrame frame, Theme theme) {
        this(terminal, frame, theme, false);
    }

    private StreamPrinter(Terminal terminal, TerminalFrame frame, Theme theme, boolean ownsFrame) {
        this.terminal = terminal;
        this.frame = frame;
        this.ownsFrame = ownsFrame;
        var rail = theme.styles().getOrDefault(StyleCatalog.ASSISTANT_BORDER, AttributedStyle.DEFAULT);
        var user = theme.styles().getOrDefault(StyleCatalog.USER_MESSAGE, AttributedStyle.DEFAULT);
        Integer colors = terminal.getNumericCapability(InfoCmp.Capability.max_colors);
        if (colors != null && colors < 256) {
            // Use basic ANSI colors when the terminal advertises a small palette.
            rail = rail.foregroundDefault().foreground(AttributedStyle.MAGENTA);
            user = user.foregroundDefault().foreground(AttributedStyle.CYAN);
        }
        this.assistantPrefix = new AttributedString("│ ", rail);
        this.userStyle = user;
    }

    // ===== Streaming content =====

    void appendIncremental(MessageBlock block) {
        printRows(block.allLines(), block.stableLineCount());
        flushOwnedFrame();
    }

    void finalizeMessage(MessageBlock block) {
        List<RenderedLine> lines = block != null ? block.allLines() : List.of();
        printRows(lines, lines.size());
        reset();
        flushOwnedFrame();
    }

    private void printRows(List<RenderedLine> lines, int stableCount) {
        // Keep the mutable tail in the viewport with room for the composer.
        int previewLimit = frame.canRepaintRows() ? Math.max(1, terminal.getHeight() / 3) : 0;
        int firstPreviewRow = Math.max(stableCount, lines.size() - previewLimit);
        List<String> rows = new ArrayList<>();
        for (int i = printedLineCount; i < stableCount; i++) {
            rows.add(formatRow(lines.get(i)));
        }
        int newlyCommitted = rows.size();
        for (int i = firstPreviewRow; i < lines.size(); i++) {
            rows.add(formatRow(lines.get(i)));
        }
        int newPreviewSize = rows.size() - newlyCommitted;
        paintRows(rows, newPreviewSize);
        previewRows = List.copyOf(rows.subList(newlyCommitted, rows.size()));
        printedLineCount = Math.max(stableCount, printedLineCount);
    }

    private void paintRows(List<String> rows, int newPreviewSize) {
        int unchanged = 0;
        while (unchanged < rows.size() && unchanged < previewRows.size()
                && rows.get(unchanged).equals(previewRows.get(unchanged))) {
            unchanged++;
        }

        int row = Math.max(0, previewRows.size() - 1);
        if (unchanged < rows.size()) {
            if (unchanged > row) {
                newline();
            } else if (!previewRows.isEmpty()) {
                moveRow(row, unchanged);
                frame.puts(InfoCmp.Capability.carriage_return);
            }
            for (int i = unchanged; i < rows.size(); i++) {
                if (i > unchanged) newline();
                frame.print(rows.get(i));
                if (i < previewRows.size()) frame.puts(InfoCmp.Capability.clr_eol);
            }
            row = rows.size() - 1;
        }

        // Styling or table buffering can shrink the preview and leave stale rows below it.
        for (int i = rows.size(); i < previewRows.size(); i++) {
            moveRow(row, i);
            frame.puts(InfoCmp.Capability.carriage_return);
            frame.puts(InfoCmp.Capability.clr_eol);
            row = i;
        }

        int targetRow = newPreviewSize == 0 ? rows.size() : rows.size() - 1;
        if (row < targetRow) {
            newline();
        } else if (row > targetRow) {
            moveRow(row, targetRow);
        }
    }

    private void moveRow(int from, int to) {
        InfoCmp.Capability direction = from > to
            ? InfoCmp.Capability.cursor_up : InfoCmp.Capability.cursor_down;
        for (int i = 0; i < Math.abs(from - to); i++) {
            frame.puts(direction);
        }
    }

    private void newline() {
        frame.print("\r\n");
    }

    private void flushOwnedFrame() {
        if (ownsFrame) frame.flush();
    }

    // ===== Tool rows =====

    void printToolCall(String toolName, String paramsSummary) {
        clearPreview();
        String shortName = shortenToolName(toolName);
        String line = "● " + shortName;
        if (paramsSummary != null && !paramsSummary.isEmpty()) {
            line += "(" + paramsSummary + ")";
        }
        line += "  → running";
        frame.print(new AttributedString(line, TOOL_STYLE).toAnsi(terminal));
        newline();
        flushOwnedFrame();
    }

    void printToolResult(String summary, boolean success) {
        clearPreview();
        AttributedStyle style = success ? TOOL_OK_STYLE : TOOL_ERR_STYLE;
        String prefix = success ? "  ✓ " : "  ✗ ";
        String line = prefix + (summary != null ? summary : "");
        frame.print(new AttributedString(line, style).toAnsi(terminal));
        newline();
        flushOwnedFrame();
    }

    // ===== Direct message printing =====

    void printUserMessage(String text) {
        clearPreview();
        String[] lines = text.split("\\r\\n|[\\r\\n]", -1);
        var firstLine = new AttributedStringBuilder()
            .append("You: ", userStyle.bold())
            .append(lines[0], userStyle);
        frame.print(firstLine.toAnsi(terminal));
        newline();
        for (int i = 1; i < lines.length; i++) {
            frame.print(new AttributedString(lines[i], userStyle).toAnsi(terminal));
            newline();
        }
        flushOwnedFrame();
    }

    void printSystemMessage(String text) {
        clearPreview();
        frame.print(new AttributedString(text, ROLE_SYSTEM).toAnsi(terminal));
        newline();
        flushOwnedFrame();
    }

    // ===== State management =====

    void reset() {
        printedLineCount = 0;
        previewRows = List.of();
    }

    int printedLineCount() { return printedLineCount; }

    boolean hasPartialLine() { return !previewRows.isEmpty(); }

    // ===== Internal helpers =====

    private void clearPreview() {
        paintRows(List.of(), 0);
        previewRows = List.of();
    }

    private String formatRow(RenderedLine line) {
        AttributedStringBuilder styled = new AttributedStringBuilder();
        styled.append(assistantPrefix);
        for (AttributedString seg : line.segments()) {
            styled.append(seg);
        }
        return styled.toAnsi(terminal);
    }

    private static String shortenToolName(String toolName) {
        return switch (toolName) {
            case "read_file" -> "Read";
            case "write_file" -> "Write";
            case "edit_file" -> "Edit";
            case "execute_command" -> "Bash";
            case "search_file" -> "Glob";
            case "search_content" -> "Grep";
            default -> toolName;
        };
    }
}
