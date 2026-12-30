package com.lavendercode.core.mcp;

import com.lavendercode.core.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpBoundaryTest {
    @Test
    void childReceivesOnlyExplicitBusinessEnvironment() throws Exception {
        var builder = new ProcessBuilder(McpSessionManagerTest.javaCommand().toString(), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                McpBoundaryTest.class.getName()).redirectErrorStream(true);
        builder.environment().put("LAVENDER_UNRELATED_FIXTURE", "mock-only");
        var p = builder.start();
        try {
            assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.exitValue()).as(output).isZero();
            assertThat(output).contains("unrelated=false,configured=true");
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }

    @Test
    void closedManagerRejectsLateDiscovery() {
        var manager = new McpSessionManager();
        manager.closeAll(McpConstants.SHUTDOWN_BUDGET);
        try {
            assertThatThrownBy(() -> manager.connectAndRegisterTools(config()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("closed");
            assertThat(manager.sessionCount()).isZero();
        } finally {
            manager.closeAll(McpConstants.SHUTDOWN_BUDGET);
            ToolRegistry.clear();
        }
    }

    private static McpServerConfig config() {
        return McpServerConfig.stdio("local", McpSessionManagerTest.javaCommand().toString(),
                List.of("-cp", MockStdioMcpServer.classpath(), MockStdioMcpServer.class.getName(), "environment"),
                Map.of("LAVENDER_CONFIGURED_FIXTURE", "ok"));
    }

    public static void main(String[] args) {
        var manager = new McpSessionManager();
        try {
            manager.connectAndRegisterTools(config());
            System.out.println(ToolRegistry.get("mcp__local__echo").execute(Map.of("message", "test")).content());
        } finally {
            manager.closeAll(McpConstants.SHUTDOWN_BUDGET);
        }
    }
}
