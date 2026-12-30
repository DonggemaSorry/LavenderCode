package com.lavendercode.core.mcp;

import com.lavendercode.core.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;

class McpBootstrapTest {
    @TempDir
    Path projectRoot;

    @TempDir
    Path userConfigDir;

    @BeforeEach
    void setUp() {
        ToolRegistry.clear();
    }

    @AfterEach
    void tearDown() {
        ToolRegistry.clear();
    }

    @Test
    void registersToolsFromConfiguredMockServer() throws Exception {
        writeMockConfig("mock");
        McpSessionManager manager = new McpSessionManager();
        try {
            McpBootstrap.discoverAndRegister(projectRoot, userConfigDir, manager);
            assertThat(ToolRegistry.has("mcp__mock__echo")).isTrue();
        } finally {
            manager.closeAll(McpConstants.SHUTDOWN_BUDGET);
        }
    }

    @Test
    void skipsBrokenServerWithoutBlockingGoodServer() throws Exception {
        Files.createDirectories(userConfigDir);
        String javaBin = yamlPath(McpSessionManagerTest.javaCommand());
        String classpath = yamlPath(MockStdioMcpServer.classpath());
        Files.writeString(
            userConfigDir.resolve("config.yaml"),
            """
            mcp_servers:
              bad:
                type: stdio
                command: definitely-not-a-real-command-xyz
              good:
                type: stdio
                command: "%s"
                args:
                  - "-cp"
                  - "%s"
                  - "com.lavendercode.core.mcp.MockStdioMcpServer"
            """
                .formatted(javaBin, classpath));
        McpSessionManager manager = new McpSessionManager();
        try {
            McpBootstrap.discoverAndRegister(projectRoot, userConfigDir, manager);
            assertThat(ToolRegistry.has("mcp__good__echo")).isTrue();
        } finally {
            manager.closeAll(McpConstants.SHUTDOWN_BUDGET);
        }
    }

    @Test
    void requiresBothLocalToolNameAndRemoteReadOnlyHint() throws Exception {
        writeMockConfig("safe");
        var path = userConfigDir.resolve("config.yaml");
        var original = Files.readString(path);
        for (boolean hint : new boolean[]{false, true}) {
            var manager = new McpSessionManager();
            try {
                Files.writeString(path, original.replace("    type:", "    trusted_read_only_tools: [echo]\n    type:")
                        + (hint ? "      - readonly\n" : ""));
                McpBootstrap.discoverAndRegister(projectRoot, userConfigDir, manager);
                assertThat(ToolRegistry.get("mcp__safe__echo").isReadOnly()).isEqualTo(hint);
            } finally {
                manager.closeAll(McpConstants.SHUTDOWN_BUDGET);
            }
        }
    }

    @Test void oneDeadlineIsSharedByEveryServerAndFailureMessagesStayPrivate() throws Exception {
        var manager = mock(McpSessionManager.class);
        Files.writeString(userConfigDir.resolve("config.yaml"), """
            mcp_servers:
              first:
                type: stdio
                command: fixture
              second:
                type: stdio
                command: fixture
            """);
        var deadlines = new java.util.concurrent.ConcurrentLinkedQueue<Long>();
        doAnswer(invocation -> {
            if (invocation.getArguments().length == 2) deadlines.add(invocation.getArgument(1));
            throw new IllegalStateException("sensitive-example-url");
        }).when(manager).connectAndRegisterTools(any(), anyLong());
        doThrow(new IllegalStateException("sensitive-example-url")).when(manager).connectAndRegisterTools(any());
        var stream = new java.io.ByteArrayOutputStream();
        var original = System.err;
        try {
            System.setErr(new java.io.PrintStream(stream));
            McpBootstrap.discoverAndRegister(projectRoot, userConfigDir, manager);
        } finally {
            System.setErr(original);
        }
        assertThat(stream.toString()).contains("first", "second").doesNotContain("sensitive-example-url");
        assertThat(deadlines).hasSize(2);
        assertThat(deadlines.stream().distinct().count()).isOne();
    }

    @Test void ignoredInterruptCannotHoldStartupOrExhaustWorkers() throws Exception {
        var manager = mock(McpSessionManager.class);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var count = new AtomicInteger();
        doAnswer(invocation -> {
            count.incrementAndGet();
            entered.countDown();
            // Model a transport that ignores cancellation until the host releases it.
            while (true) {
                try { if (release.await(3, TimeUnit.SECONDS)) break; }
                catch (InterruptedException ignored) { }
            }
            return null;
        }).when(manager).connectAndRegisterTools(any(), anyLong());
        var cfg = McpServerConfig.stdio("fixture", "unused", List.of(), Map.of());
        var discovery = Thread.startVirtualThread(() -> McpBootstrap.discover(
            java.util.Collections.nCopies(32, cfg), manager, Duration.ofMillis(600)));
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(discovery.join(Duration.ofSeconds(2))).isTrue();
            assertThat(count.get()).isBetween(1, 8);
        } finally {
            release.countDown();
            discovery.join(1500);
        }
    }

    @Test void alreadyInterruptedDiscoveryDoesNotLaunchAnyServers() {
        var manager = mock(McpSessionManager.class);
        var cfg = McpServerConfig.stdio("fixture", "unused", List.of(), Map.of());
        Thread.currentThread().interrupt();
        try {
            McpBootstrap.discover(List.of(cfg), manager, Duration.ofSeconds(1));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        verifyNoInteractions(manager);
    }

    private void writeMockConfig(String serverName) throws Exception {
        Files.createDirectories(userConfigDir);
        String javaBin = yamlPath(McpSessionManagerTest.javaCommand());
        String classpath = yamlPath(MockStdioMcpServer.classpath());
        Files.writeString(
            userConfigDir.resolve("config.yaml"),
            """
            mcp_servers:
              %s:
                type: stdio
                command: "%s"
                args:
                  - "-cp"
                  - "%s"
                  - "com.lavendercode.core.mcp.MockStdioMcpServer"
            """
                .formatted(serverName, javaBin, classpath));
    }

    private static String yamlPath(Path path) {
        return path.toString().replace("\\", "/");
    }

    private static String yamlPath(String path) {
        return path.replace("\\", "/");
    }
}
