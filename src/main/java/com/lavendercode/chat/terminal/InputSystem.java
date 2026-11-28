package com.lavendercode.chat.terminal;

import com.lavendercode.core.command.CommandRegistry;
import com.lavendercode.core.permission.HitlChoice;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;

import java.io.IOException;
import java.nio.file.Path;
import java.text.BreakIterator;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads keystrokes in raw mode and renders the draft through {@link TerminalRenderer}.
 */
public class InputSystem {

    private static final long RENDER_TIMEOUT_MS = 500;

    private final Terminal terminal;
    private final TerminalKeyReader keyReader;
    private final BlockingQueue<InputEvent> inputQueue;
    private final BlockingQueue<RenderEvent> renderQueue;
    private final HitlCoordinator hitlCoordinator;
    private final NetworkOrchestrator orchestrator;
    private final Path projectSessionsDir;
    private final CompletionMenuController completionMenu;
    private final AtomicBoolean shutdown = new AtomicBoolean(false);

    public InputSystem(Terminal terminal,
                       BlockingQueue<InputEvent> inputQueue,
                       BlockingQueue<RenderEvent> renderQueue,
                       InputAreaLayout inputLayout,
                       HitlCoordinator hitlCoordinator) {
        this(terminal, inputQueue, renderQueue, inputLayout, hitlCoordinator, null, null);
    }

    public InputSystem(Terminal terminal,
                       BlockingQueue<InputEvent> inputQueue,
                       BlockingQueue<RenderEvent> renderQueue,
                       InputAreaLayout inputLayout,
                       HitlCoordinator hitlCoordinator,
                       NetworkOrchestrator orchestrator,
                       Path projectSessionsDir) {
        this.terminal = terminal;
        this.keyReader = new TerminalKeyReader(terminal);
        this.inputQueue = inputQueue;
        this.renderQueue = renderQueue;
        this.hitlCoordinator = hitlCoordinator;
        this.orchestrator = orchestrator;
        this.projectSessionsDir = projectSessionsDir;
        this.completionMenu = null;
    }

    public InputSystem(Terminal terminal,
                       BlockingQueue<InputEvent> inputQueue,
                       BlockingQueue<RenderEvent> renderQueue,
                       InputAreaLayout inputLayout,
                       HitlCoordinator hitlCoordinator,
                       NetworkOrchestrator orchestrator,
                       Path projectSessionsDir,
                       CommandRegistry commandRegistry) {
        this.terminal = terminal;
        this.keyReader = new TerminalKeyReader(terminal);
        this.inputQueue = inputQueue;
        this.renderQueue = renderQueue;
        this.hitlCoordinator = hitlCoordinator;
        this.orchestrator = orchestrator;
        this.projectSessionsDir = projectSessionsDir;
        this.completionMenu = commandRegistry != null
            ? new CompletionMenuController(commandRegistry)
            : null;
    }

    public InputSystem(Terminal terminal,
                       BlockingQueue<InputEvent> inputQueue,
                       BlockingQueue<RenderEvent> renderQueue,
                       InputAreaLayout inputLayout) {
        this(terminal, inputQueue, renderQueue, inputLayout, null);
    }

