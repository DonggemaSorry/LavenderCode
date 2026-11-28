package com.lavendercode.chat.terminal;

import org.jline.terminal.impl.DumbTerminal;
import org.jline.utils.AttributedString;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class TerminalStatusLineTest {

    @Test
    void showsModelModeActionAndTokensWhenTheyFit() throws IOException {
        assertThat(render(80, "sonnet", "plan", "执行中…", 42))
            .isEqualTo("sonnet · 权限 plan · 执行中… · 42 tok");
    }

    @Test
    void compactLinePreservesPermissionsAndActionWithWideCharacters() throws IOException {
        String status = render(27, "紫色薰衣草模型", "plan", "执行中…", 42);

        assertThat(status).contains("紫…", "权限 plan", "执行中…").doesNotContain("tok");
        assertThat(new AttributedString(status).columnLength()).isLessThan(27);
    }

    @Test
    void displaysReadyWithoutEmptyOrZeroTokenSegments() throws IOException {
        assertThat(render(80, "sonnet", "default", "", 0))
            .isEqualTo("sonnet · 权限 default · 就绪");
    }

    @Test
    void keepsStatusOnOnePhysicalRow() throws IOException {
        String status = render(80, "custom\r\nmodel", "plan", "执行\t中\u2028…", 0);

        assertThat(status).isEqualTo("custom model · 权限 plan · 执行 中 …");
        assertThat(render(1, "custom", "plan", "执行中…", 42)).isEmpty();
    }

    private static String render(int width, String model, String permission, String action, int tokens)
        throws IOException {
        try (var terminal = new DumbTerminal(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream())) {
            return AttributedString.stripAnsi(TerminalStatusLine.render(
                terminal, Theme.dark(), width, model, permission, action, tokens));
        }
    }
}
