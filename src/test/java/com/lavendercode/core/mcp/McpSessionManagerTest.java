package com.lavendercode.core.mcp;

import com.lavendercode.core.tool.Tool;
import com.lavendercode.core.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.assertThat;

class McpSessionManagerTest {
    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        ToolRegistry.clear();
    }

    @AfterEach
    void tearDown() {
        ToolRegistry.clear();
    }

    @Test
    void connectsToMockStdioServerAndRegistersTool() throws Exception {
        McpServerConfig config = mockServerConfig(false);
        McpSessionManager manager = new McpSessionManager();
        try {
            manager.connectAndRegisterTools(config);
            assertThat(ToolRegistry.has("mcp__mock__echo")).isTrue();
            Tool tool = ToolRegistry.get("mcp__mock__echo");
            assertThat(tool).isNotNull();
            assertThat(tool.execute(java.util.Map.of("message", "hi")).content()).isEqualTo("echo:hi");
        } finally {
            manager.closeAll(McpConstants.SHUTDOWN_BUDGET);
        }
    }

    @Test
    void readOnlyHintAloneCannotBypassApprovalOrWriteBarrier() throws Exception {
        McpServerConfig config = mockServerConfig(true);
        McpSessionManager manager = new McpSessionManager();
        try {
            manager.connectAndRegisterTools(config);
            Tool tool = ToolRegistry.get("mcp__mock__echo");
            assertThat(tool).isNotNull();
            assertThat(tool.isReadOnly()).isFalse();
            assertThat(ToolRegistry.exportReadOnly()).extracting(def -> def.name())
                    .doesNotContain("mcp__mock__echo");
        } finally {
            manager.closeAll(McpConstants.SHUTDOWN_BUDGET);
        }
    }

    @Test
    void closingSessionRemovesOnlyItsOwnExposedTools() throws Exception {
        var manager = new McpSessionManager();
        try {
            manager.connectAndRegisterTools(mockServerConfig(false));
            assertThat(ToolRegistry.has("mcp__mock__echo")).isTrue();
        } finally {
            manager.closeAll(McpConstants.SHUTDOWN_BUDGET);
        }
        assertThat(ToolRegistry.has("mcp__mock__echo")).isFalse();
    }

    @Test
    void discoversAllPagesBeforePublishing() throws Exception {
        var manager = new McpSessionManager();
        try {
            manager.connectAndRegisterTools(configWithOption("paged"));
            assertThat(ToolRegistry.has("mcp__mock__echo")).isTrue();
            assertThat(ToolRegistry.has("mcp__mock__second")).isTrue();
        } finally {
            manager.closeAll(McpConstants.SHUTDOWN_BUDGET);
        }
    }

    @Test
    void repeatedCursorFailsWithoutLeavingPartialTools() throws Exception {
        var manager = new McpSessionManager();
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    manager.connectAndRegisterTools(configWithOption("repeated")))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("cursor");
            assertThat(manager.sessionCount()).isZero();
            assertThat(ToolRegistry.has("mcp__mock__echo")).isFalse();
        } finally {
            manager.closeAll(McpConstants.SHUTDOWN_BUDGET);
        }
    }

    @Test
    void doesNotReplaceAnotherOwnersBinding() throws Exception {
        var first = new McpSessionManager();
        var other = new McpSessionManager();
        try {
            first.connectAndRegisterTools(mockServerConfig(false));
            var owner = ToolRegistry.get("mcp__mock__echo");
            other.connectAndRegisterTools(mockServerConfig(false));
            other.closeAll(McpConstants.SHUTDOWN_BUDGET);
            assertThat(ToolRegistry.get("mcp__mock__echo")).isSameAs(owner);
            assertThat(owner.execute(java.util.Map.of("message", "mine")).content()).isEqualTo("echo:mine");
        } finally {
            first.closeAll(McpConstants.SHUTDOWN_BUDGET);
            other.closeAll(McpConstants.SHUTDOWN_BUDGET);
        }
    }

    private McpServerConfig configWithOption(String mode) throws Exception {
        var config = mockServerConfig(false);
        var args = new java.util.ArrayList<>(config.args());
        args.add(mode);
        return McpServerConfig.stdio("mock", config.command(), args, config.env());
    }

    private McpServerConfig mockServerConfig(boolean readOnly) throws Exception {
        Path javaBin = javaCommand();
        String classpath = MockStdioMcpServer.classpath();
        java.util.List<String> args = new java.util.ArrayList<>();
        args.add("-cp");
        args.add(classpath);
        args.add("com.lavendercode.core.mcp.MockStdioMcpServer");
        if (readOnly) {
            args.add("readonly");
        }
        return McpServerConfig.stdio("mock", javaBin.toString(), args, java.util.Map.of());
    }

    static Path javaCommand() {
        String name = System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", name);
    }
}