    public void run() {
        Attributes saved = null;
        try {
            saved = terminal.enterRawMode();
            keyReader.enableBracketedPaste();
            while (!shutdown.get()) {
                String line = readEditedLine();
                if (line == null) {
                    break;
                }
                if (line.isEmpty()) {
                    continue;
                }
                if (line.startsWith("/")) {
                    submitCommand(line.trim());
                } else {
                    inputQueue.offer(new InputEvent.SendMessage(line));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            if (!shutdown.get()) {
                inputQueue.offer(new InputEvent.Shutdown());
            }
        } finally {
            if (!shutdown.get()) {
                keyReader.disableBracketedPaste();
                publishDraftSync("", 0);
                if (saved != null) {
                    terminal.setAttributes(saved);
                }
            }
        }
    }

    private void submitCommand(String command) throws InterruptedException {
        boolean opensPicker = orchestrator != null && projectSessionsDir != null
            && command.split("\\s+", 2)[0].equalsIgnoreCase("/resume");
        CountDownLatch terminalReleased = opensPicker ? new CountDownLatch(1) : null;
        inputQueue.put(new InputEvent.ExecuteCommand(command, terminalReleased));
        if (terminalReleased != null) {
            while (!shutdown.get() && !terminalReleased.await(100, TimeUnit.MILLISECONDS)) {
                // The picker temporarily owns the terminal reader.
            }
        }
    }

    private String readEditedLine() throws IOException {
        StringBuilder buffer = new StringBuilder();
        BreakIterator characters = BreakIterator.getCharacterInstance(Locale.ROOT);
        int cursor = 0;
        publishDraft(buffer.toString(), cursor);

        while (true) {
            if (shutdown.get()) {
                // 关停时序兼容：/exit 后 requestShutdown 已置位，读循环不得继续自旋
                return null;
            }
            TerminalInput input = keyReader.readInput();

            var permissionPrompt = hitlCoordinator != null ? hitlCoordinator.visiblePrompt() : null;
            if (permissionPrompt != null && handleHitlInput(input, permissionPrompt)) {
                continue;
            }

            if (completionMenu != null && completionMenu.isActive()) {
                switch (input) {
                    case TerminalInput.Scroll(var cmd) when "up".equals(cmd) -> {
                        completionMenu.navigateUp();
                        renderQueue.offer(completionMenu.toRenderEvent());
                        publishDraft(buffer.toString(), cursor);
                        continue;
                    }
                    case TerminalInput.Scroll(var cmd) when "down".equals(cmd) -> {
                        completionMenu.navigateDown();
                        renderQueue.offer(completionMenu.toRenderEvent());
                        publishDraft(buffer.toString(), cursor);
                        continue;
                    }
                    case TerminalInput.Submit() -> {
                        var selected = completionMenu.executeSelected();
                        if (selected.isPresent()) {
                            publishDraftSync("", 0);
                            renderQueue.offer(completionMenu.toRenderEvent());
                            return selected.get();
                        }
                        // Zero match: fall through to normal submit
                    }
                    case TerminalInput.Escape() -> {
                        completionMenu.dismiss();
                        renderQueue.offer(completionMenu.toRenderEvent());
                        publishDraft(buffer.toString(), cursor);
                        continue;
                    }
                    default -> { /* fall through to normal handling */ }
                }
            }

            switch (input) {
                case TerminalInput.Special(var key) when key == TerminalInput.SpecialKey.SHIFT_TAB -> {
                    inputQueue.offer(new InputEvent.CyclePermissionMode());
                }
                case TerminalInput.Scroll(var cmd) -> {
                    inputQueue.offer(new InputEvent.ScrollEvent(cmd));
                }
                case TerminalInput.Submit() -> {
                    publishDraftSync("", 0);
                    return buffer.toString();
                }
                case TerminalInput.Newline() -> {
                    buffer.insert(cursor, '\n');
                    cursor++;
                    publishDraft(buffer.toString(), cursor);
                }
                case TerminalInput.Paste(var text) -> {
                    String normalized = normalizeNewlines(text);
                    if (!normalized.isEmpty()) {
                        buffer.insert(cursor, normalized);
                        cursor += normalized.length();
                        publishDraft(buffer.toString(), cursor);
                    }
                }
                case TerminalInput.MoveCursor(var direction) -> {
                    int next = moveCursor(buffer, cursor, direction, characters);
                    if (next != cursor) {
                        cursor = next;
                        publishDraft(buffer.toString(), cursor);
                    }
                    continue;
                }
                case TerminalInput.Delete() -> {
                    if (cursor == buffer.length()) {
                        continue;
                    }
                    buffer.delete(cursor, characterBoundary(buffer, cursor, characters, false));
                    publishDraft(buffer.toString(), cursor);
                }
                case TerminalInput.Ignored() -> {
                    continue;
                }
                case TerminalInput.Exit() -> {
                    publishDraftSync("", 0);
                    shutdown.set(true);
                    inputQueue.offer(new InputEvent.Shutdown());
                    return null;
                }
                case TerminalInput.Escape() -> inputQueue.offer(new InputEvent.CancelAgent());
                case TerminalInput.Character(var code) -> {
                    if (code == 4) {
                        if (buffer.isEmpty()) {
                            publishDraftSync("", 0);
                            shutdown.set(true);
                            inputQueue.offer(new InputEvent.Shutdown());
                            return null;
                        }
                        continue;
                    }
                    if (code == 3) {
                        publishDraftSync("", 0);
                        shutdown.set(true);
                        inputQueue.offer(new InputEvent.Shutdown());
                        return null;
                    }
                    if (code == 127 || code == 8) {
                        if (cursor > 0) {
                            int previous = characterBoundary(buffer, cursor, characters, true);
                            buffer.delete(previous, cursor);
                            cursor = previous;
                            publishDraft(buffer.toString(), cursor);
                        }
                    } else if (code >= 32) {
                        buffer.insert(cursor, (char) code);
                        cursor++;
                        publishDraft(buffer.toString(), cursor);
                    }
                }
                default -> { /* ignore other specials during normal editing */ }
            }

            if (completionMenu != null) {
                boolean wasActive = completionMenu.isActive();
                completionMenu.onInputChanged(buffer.toString());
                // 仅菜单活跃或刚隐藏时才发事件；普通打字不往渲染队列灌空事件
                if (completionMenu.isActive() || wasActive) {
                    renderQueue.offer(completionMenu.toRenderEvent());
                }
            }
        }
    }

    private static int moveCursor(StringBuilder buffer, int cursor, TerminalInput.CursorDirection direction,
                                  BreakIterator characters) {
        return switch (direction) {
            case LEFT -> characterBoundary(buffer, cursor, characters, true);
            case RIGHT -> characterBoundary(buffer, cursor, characters, false);
            case LINE_START -> buffer.lastIndexOf("\n", cursor - 1) + 1;
            case LINE_END -> {
                int newline = buffer.indexOf("\n", cursor);
                yield newline >= 0 ? newline : buffer.length();
            }
        };
    }

    private static int characterBoundary(StringBuilder buffer, int cursor, BreakIterator characters,
                                         boolean backwards) {
        characters.setText(buffer.toString());
        int boundary = backwards ? characters.preceding(cursor) : characters.following(cursor);
        return boundary == BreakIterator.DONE ? cursor : boundary;
    }

    private boolean handleHitlInput(TerminalInput input, RenderEvent.PermissionPrompt prompt) {
        var future = prompt.future();
        switch (input) {
            case TerminalInput.Character(var code) -> {
                if (code == '1') {
                    inputQueue.offer(new InputEvent.HitlChoice(future, HitlChoice.ALLOW_ONCE));
                    return true;
                }
                if (code == '2') {
                    inputQueue.offer(new InputEvent.HitlChoice(future, HitlChoice.ALLOW_SESSION));
                    return true;
                }
                if (code == '3') {
                    inputQueue.offer(new InputEvent.HitlChoice(future, HitlChoice.DENY));
                    return true;
                }
                if (code == 3) {
                    inputQueue.offer(new InputEvent.HitlChoice(future, HitlChoice.DENY));
                    inputQueue.offer(new InputEvent.CancelAgent());
                    return true;
                }
            }
            case TerminalInput.Escape() -> {
                inputQueue.offer(new InputEvent.HitlChoice(future, HitlChoice.DENY));
                inputQueue.offer(new InputEvent.CancelAgent());
                return true;
            }
            case TerminalInput.Submit() -> {
                inputQueue.offer(new InputEvent.HitlChoice(future, choiceForIndex(prompt.request().selectedIndex())));
                return true;
            }
            case TerminalInput.Scroll(var cmd) -> {
                if ("up".equals(cmd)) {
                    hitlCoordinator.navigateSelection(future, -1);
                } else if ("down".equals(cmd)) {
                    hitlCoordinator.navigateSelection(future, 1);
                }
                return true;
            }
            default -> { }
        }
        return false;
    }

    private static HitlChoice choiceForIndex(int index) {
        return switch (index) {
            case 1 -> HitlChoice.ALLOW_SESSION;
            case 2 -> HitlChoice.DENY;
            default -> HitlChoice.ALLOW_ONCE;
        };
    }

    private static String normalizeNewlines(String text) {
        return text.replace("\r\n", "\n").replace("\r", "\n");
    }

    void publishDraftSync(String draft, int cursor) {
        if (shutdown.get()) {
            return;
        }
        var latch = new CountDownLatch(1);
        try {
            renderQueue.put(new RenderEvent.UpdateInputDraft(draft, cursor, latch));
            latch.await(RENDER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 打字路径异步发布草稿：offer 后立即返回，不等待渲染。
     * 渲染线程 drain 机制保证连续 keystroke 只绘制最后一帧（最新值取胜）。
     * Submit/Exit 等清屏路径仍用 publishDraftSync（确保提交前草稿已清屏）。
     */
    void publishDraft(String draft, int cursor) {
        if (shutdown.get()) {
            return;
        }
        renderQueue.offer(new RenderEvent.UpdateInputDraft(draft, cursor));
    }

    public void requestShutdown() {
        shutdown.set(true);
        try {
            terminal.close();
        } catch (IOException e) {
            // Terminal closing during shutdown
        }
    }

}
