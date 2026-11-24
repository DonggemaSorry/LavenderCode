package com.lavendercode.chat.terminal;

import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;

import java.util.regex.Pattern;

final class TerminalStatusLine {

    private static final AttributedStyle MODEL_STYLE = AttributedStyle.DEFAULT.foreground(181, 148, 220).bold();
    private static final Pattern ROW_BREAKS_AND_CONTROLS = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}]+");
    private static final String ELLIPSIS = "…";

    private TerminalStatusLine() {}

    static String render(Terminal terminal, Theme theme, int width, String modelName,
                         String modeLabel, String statusText, int tokenCount) {
        // Leave a column free so the newline after the status does not follow an automatic wrap.
        if (width <= 1) {
            return "";
        }
        int columns = width - 1;
        var separator = theme.apply(StyleCatalog.INPUT_BORDER, " · ");
        var model = new AttributedString(singleLine(modelName), MODEL_STYLE);
        String mode = singleLine(modeLabel);
        var permissions = mode.isEmpty() ? AttributedString.EMPTY : new AttributedString("权限 " + mode);
        String currentAction = singleLine(statusText);
        var action = new AttributedString(currentAction.isEmpty() ? "就绪" : currentAction);

        // Leave space for live details before deciding how much of the model fits.
        int modelColumns = columns - action.columnLength() - separator.columnLength();
        if (!permissions.isEmpty()) {
            modelColumns -= permissions.columnLength() + separator.columnLength();
        }

        var line = new AttributedStringBuilder();
        line.append(clip(model, modelColumns));
        appendDetail(line, separator, permissions, columns);
        appendDetail(line, separator, action, columns);

        if (tokenCount > 0 && !line.isEmpty()) {
            var tokens = theme.apply(StyleCatalog.INPUT_BORDER, tokenCount + " tok");
            if (line.columnLength() + separator.columnLength() + tokens.columnLength() <= columns) {
                line.append(separator).append(tokens);
            }
        }
        return line.toAnsi(terminal);
    }

    private static void appendDetail(AttributedStringBuilder line, AttributedString separator,
                                     AttributedString detail, int columns) {
        int separatorColumns = line.isEmpty() ? 0 : separator.columnLength();
        var visible = clip(detail, columns - line.columnLength() - separatorColumns);
        if (!visible.isEmpty()) {
            if (!line.isEmpty()) {
                line.append(separator);
            }
            line.append(visible);
        }
    }

    private static AttributedString clip(AttributedString text, int columns) {
        if (columns <= 0) {
            return AttributedString.EMPTY;
        }
        if (text.columnLength() <= columns) {
            return text;
        }
        var prefix = text.columnSubSequence(0, columns - 1);
        if (prefix.isEmpty()) {
            return AttributedString.EMPTY;
        }
        return new AttributedStringBuilder().append(prefix)
            .append(ELLIPSIS, text.styleAt(0)).toAttributedString();
    }

    private static String singleLine(String text) {
        return text == null ? "" : ROW_BREAKS_AND_CONTROLS.matcher(text).replaceAll(" ").strip();
    }
}
