package com.lavendercode.chat.terminal;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class InputEventTest {

    @Test
    void shouldCreateSendMessage() {
        var event = new InputEvent.SendMessage("Hello");
        assertThat(event.text()).isEqualTo("Hello");
        assertThat(event).isInstanceOf(InputEvent.class);
    }

    @Test
    void shouldCreateExecuteCommand() {
        var event = new InputEvent.ExecuteCommand("/help");
        assertThat(event.rawInput()).isEqualTo("/help");

        var event2 = new InputEvent.ExecuteCommand("/clear");
        assertThat(event2.rawInput()).isEqualTo("/clear");
    }

    @Test
    void shouldCreateShutdown() {
        assertThat(new InputEvent.Shutdown()).isInstanceOf(InputEvent.class);
    }

    @Test
    void shouldCreateResumeSession() {
        var event = new InputEvent.ResumeSession("20260713-101500-a1b2c3d4");
        assertThat(event.sessionId()).isEqualTo("20260713-101500-a1b2c3d4");
        assertThat(event).isInstanceOf(InputEvent.class);
    }

    @Test
    void shouldSupportPatternMatching() {
        InputEvent send    = new InputEvent.SendMessage("x");
        InputEvent cmd     = new InputEvent.ExecuteCommand("/exit");
        InputEvent shutdown = new InputEvent.Shutdown();
        InputEvent resume = new InputEvent.ResumeSession("sid");
        InputEvent cancel = new InputEvent.CancelAgent();
        InputEvent scroll = new InputEvent.ScrollEvent("up");

        assertThat(describe(send)).isEqualTo("msg:x");
        assertThat(describe(cmd)).isEqualTo("cmd:/exit");
        assertThat(describe(shutdown)).isEqualTo("shutdown");
        assertThat(describe(resume)).isEqualTo("resume:sid");
        assertThat(describe(cancel)).isEqualTo("cancel");
        assertThat(describe(scroll)).isEqualTo("scroll:up");
        assertThat(describe(new InputEvent.TeamUpdate("sid", "report"))).isEqualTo("team:sid");
    }

    private String describe(InputEvent input) {
        return switch (input) {
            case InputEvent.SendMessage(var t) -> "msg:" + t;
            case InputEvent.TeamUpdate update -> "team:" + update.sessionId();
            case InputEvent.ExecuteCommand event -> "cmd:" + event.rawInput();
            case InputEvent.ResumeSession(var sessionId) -> "resume:" + sessionId;
            case InputEvent.CyclePermissionMode __ -> "cycle";
            case InputEvent.HitlChoice(var prompt, var choice) -> "hitl:" + choice;
            case InputEvent.CancelAgent __ -> "cancel";
            case InputEvent.ScrollEvent(var command) -> "scroll:" + command;
            case InputEvent.Shutdown() -> "shutdown";
        };
    }
}
