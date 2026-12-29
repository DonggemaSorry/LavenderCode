package com.lavendercode.core.config;

import com.lavendercode.chat.terminal.BatchingToolExecutor;
import com.lavendercode.core.permission.PermissionOutcome;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolRegistry;
import com.lavendercode.core.tool.WriteFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;

class OptionDefaultsTest {
    @TempDir Path root;

    private Options load(String options) throws Exception {
        var yaml = root.resolve("options.yaml");
        Files.writeString(yaml, """
            providers:
              - protocol: openai
                model: demo
                api_key: placeholder
            """ + options);
        return ConfigLoader.load(yaml).options();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "options: {}", "options:\n  tool_system_enabled: true",
        "options:\n  max_tokens: 4096", "options:\n  file_operation_timeout_seconds: null"})
    void omittedFieldsUseTheSameDefaultsAsAnAbsentBlock(String options) throws Exception {
        assertThat(load(options)).isEqualTo(new Options());
    }

    @Test
    void keepsExplicitSettingsWhenFillingGaps() throws Exception {
        var options = load("""
            options:
              max_tokens: 72
              system_prompt: test
              command_timeout_seconds: 9
              tool_system_enabled: false
              enable_sub_agent_background: false
              fork_teammate: true
            """);
        assertThat(options).isEqualTo(new Options(72, "test", false, false, 9, 30,
            2000, 30000, 200, false, false, true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"max_tokens", "file_operation_timeout_seconds", "command_timeout_seconds",
        "read_file_max_lines", "command_output_max_chars", "search_max_results"})
    void invalidLimitsIdentifyTheField(String key) {
        for (int value : List.of(0, -1)) {
            assertThatThrownBy(() -> load("options:\n  " + key + ": " + value))
                .isInstanceOf(ConfigException.class).hasMessageContaining(key);
        }
    }

    @Test
    void partialBlockStillAllowsARealFileWrite() throws Exception {
        var options = load("options:\n  tool_system_enabled: true");
        var batch = new BatchingToolExecutor(options.fileOperationTimeoutSeconds(),
            options.commandTimeoutSeconds(), (ctx, cancel) -> PermissionOutcome.allow(), root);
        ToolRegistry.clear();
        try {
            ToolRegistry.register(new WriteFileTool());
            var call = new ToolCall("1", "write_file", Map.of("path", "test.txt", "content", "ok"));
            var result = batch.execute(List.of(call), e -> {}, new AtomicBoolean()).getFirst();
            assertThat(result.success()).as(result.toString()).isTrue();
            assertThat(Files.readString(root.resolve("test.txt"))).isEqualTo("ok");
        } finally {
            ToolRegistry.clear();
        }
    }
}
