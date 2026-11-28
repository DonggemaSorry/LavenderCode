package com.lavendercode.chat.terminal;

/** Maps terminal escape sequences to key codes. */
final class CsiKeyDecoder {

    static final int KEY_PAGE_UP = -1001;
    static final int KEY_PAGE_DOWN = -1002;
    static final int KEY_SCROLL_UP = -1003;
    static final int KEY_SCROLL_DOWN = -1004;
    static final int KEY_HOME = -1005;
    static final int KEY_END = -1006;
    static final int KEY_WHEEL_UP = -1007;
    static final int KEY_WHEEL_DOWN = -1008;
    static final int KEY_SHIFT_TAB = -1009;
    static final int KEY_LEFT = -1010;
    static final int KEY_RIGHT = -1011;
    static final int KEY_DELETE = -1012;
    static final int KEY_BRACKETED_PASTE = -2000;

    private CsiKeyDecoder() {}

    static int decodeCsi(String params, char terminator) {
        return switch (terminator) {
            case 'A' -> KEY_SCROLL_UP;
            case 'B' -> KEY_SCROLL_DOWN;
            case 'C' -> KEY_RIGHT;
            case 'D' -> KEY_LEFT;
            case 'H' -> KEY_HOME;
            case 'F' -> KEY_END;
            case 'Z' -> KEY_SHIFT_TAB;
            case '~' -> switch (params) {
                case "5" -> KEY_PAGE_UP;
                case "6" -> KEY_PAGE_DOWN;
                case "1", "7" -> KEY_HOME;
                case "4", "8" -> KEY_END;
                case "3" -> KEY_DELETE;
                default -> 0;
            };
            default -> 0;
        };
    }

    static int decodeSs3(char code) {
        return switch (code) {
            case 'A' -> KEY_SCROLL_UP;
            case 'B' -> KEY_SCROLL_DOWN;
            case 'C' -> KEY_RIGHT;
            case 'D' -> KEY_LEFT;
            case 'H' -> KEY_HOME;
            case 'F' -> KEY_END;
            default -> 0;
        };
    }

    static int decodeMouse(String params) {
        if (params.isEmpty()) {
            return 0;
        }
        int buttonEnd = params.indexOf(';');
        String buttonPart = buttonEnd >= 0 ? params.substring(0, buttonEnd) : params;
        try {
            int button = Integer.parseInt(buttonPart);
            return switch (button) {
                case 62, 64 -> KEY_WHEEL_UP;
                case 63, 65 -> KEY_WHEEL_DOWN;
                default -> 0;
            };
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** @return scroll command arg for {@link InputEvent.ScrollEvent}, or {@code null} */
    static String toScrollCommand(int key) {
        return switch (key) {
            case KEY_SCROLL_UP, KEY_WHEEL_UP -> "up";
            case KEY_SCROLL_DOWN, KEY_WHEEL_DOWN -> "down";
            case KEY_PAGE_UP -> "page-up";
            case KEY_PAGE_DOWN -> "page-down";
            default -> null;
        };
    }
}
