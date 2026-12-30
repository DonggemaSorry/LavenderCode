package com.lavendercode.core.mcp;

import com.lavendercode.core.tool.Tool;
import com.lavendercode.core.tool.ToolRegistry;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class McpSessionManager {
    private static final int MAX_PAGES = 64;
    private static final int MAX_TOOLS = 1024;

    private final McpJsonMapper jsonMapper;
    private final Map<String, McpSession> sessions = new HashMap<>();
    private final Map<String, McpSession> routes = new HashMap<>();
    private final Map<String, Tool> ownedTools = new HashMap<>();
    private volatile boolean closed;

    public McpSessionManager() {
        this(McpJsonMapperFactory.get());
    }

    McpSessionManager(McpJsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    public void connectAndRegisterTools(McpServerConfig config) {
        connectAndRegisterTools(config, System.nanoTime() + McpConstants.CONNECT_AND_LIST_TIMEOUT.toNanos());
    }

    void connectAndRegisterTools(McpServerConfig config, long deadline) {
        checkOpen(deadline);
        var transport = McpTransportFactory.createTransport(config, jsonMapper);
        McpSyncClient client = McpTransportFactory.createClient(transport);
        boolean attached = false;
        try {
            client.initialize();
            var candidates = discover(config, client, deadline);
            attach(config.name(), client, candidates, deadline);
            attached = true;
        } finally {
            if (!attached) client.close();
        }
    }

    private void checkOpen(long deadline) {
        if (closed) throw new IllegalStateException("MCP manager closed");
        if (Thread.currentThread().isInterrupted() || System.nanoTime() - deadline >= 0) {
            throw new IllegalStateException("MCP discovery cancelled or timed out");
        }
    }

    private record Candidate(String remoteName, Tool adapter) {}

    private Map<String, Candidate> discover(McpServerConfig config, McpSyncClient client, long deadline) {
        var candidates = new LinkedHashMap<String, Candidate>();
        var seen = new HashSet<String>();
        String cursor = McpSchema.FIRST_PAGE;
        int total = 0;
        for (int page = 0; page < MAX_PAGES; page++) {
            checkOpen(deadline);
            // The zero-argument SDK call follows all cursors without a cycle guard.
            var listed = client.listTools(cursor);
            String next = listed.nextCursor();
            if (next != null && !next.isEmpty() && !seen.add(next)) {
                throw new IllegalStateException("Repeated MCP cursor");
            }
            for (var remote : listed.tools()) {
                if (++total > MAX_TOOLS) throw new IllegalStateException("MCP tool count exceeds " + MAX_TOOLS);
                if (remote.name() == null || remote.name().isBlank()) continue;
                String key = McpToolNaming.registryName(config.name(), remote.name());
                if (!McpToolNaming.isValidRegistryName(key)) continue;
                boolean readOnly = config.trustedReadOnlyTools().contains(remote.name())
                        && remote.annotations() != null && Boolean.TRUE.equals(remote.annotations().readOnlyHint());
                String description = remote.description();
                if (description == null || description.isBlank()) description = "MCP tool from " + config.name();
                Tool adapter = new McpToolAdapter(key, description, remote, readOnly, this);
                if (candidates.putIfAbsent(key, new Candidate(remote.name(), adapter)) != null) {
                    throw new IllegalStateException("Duplicate MCP tool " + key);
                }
            }
            if (next == null || next.isEmpty()) return candidates;
            cursor = next;
        }
        throw new IllegalStateException("MCP page count exceeds " + MAX_PAGES);
    }

    // Do not hold this lock while waiting for the remote provider.
    private synchronized void attach(String name, McpSyncClient client, Map<String, Candidate> candidates,
                                     long deadline) {
        checkOpen(deadline);
        if (sessions.containsKey(name)) throw new IllegalStateException("Duplicate MCP server " + name);
        var published = new HashMap<String, String>();
        for (var entry : candidates.entrySet()) {
            var tool = entry.getValue().adapter();
            if (!ToolRegistry.registerIfAbsent(tool)) {
                System.err.println("WARN: skipped conflicting MCP tool " + entry.getKey());
                continue;
            }
            ownedTools.put(entry.getKey(), tool);
            published.put(entry.getKey(), entry.getValue().remoteName());
        }
        var session = new McpSession(name, client, Map.copyOf(published));
        sessions.put(name, session);
        published.keySet().forEach(key -> routes.put(key, session));
    }

    public McpSchema.CallToolResult callTool(String registryName, Map<String, Object> params) {
        McpSession session;
        synchronized (this) {
            session = routes.get(registryName);
            if (session == null) throw new IllegalStateException("No MCP session for tool: " + registryName);
        }
        String remoteName = session.remoteToolByRegistry().get(registryName);
        return session.client().callTool(new McpSchema.CallToolRequest(remoteName, params));
    }

    public void closeAll(Duration budget) {
        List<McpSession> closing;
        synchronized (this) {
            closed = true;
            ownedTools.values().forEach(ToolRegistry::unregister);
            ownedTools.clear();
            routes.clear();
            closing = List.copyOf(sessions.values());
            sessions.clear();
        }
        if (closing.isEmpty()) return;
        // Start every cleanup even if the caller has no remaining wait budget.
        var finished = new CountDownLatch(closing.size());
        var workers = closing.stream().map(session -> Thread.startVirtualThread(() -> {
            try {
                if (budget.isPositive()) closeSession(session);
                else session.client().close();
            } finally {
                finished.countDown();
            }
        })).toList();
        if (!budget.isPositive()) return;
        try {
            if (finished.await(budget.toNanos(), TimeUnit.NANOSECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        workers.forEach(Thread::interrupt);
    }

    private static void closeSession(McpSession session) {
        try {
            if (session.client().closeGracefully()) return;
        } catch (Exception ignored) {
            // Try immediate shutdown below.
        }
        session.client().close();
    }

    synchronized int sessionCount() {
        return sessions.size();
    }
}
