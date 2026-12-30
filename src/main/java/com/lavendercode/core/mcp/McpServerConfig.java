package com.lavendercode.core.mcp;

import java.util.List;
import java.util.Map;
import java.util.Set;

public record McpServerConfig(
        String name,
        McpServerType type,
        String command,
        List<String> args,
        Map<String, String> env,
        String url,
        Map<String, String> headers,
        Set<String> trustedReadOnlyTools) {

    public McpServerConfig {
        trustedReadOnlyTools = Set.copyOf(trustedReadOnlyTools);
        args = List.copyOf(args);
        env = Map.copyOf(env);
        headers = Map.copyOf(headers);
    }

    public McpServerConfig(String name, McpServerType type, String command, List<String> args,
                           Map<String, String> env, String url, Map<String, String> headers) {
        this(name, type, command, args, env, url, headers, Set.of());
    }

    McpServerConfig withTrustedReadOnlyTools(List<String> names) {
        return new McpServerConfig(name, type, command, args, env, url, headers, Set.copyOf(names));
    }

    public static McpServerConfig stdio(
            String name, String command, List<String> args, Map<String, String> env) {
        return new McpServerConfig(name, McpServerType.STDIO, command, args, env, null, Map.of());
    }

    public static McpServerConfig http(String name, String url, Map<String, String> headers) {
        return new McpServerConfig(name, McpServerType.HTTP, null, List.of(), Map.of(), url, headers);
    }
}
