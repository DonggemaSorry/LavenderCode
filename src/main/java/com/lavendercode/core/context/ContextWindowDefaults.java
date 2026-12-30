package com.lavendercode.core.context;

public final class ContextWindowDefaults {
    private ContextWindowDefaults() {}

    public static int resolve(String protocol, Integer configured) {
        if (configured != null) {
            if (configured <= 0) throw new IllegalArgumentException("context_window 必须是正整数");
            return configured;
        }
        return switch (protocol.toLowerCase()) {
            case "anthropic" -> 200_000;
            case "openai" -> 128_000;
            default -> 128_000;
        };
    }

    public static int autoCompactThreshold(int contextWindow) {
        return autoCompactThreshold(contextWindow, 0);
    }

    static int autoCompactThreshold(int contextWindow, int maxOutput) {
        int reserve = Math.max(maxOutput, Math.min(contextWindow / 4, ContextConstants.SUMMARY_OUTPUT_RESERVE));
        int margin = Math.min(contextWindow / 6, ContextConstants.AUTO_SAFETY_MARGIN);
        return Math.max(1, contextWindow - reserve - margin);
    }

    public static int manualSummaryInputLimit(int contextWindow) {
        return manualSummaryInputLimit(contextWindow, 0);
    }

    static int manualSummaryInputLimit(int contextWindow, int maxOutput) {
        int reserve = Math.max(maxOutput, Math.min(contextWindow / 4, ContextConstants.SUMMARY_OUTPUT_RESERVE));
        int margin = Math.min(contextWindow / 12, ContextConstants.MANUAL_SAFETY_MARGIN);
        return Math.max(1, contextWindow - reserve - margin);
    }
}
