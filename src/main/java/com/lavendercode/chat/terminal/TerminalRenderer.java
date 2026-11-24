package com.lavendercode.chat.terminal;

import com.lavendercode.core.permission.HitlRequest;
import com.lavendercode.core.provider.Role;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.InfoCmp;
import org.jline.utils.Signals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;

/**
 * Simplified renderer for native-scroll mode.
 * Content is printed directly to the primary screen; the terminal handles scrolling.
 * No custom viewport, no scrollbar, no alternate screen buffer.
 */
public class TerminalRenderer {

    private final Terminal terminal;
    private final BlockingQueue<RenderEvent> renderQueue;
    private final List<MessageBlock> blocks;
    private MessageBlock currentAIBlock;
    private MessageBlock pendingFinalize;
    private final TerminalFrame frame;
    private final StreamPrinter streamPrinter;
    private final Theme theme;
    private String modeLabel = "";
    private String modelName = "";
    private String statusText = null;
    private int tokenCount = 0;
    private String currentToolName = "";
    private RenderEvent.PermissionPrompt activePermissionPrompt;
    private int permissionPromptSelection;

    // Input state
    private String currentDraft = "";
    private int currentCursorIndex = 0;
    private int prevChromeRows;
    private int chromeRowsBelowCursor;
    /** True when the prompt was printed on its own line below a partial streaming line. */
    private boolean promptDetached;

    // Frame bookkeeping
    private final List<CountDownLatch> frameLatches = new ArrayList<>();
    private long paintFrameCount;
    private boolean contentDirty;
    private boolean inputDirty;

    // Completion
    private List<RenderEvent.CompletionEntry> completionEntries = List.of();
    private int completionSelectedIndex = 0;
    private boolean completionVisible = false;

    /** Package-visible for tests — apply one event and paint one frame. */
    void handle(RenderEvent event) {
        apply(event);
        paintFrame();
    }

    /** Package-visible for tests — number of paintFrame calls since construction. */
    long paintFrameCount() { return paintFrameCount; }

    String currentDraft() { return currentDraft; }
    int currentCursorIndex() { return currentCursorIndex; }

    public TerminalRenderer(Terminal terminal, BlockingQueue<RenderEvent> renderQueue,
                            Theme theme, String providerName, String modelName,
                            InputAreaLayout inputLayout) {
        this.terminal = terminal;
        this.renderQueue = renderQueue;
        this.blocks = new ArrayList<>();
        this.theme = theme;
        this.modelName = modelName != null ? modelName : "";
        this.frame = new TerminalFrame(terminal);
        this.streamPrinter = new StreamPrinter(terminal, frame, theme);
    }

