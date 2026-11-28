package com.lavendercode.chat.terminal;

import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

final class TerminalInputBox {
    static final int BORDER_ROWS = 2;
    static final int MIN_COLUMNS = 16;
    private static final int SIDE_COLUMNS = 4;
    private static final Pattern NON_PRINTING = Pattern.compile("[\\p{Cc}&&[^\\n]]");

    record Layout(List<AttributedString> rows, int rowsBelowCursor, int cursorColumn) {}

    private TerminalInputBox() {}

    static Layout layout(Theme theme, int columns, int maxDraftRows, String draft, int cursorIndex) {
        int bodyColumns = columns - SIDE_COLUMNS;
        var visibleDraft = theme.apply(StyleCatalog.INPUT_BG, sanitize(draft));
        var body = layoutDraft(visibleDraft, bodyColumns, maxDraftRows, cursorIndex);

        var rows = new ArrayList<AttributedString>();
        rows.add(topBorder(theme, columns));
        for (AttributedString line : body.rows()) {
            rows.add(new AttributedStringBuilder()
                .append(theme.apply(StyleCatalog.INPUT_BORDER, "│ "))
                .append(line)
                .append(theme.apply(StyleCatalog.INPUT_BG, " ".repeat(bodyColumns - line.columnLength())))
                .append(theme.apply(StyleCatalog.INPUT_BORDER, " │"))
                .toAttributedString());
        }
        rows.add(theme.apply(StyleCatalog.INPUT_BORDER, "╰" + "─".repeat(columns - 2) + "╯"));
        return new Layout(rows, body.rowsBelowCursor() + 1, body.cursorColumn() + SIDE_COLUMNS / 2);
    }

    static Layout layoutPlain(Theme theme, int columns, int maxDraftRows, String draft, int cursorIndex) {
        String prompt = "> ";
        var visibleDraft = new AttributedStringBuilder()
            .append(theme.apply(StyleCatalog.PROMPT, prompt))
            .append(sanitize(draft))
            .toAttributedString();
        return layoutDraft(visibleDraft, columns, maxDraftRows, cursorIndex + prompt.length());
    }

    private static Layout layoutDraft(AttributedString draft, int columns, int maxDraftRows, int cursorIndex) {
        var draftRows = draft.columnSplitLength(columns, true, true);
        int cursorRow = 0;
        int cursorOffset = cursorIndex;
        while (cursorRow < draftRows.size() - 1 && cursorOffset >= draftRows.get(cursorRow).length()) {
            cursorOffset -= draftRows.get(cursorRow).length();
            cursorRow++;
        }
        int cursorColumn = draftRows.get(cursorRow).subSequence(0, cursorOffset).columnLength();
        int first = Math.max(0, cursorRow - maxDraftRows + 1);
        int end = Math.min(draftRows.size(), first + maxDraftRows);

        var rows = new ArrayList<AttributedString>();
        for (int i = first; i < end; i++) {
            AttributedString line = draftRows.get(i);
            if (line.length() > 0 && line.charAt(line.length() - 1) == '\n') {
                line = line.subSequence(0, line.length() - 1);
            }
            rows.add(line);
        }
        return new Layout(rows, end - cursorRow - 1, cursorColumn);
    }

    private static String sanitize(String draft) {
        return NON_PRINTING.matcher(draft).replaceAll(" ");
    }

    private static AttributedString topBorder(Theme theme, int columns) {
        var top = new AttributedStringBuilder()
            .append(theme.apply(StyleCatalog.INPUT_BORDER, "╭─ "))
            .append(theme.apply(StyleCatalog.PROMPT, "输入"))
            .append(theme.apply(StyleCatalog.INPUT_BORDER, " "));
        return top.append(theme.apply(StyleCatalog.INPUT_BORDER,
            "─".repeat(columns - top.columnLength() - 1) + "╮")).toAttributedString();
    }
}
