package com.lavendercode.chat.terminal;

import com.lavendercode.core.command.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class BuiltinCommandRegistrarTest {

    @Test
    void returnsNineteenCommandDefinitions() {
        var defs = BuiltinCommandRegistrar.builtinCommands();
        assertThat(defs).hasSize(19);
    }

    @Test
    void allNamesMatchExpectedSet() {
        var defs = BuiltinCommandRegistrar.builtinCommands();
        var names = defs.stream().map(d -> d.metadata().name()).toList();
        assertThat(names).containsExactlyInAnyOrder(
            "clear", "compact", "continue", "diff", "export-patch", "undo", "do", "exit", "help", "hooks", "memory",
            "permission", "plan", "resume", "review", "session", "status", "worktree", "team"
        );
    }

    @Test
    void exitHasQuitAlias() {
        var defs = BuiltinCommandRegistrar.builtinCommands();
        var exitDef = defs.stream()
            .filter(d -> d.metadata().name().equals("exit"))
            .findFirst().orElseThrow();
        assertThat(exitDef.metadata().aliases()).containsExactly("quit");
    }

    @Test
    void noOtherCommandHasAliases() {
        var defs = BuiltinCommandRegistrar.builtinCommands();
        var withAliases = defs.stream()
            .filter(d -> !d.metadata().aliases().isEmpty())
            .toList();
        assertThat(withAliases).hasSize(1);
        assertThat(withAliases.get(0).metadata().name()).isEqualTo("exit");
    }

    @Test
    void allCommandsAreNotHidden() {
        var defs = BuiltinCommandRegistrar.builtinCommands();
        assertThat(defs).allMatch(d -> !d.metadata().hidden());
    }

    @Test
    void localCommandsAreStatusMemoryPermissionSessionHelpWorktreeTeam() {
        var defs = BuiltinCommandRegistrar.builtinCommands();
        var localNames = defs.stream()
            .filter(d -> d.metadata().kind() == CommandKind.LOCAL)
            .map(d -> d.metadata().name())
            .toList();
        assertThat(localNames).containsExactlyInAnyOrder(
            "help", "hooks", "memory", "permission", "session", "status", "worktree", "team"
        );
    }

    @Test
    void uiCommandsIncludeTaskChangesAndSessionActions() {
        var defs = BuiltinCommandRegistrar.builtinCommands();
        var uiNames = defs.stream()
            .filter(d -> d.metadata().kind() == CommandKind.UI)
            .map(d -> d.metadata().name())
            .toList();
        assertThat(uiNames).containsExactlyInAnyOrder(
            "clear", "compact", "continue", "diff", "export-patch", "undo", "exit", "plan", "resume"
        );
    }

    @Test
    void promptCommandsAreDoReview() {
        var defs = BuiltinCommandRegistrar.builtinCommands();
        var promptNames = defs.stream()
            .filter(d -> d.metadata().kind() == CommandKind.PROMPT)
            .map(d -> d.metadata().name())
            .toList();
        assertThat(promptNames).containsExactlyInAnyOrder("do", "review");
    }

    @Test
    void canConstructRegistryWithoutConflict() {
        var defs = BuiltinCommandRegistrar.builtinCommands();
        var registry = new CommandRegistry(defs);
        assertThat(registry.visibleCommands()).hasSize(19);
    }

    @Test
    void helpTextContainsAllCommands() {
        var defs = BuiltinCommandRegistrar.builtinCommands();
        var registry = new CommandRegistry(defs);
        BuiltinCommandRegistrar.bindRegistry(registry);
        String help = BuiltinCommandRegistrar.formatHelp();
        assertThat(help).contains("/exit", "/clear", "/help", "/compact", "/plan", "/do", "/continue");
        assertThat(help).contains("/memory", "/permission", "/resume", "/review", "/session", "/status");
        assertThat(help).contains("/worktree");
        assertThat(help).contains("/team");
        assertThat(help).contains("/diff", "/export-patch", "/undo");
    }
}