    public void run() {
        registerResizeHandler();
        // No enter_ca_mode — use primary screen for native scrolling
        terminal.puts(InfoCmp.Capability.cursor_invisible);
        terminal.flush();
        try {
            LavenderSplash.show(terminal);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        try {
            while (true) {
                if (processBatch() < 0) break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            terminal.puts(InfoCmp.Capability.cursor_visible);
            terminal.flush();
        }
    }

    // ===== processBatch: frame coalescing =====

    int processBatch() throws InterruptedException {
        RenderEvent first = renderQueue.take();
        List<RenderEvent> batch = new ArrayList<>();
        batch.add(first);
        renderQueue.drainTo(batch);
        for (RenderEvent e : batch) {
            if (e instanceof RenderEvent.Shutdown) {
                paintFrame();
                return -1;
            }
            apply(e);
        }
        paintFrame();
        return batch.size();
    }

    // ===== apply: state changes + dirty flags =====

    private void apply(RenderEvent event) {
        switch (event) {
            case RenderEvent.AppendToMessage(var text) -> {
                ensureAIBlock();
                int aiWidth = Math.max(1, terminalWidth() - 3);
                currentAIBlock.append(text, aiWidth);
                contentDirty = true;
            }
            case RenderEvent.FinalizeMessage() -> {
                if (currentAIBlock != null) {
                    // 闭合末尾未完成行，让它走同一条逐行着色路径。
                    // 原生滚动下历史行不可重绘，不再做整体 Markdown 重渲染。
                    String rawText = currentAIBlock.getRawText();
                    int aiWidth = Math.max(1, terminalWidth() - 3);
                    if (!rawText.isEmpty() && !rawText.endsWith("\n")) {
                        currentAIBlock.append("\n", aiWidth);
                    }
                    currentAIBlock.closePendingTable(aiWidth); // 流结束即表格块闭合
                    currentAIBlock.markComplete();
                    pendingFinalize = currentAIBlock;
                    currentAIBlock = null;
                }
                contentDirty = true; // triggers finalize in paintFrame
                inputDirty = true;  // redraw prompt with updated token count
            }
            case RenderEvent.AddUserMessage(var text) -> {
                eraseInputDisplay();
                drawContent();
                streamPrinter.printUserMessage(text);
                MessageBlock block = new MessageBlock(Role.USER);
                int w = Math.max(1, terminalWidth() - 6);
                block.append(text, w);
                block.markComplete();
                blocks.add(block);
                inputDirty = true;
            }
            case RenderEvent.AddSystemMessage(var text) -> {
                eraseInputDisplay();
                drawContent();
                streamPrinter.printSystemMessage(text);
                MessageBlock block = new MessageBlock(Role.SYSTEM);
                int w = Math.max(1, terminalWidth() - 3);
                block.append(text, w);
                block.markComplete();
                blocks.add(block);
                contentDirty = currentAIBlock != null;
                inputDirty = true;
            }
            case RenderEvent.ClearChat() -> {
                blocks.clear();
                currentAIBlock = null;
                pendingFinalize = null;
                streamPrinter.reset();
                tokenCount = 0;
                prevChromeRows = 0;
                chromeRowsBelowCursor = 0;
                promptDetached = false;
                frame.puts(InfoCmp.Capability.clear_screen);
                frame.puts(InfoCmp.Capability.cursor_address, 0, 0);
                inputDirty = true;
            }
            case RenderEvent.WindowResize(int c, int r) -> {
                // On primary screen, already-printed content stays as-is.
                // Only future output uses the new width.
                inputDirty = true;
            }
            case RenderEvent.StatusUpdate(var ml, var mn, var st, int tc) -> {
                inputDirty |= !Objects.equals(modeLabel, ml) || !Objects.equals(modelName, mn)
                    || st != null && !Objects.equals(statusText, st) || tokenCount != tc;
                this.modeLabel = ml;
                this.modelName = mn;
                if (st != null) this.statusText = st;
                this.tokenCount = tc;
            }
            case RenderEvent.PermissionPrompt prompt -> {
                activePermissionPrompt = prompt;
                permissionPromptSelection = prompt.request().selectedIndex();
                inputDirty = true;
            }
            case RenderEvent.PermissionPromptDismiss() -> {
                activePermissionPrompt = null;
                permissionPromptSelection = 0;
                inputDirty = true;
            }
            case RenderEvent.ToolCallRender(var tcid, var tname, var params, var status) -> {
                currentToolName = tname;
                ensureAIBlock();
                String paramsSummary = formatToolParams(tname, params);
                int tw = Math.max(1, terminalWidth() - 3);
                currentAIBlock.appendToolRow(tname, paramsSummary, status, null, true, tw);
                contentDirty = true;
            }
            case RenderEvent.ToolResultRender(var tcid, var summary, boolean ok, int len) -> {
                ensureAIBlock();
                int tw = Math.max(1, terminalWidth() - 3);
                currentAIBlock.appendToolRow(currentToolName, null, "done", summary, ok, tw);
                contentDirty = true;
            }
            case RenderEvent.RefreshInputChrome(var done) -> {
                inputDirty = true;
                if (done != null) frameLatches.add(done);
            }
            case RenderEvent.UpdateInputDraft(var draft, int cursor, var done) -> {
                currentDraft = draft != null ? draft : "";
                currentCursorIndex = Math.max(0, Math.min(cursor, currentDraft.length()));
                inputDirty = true;
                if (done != null) frameLatches.add(done);
            }
            case RenderEvent.CompletionMenu(var entries, int selected, boolean visible) -> {
                boolean changed = visible != completionVisible
                    || selected != completionSelectedIndex
                    || !entries.equals(completionEntries);
                completionEntries = entries;
                completionSelectedIndex = selected;
                completionVisible = visible;
                if (changed) inputDirty = true;
            }
            case RenderEvent.CompletionEntry(var name, var description) -> {
                // Completion entry rendering will be implemented in Task 12
            }
            case RenderEvent.Shutdown() -> { /* handled in run() */ }
        }
    }

    // ===== paintFrame =====

    void paintFrame() {
        paintFrameCount++;
        try {
            if (contentDirty || inputDirty) {
                eraseInputDisplay();
                drawContent();
                drawInputChrome();
                inputDirty = false;
            }
            frame.flush();
            if (activePermissionPrompt != null) {
                activePermissionPrompt.markShown();
            }
        } finally {
            for (var latch : frameLatches) {
                latch.countDown();
            }
            frameLatches.clear();
        }
    }

    private void drawContent() {
        if (!contentDirty) return;
        if (pendingFinalize != null) {
            streamPrinter.finalizeMessage(pendingFinalize);
            pendingFinalize = null;
        }
        if (currentAIBlock != null) {
            streamPrinter.appendIncremental(currentAIBlock);
        }
        contentDirty = false;
    }

    private void drawInputChrome() {
        promptDetached = streamPrinter.hasPartialLine();
        if (promptDetached) {
            frame.print("\r\n");
        }
        // Leave room above the input area for the printer's writable preview.
        int height = terminal.getHeight() > 0 ? terminal.getHeight() : 24;
        int chromeBudget = Math.max(2, height - height / 3 - 1);
        int width = terminalWidth();
        if (activePermissionPrompt != null) {
            drawPermissionPrompt(width, chromeBudget);
            return;
        }
        if (!frame.canRepaintRows()) {
            frame.print(fitChrome(new AttributedString("> " + singleLine(currentDraft)), width));
            prevChromeRows++;
            return;
        }
        boolean boxed = terminal.getWidth() - 1 >= TerminalInputBox.MIN_COLUMNS
            && chromeBudget >= TerminalInputBox.BORDER_ROWS + 2
            && terminal.getStringCapability(InfoCmp.Capability.parm_down_cursor) != null
            && terminal.getStringCapability(InfoCmp.Capability.column_address) != null;
        int borderRows = boxed ? TerminalInputBox.BORDER_ROWS : 0;
        drawCompletionMenu(width, chromeBudget - borderRows - 2);
        String status = TerminalStatusLine.render(terminal, theme, width,
            modelName, modeLabel, statusText, tokenCount);
        if (!status.isEmpty()) {
            writeChromeLine(status);
        }
        int draftBudget = Math.max(1,
            Math.min(chromeBudget - prevChromeRows - borderRows, InputAreaLayout.maxEditRows(height)));
        var draft = boxed
            ? TerminalInputBox.layout(theme, width - 1, draftBudget, currentDraft, currentCursorIndex)
            : TerminalInputBox.layoutPlain(theme, Math.max(1, width - 1), draftBudget, currentDraft, currentCursorIndex);
        drawDraft(draft);
    }

    private void drawDraft(TerminalInputBox.Layout draft) {
        var rows = draft.rows();
        for (int i = 0; i < rows.size() - 1; i++) {
            writeChromeLine(rows.get(i).toAnsi(terminal));
        }
        frame.print(rows.getLast().toAnsi(terminal));
        prevChromeRows++;

        if (frame.canMoveToColumn() && (draft.rowsBelowCursor() == 0 || frame.canMoveDown())) {
            chromeRowsBelowCursor = draft.rowsBelowCursor();
            for (int i = 0; i < chromeRowsBelowCursor; i++) {
                frame.puts(InfoCmp.Capability.cursor_up, 1);
            }
            frame.moveToColumn(draft.cursorColumn());
        }
        frame.puts(InfoCmp.Capability.cursor_visible);
    }

    private void eraseInputDisplay() {
        if (chromeRowsBelowCursor > 0) {
            frame.moveDown(chromeRowsBelowCursor);
        }
        for (int row = 0; row < prevChromeRows; row++) {
            frame.puts(InfoCmp.Capability.carriage_return);
            frame.puts(InfoCmp.Capability.clr_eol);
            if (row < prevChromeRows - 1 || promptDetached) {
                frame.puts(InfoCmp.Capability.cursor_up, 1);
            }
        }
        prevChromeRows = 0;
        chromeRowsBelowCursor = 0;
        promptDetached = false;
    }

    private int terminalWidth() {
        int width = terminal.getWidth();
        return width > 0 ? width : 80;
    }

    private void writeChromeLine(String line) {
        frame.print(line);
        frame.print("\r\n");
        prevChromeRows++;
    }

    // ===== Completion menu =====

    private void drawCompletionMenu(int width, int maxRows) {
        if (!completionVisible || completionEntries.isEmpty()) return;
        int menuHeight = Math.min(Math.min(8, maxRows), completionEntries.size());
        int first = Math.max(0, Math.min(completionSelectedIndex, completionEntries.size() - menuHeight));
        for (int i = first; i < first + menuHeight; i++) {
            var entry = completionEntries.get(i);
            boolean selected = i == completionSelectedIndex;
            String prefix = selected ? "❯ " : "  ";
            String line = prefix + "/" + entry.name() + "  " + entry.description();
            var style = selected ? StyleCatalog.PROMPT : StyleCatalog.ASSISTANT_MESSAGE;
            writeChromeLine(fitChrome(theme.apply(style, line), width));
        }
    }

    // ===== Permission prompt =====

    private void drawPermissionPrompt(int width, int maxRows) {
        HitlRequest request = activePermissionPrompt.request();
        String header = "权限确认 · " + request.toolName();
        String detail = "参数 " + singleLine(request.detail());
        if (maxRows == 2) {
            writeChromeLine(fitChrome(theme.apply(StyleCatalog.SYSTEM_MESSAGE, header + " · " + detail), width));
        } else {
            writeChromeLine(fitChrome(theme.apply(StyleCatalog.SYSTEM_MESSAGE, header), width));
            writeChromeLine(fitChrome(theme.apply(StyleCatalog.ASSISTANT_MESSAGE, detail), width));
            if (maxRows >= 6) {
                writeChromeLine(fitChrome(theme.apply(StyleCatalog.ASSISTANT_MESSAGE,
                    "原因 " + singleLine(request.reason())), width));
            }
        }
        String[] options = {
            "1. 允许本次",
            "2. 在当前对话中允许",
            "3. 拒绝本次"
        };
        int optionCount = Math.min(options.length, maxRows - prevChromeRows);
        int first = Math.min(permissionPromptSelection, options.length - optionCount);
        for (int i = first; i < first + optionCount; i++) {
            String prefix = i == permissionPromptSelection ? "❯ " : "  ";
            var style = i == permissionPromptSelection ? StyleCatalog.PROMPT : StyleCatalog.ASSISTANT_MESSAGE;
            String line = fitChrome(theme.apply(style, prefix + options[i]), width);
            if (i == first + optionCount - 1) {
                frame.print(line);
                prevChromeRows++;
            } else {
                writeChromeLine(line);
            }
        }
    }

    private static String singleLine(String text) {
        return text == null ? "" : text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
    }

    private String fitChrome(AttributedString text, int width) {
        int columns = Math.max(1, width - 1);
        if (text.columnLength() <= columns) {
            return text.toAnsi(terminal);
        }
        return new AttributedStringBuilder()
            .append(text.columnSubSequence(0, columns - 1))
            .append("…", text.styleAt(0))
            .toAnsi(terminal);
    }

    // ===== Block management =====

    private void ensureAIBlock() {
        if (currentAIBlock == null) {
            currentAIBlock = new MessageBlock(Role.ASSISTANT);
            blocks.add(currentAIBlock);
        }
    }

    private String formatToolParams(String toolName, Map<String, Object> params) {
        if (params == null || params.isEmpty()) return "";
        return switch (toolName) {
            case "read_file", "write_file", "edit_file" -> {
                Object path = params.get("path");
                yield path != null ? path.toString() : "";
            }
            case "execute_command" -> {
                Object cmd = params.get("command");
                String s = cmd != null ? cmd.toString() : "";
                yield s.length() > 60 ? s.substring(0, 57) + "..." : s;
            }
            case "search_file", "search_content" -> {
                Object p = params.get("pattern");
                yield p != null ? p.toString() : "";
            }
            default -> "";
        };
    }

    // ===== Test observability (package-visible) =====

    int blockCount() { return blocks.size(); }

    long drawnRowCount() { return streamPrinter.printedLineCount(); }

    long fullDrawCount() { return 0; } // No full draws in native-scroll mode

    int rebuildCount() { return 0; } // Flat cache removed

    void debugRebuildFlatCache() { /* no-op */ }

    int debugTotalLines() {
        int total = 0;
        for (MessageBlock b : blocks) total += b.lineCount();
        return total;
    }

    String debugLineText(int globalIndex) {
        int offset = 0;
        for (MessageBlock b : blocks) {
            List<RenderedLine> lines = b.allLines();
            if (globalIndex < offset + lines.size()) {
                return lines.get(globalIndex - offset).segments().toString();
            }
            offset += lines.size();
        }
        return null;
    }

    // ===== Resize handler =====

    private void registerResizeHandler() {
        Signals.register("WINCH", () -> {
            try {
                renderQueue.put(new RenderEvent.WindowResize(
                    terminal.getWidth(), terminal.getHeight()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }
}
