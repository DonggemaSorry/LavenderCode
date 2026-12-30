package com.lavendercode.core.context;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ContextWindowDefaultsTest {
    @Test
    void anthropicDefaultIs200k() {
        assertThat(ContextWindowDefaults.resolve("anthropic", null)).isEqualTo(200_000);
    }

    @Test
    void openaiDefaultIs128k() {
        assertThat(ContextWindowDefaults.resolve("openai", null)).isEqualTo(128_000);
    }

    @Test
    void configuredOverridesDefault() {
        assertThat(ContextWindowDefaults.resolve("anthropic", 100_000)).isEqualTo(100_000);
    }

    @Test
    void autoTriggerThreshold() {
        int window = 100_000;
        int threshold = ContextWindowDefaults.autoCompactThreshold(window);
        assertThat(threshold).isEqualTo(67_000);
    }

    @Test void smallWindowsUseProportionalMarginsAndLargerOutputsStillGetSpace() {
        assertThat(ContextWindowDefaults.autoCompactThreshold(8192)).isBetween(4000, 5000);
        assertThat(ContextWindowDefaults.autoCompactThreshold(8192, 4096)).isBetween(2400, 3000);
        assertThat(ContextWindowDefaults.manualSummaryInputLimit(8192)).isBetween(5000, 5700);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ContextWindowDefaults.resolve("openai", -1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
