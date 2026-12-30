package com.lavendercode.core.mcp;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.http.HttpRequest;
import java.util.Set;
import java.util.Locale;
import java.util.Map;

public final class McpTransportFactory {
    private static final Set<String> PROCESS_VARIABLES = Set.of(
            "PATH", "HOME", "USER", "LOGNAME", "USERPROFILE", "TEMP", "TMP", "TMPDIR", "SYSTEMROOT",
            "HOMEDRIVE", "HOMEPATH", "WINDIR", "COMSPEC", "PATHEXT", "APPDATA", "LOCALAPPDATA",
            "PROGRAMFILES", "PROGRAMFILES(X86)", "LANG", "LC_ALL", "LC_CTYPE", "JAVA_HOME");

    private McpTransportFactory() {}

    public static McpClientTransport createTransport(McpServerConfig config, McpJsonMapper jsonMapper) {
        return switch (config.type()) {
            case STDIO -> createStdio(config, jsonMapper);
            case HTTP -> createHttp(config, jsonMapper);
        };
    }

    public static McpSyncClient createClient(McpClientTransport transport) {
        return McpClient.sync(transport)
            .requestTimeout(McpConstants.CALL_TIMEOUT)
            .capabilities(McpSchema.ClientCapabilities.builder().build())
            .build();
    }

    private static McpClientTransport createStdio(McpServerConfig config, McpJsonMapper jsonMapper) {
        ServerParameters.Builder builder = ServerParameters.builder(config.command());
        if (!config.args().isEmpty()) {
            builder.args(config.args());
        }
        builder.env(config.env());
        // The SDK merges params into a ProcessBuilder which otherwise inherits the whole parent.
        var transport = new StdioClientTransport(builder.build(), jsonMapper) {
            @Override
            protected ProcessBuilder getProcessBuilder() {
                var process = super.getProcessBuilder();
                process.environment().keySet().removeIf(k -> !PROCESS_VARIABLES.contains(k.toUpperCase(Locale.ROOT)));
                return process;
            }
        };
        // Stderr is untrusted and may contain environment values or terminal control sequences.
        transport.setStdErrorHandler(line -> {});
        return transport;
    }

    private static McpClientTransport createHttp(McpServerConfig config, McpJsonMapper jsonMapper) {
        HttpClientStreamableHttpTransport.Builder builder =
            HttpClientStreamableHttpTransport.builder(config.url()).jsonMapper(jsonMapper);
        if (!config.headers().isEmpty()) {
            builder.customizeRequest(req -> applyHeaders(req, config.headers()));
        }
        return builder.build();
    }

    private static void applyHeaders(HttpRequest.Builder req, Map<String, String> headers) {
        headers.forEach(req::header);
    }
}
