package com.lavendercode.core.prompt;

/** Escape untrusted fields before inserting them in a reminder. Permission checks remain authoritative. */
public final class ReminderText {
    private ReminderText() {}

    public static String field(String text, int maxChars) {
        if (text == null) return "";
        int end = Math.min(text.length(), maxChars);
        if (end < text.length() && end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        StringBuilder out = new StringBuilder(end);
        for (int i = 0; i < end; i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&apos;");
                case '\n', '\t' -> out.append(c);
                default -> out.append(Character.isISOControl(c) || Character.getType(c) == Character.FORMAT ? ' ' : c);
            }
        }
        if (end < text.length()) out.append("…[truncated]");
        return out.toString();
    }
}
