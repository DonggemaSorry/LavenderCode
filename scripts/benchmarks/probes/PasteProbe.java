package com.lavendercode.chat.terminal;

import org.jline.terminal.Terminal;
import org.jline.utils.NonBlockingReader;
import java.lang.reflect.Proxy;

class PasteProbe {
    static TerminalKeyReader reader(String keys) {
        var input = new NonBlockingReader() {
            int index;
            protected int read(long timeout, boolean peek) {
                if (index > keys.length()) throw new AssertionError("read past EOF");
                int value = index == keys.length() ? -1 : keys.charAt(index);
                if (!peek) index++;
                return value;
            }
            public int readBuffered(char[] buf, int off, int len, long timeout) { throw new AssertionError(); }
            public void close() {}
        };
        return new TerminalKeyReader((Terminal) Proxy.newProxyInstance(Terminal.class.getClassLoader(),
            new Class<?>[]{Terminal.class}, (target, method, args) -> input));
    }

    public static void main(String[] args) throws Exception {
        if (!(reader("\033[200~partial").readInput() instanceof TerminalInput.Exit)) throw new AssertionError("EOF");
        if (!reader("\033[200~ok\033[201~").readInput().equals(new TerminalInput.Paste("ok"))) {
            throw new AssertionError("complete paste");
        }
    }
}
