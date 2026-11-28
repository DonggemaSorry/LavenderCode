package com.lavendercode.chat.terminal;

import org.jline.terminal.Terminal;
import org.jline.utils.Curses;
import org.jline.utils.InfoCmp.Capability;

/** Collects cursor commands and text before writing a frame to the terminal. */
final class TerminalFrame {
    private final Terminal terminal;
    private final StringBuilder output = new StringBuilder();

    TerminalFrame(Terminal terminal) {
        this.terminal = terminal;
    }

    void print(String text) {
        output.append(text);
    }

    boolean canRepaintRows() {
        return terminal.getStringCapability(Capability.cursor_up) != null
            && terminal.getStringCapability(Capability.clr_eol) != null;
    }

    boolean canMoveDown() {
        return terminal.getStringCapability(Capability.parm_down_cursor) != null
            || terminal.getStringCapability(Capability.cursor_down) != null;
    }

    void moveDown(int rows) {
        if (terminal.getStringCapability(Capability.parm_down_cursor) != null) {
            puts(Capability.parm_down_cursor, rows);
        } else {
            for (int row = 0; row < rows; row++) {
                puts(Capability.cursor_down);
            }
        }
    }

    boolean canMoveToColumn() {
        return terminal.getStringCapability(Capability.column_address) != null
            || terminal.getStringCapability(Capability.parm_right_cursor) != null
            || terminal.getStringCapability(Capability.cursor_right) != null;
    }

    void moveToColumn(int column) {
        if (terminal.getStringCapability(Capability.column_address) != null) {
            puts(Capability.column_address, column);
        } else {
            puts(Capability.carriage_return);
            if (column > 0 && terminal.getStringCapability(Capability.parm_right_cursor) != null) {
                puts(Capability.parm_right_cursor, column);
            } else {
                for (int i = 0; i < column; i++) {
                    puts(Capability.cursor_right);
                }
            }
        }
    }

    void puts(Capability capability, Object... arguments) {
        String command = terminal.getStringCapability(capability);
        if (command != null) {
            Curses.tputs(output, command, arguments);
        } else if (capability == Capability.carriage_return) {
            output.append('\r');
        }
    }

    void flush() {
        if (!output.isEmpty()) {
            terminal.writer().print(output.toString());
            output.setLength(0);
            terminal.flush();
        }
    }
}
