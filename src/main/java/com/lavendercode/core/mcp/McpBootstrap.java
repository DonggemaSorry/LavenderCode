package com.lavendercode.core.mcp;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class McpBootstrap {
    private static final int MAX_CONNECTIONS = 8;

    private McpBootstrap() {}

    public static void discoverAndRegister(Path projectRoot, McpSessionManager manager) {
        discoverAndRegister(projectRoot, Path.of(System.getProperty("user.home")).resolve(".LavenderCode"), manager);
    }

    public static void discoverAndRegister(Path projectRoot, Path userConfigDir, McpSessionManager manager) {
        discover(McpConfigLoader.load(projectRoot, userConfigDir), manager, McpConstants.CONNECT_AND_LIST_TIMEOUT);
    }

    static void discover(List<McpServerConfig> servers, McpSessionManager manager, Duration budget) {
        if (servers.isEmpty() || Thread.currentThread().isInterrupted() || !budget.isPositive()) return;
        long deadline = System.nanoTime() + budget.toNanos();
        var executor = Executors.newFixedThreadPool(Math.min(MAX_CONNECTIONS, servers.size()),
            Thread.ofVirtual().name("mcp-discovery-", 0).factory());
        try {
            var requests = servers.stream().<Callable<Void>>map(config -> () -> {
                manager.connectAndRegisterTools(config, deadline);
                return null;
            }).toList();
            var futures = executor.invokeAll(requests, deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            for (int i = 0; i < futures.size(); i++) {
                var future = futures.get(i);
                String name = servers.get(i).name();
                if (future.isCancelled()) {
                    System.err.println("WARN: MCP server '" + name + "' exceeded the shared startup timeout");
                    continue;
                }
                try {
                    future.get();
                    System.err.println("INFO: MCP server '" + name + "' connected");
                } catch (ExecutionException error) {
                    // SDK messages can contain response bodies or URLs with credentials.
                    System.err.println("WARN: MCP server '" + name + "' failed ("
                        + error.getCause().getClass().getSimpleName() + ")");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("WARN: MCP discovery interrupted");
        } finally {
            // ExecutorService.close would wait indefinitely for a non-cooperative transport.
            executor.shutdownNow();
        }
    }
}
