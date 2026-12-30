package com.lavendercode.core.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Minimal stdio MCP server for tests. Uses newline-delimited JSON-RPC (SDK 1.0 stdio transport).
 */
public final class MockStdioMcpServer {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MockStdioMcpServer() {}

    // Only load the test server and Jackson in the subprocess, independent of the test runner.
    static String classpath() {
        return Stream.of(MockStdioMcpServer.class, ObjectMapper.class,
                com.fasterxml.jackson.core.JsonFactory.class, com.fasterxml.jackson.annotation.JsonProperty.class)
            .map(type -> type.getProtectionDomain().getCodeSource().getLocation())
            .map(location -> Path.of(java.net.URI.create(location.toExternalForm())).toString())
            .distinct()
            .collect(Collectors.joining(File.pathSeparator));
    }

    public static void main(String[] args) throws Exception {
        boolean readOnly = args.length > 0 && "readonly".equals(args[0]);
        run(readOnly, args.length > 0 ? args[0] : "");
    }

    static void run(boolean readOnly, String mode) throws IOException {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                BufferedWriter out =
                        new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8))) {
            String line;
            int pages = 0;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode request = MAPPER.readTree(line);
                // Keep the fixture finite even when running a client that follows repeated cursors.
                if (request.path("method").asText().equals("tools/list") && ++pages > 4) mode = "stop";
                JsonNode response = respond(request, readOnly, mode);
                if (response != null) {
                    out.write(MAPPER.writeValueAsString(response));
                    out.newLine();
                    out.flush();
                }
            }
        }
    }

    static JsonNode respond(JsonNode request, boolean readOnly, String mode) {
        if (!request.has("id") || request.get("id").isNull()) {
            return null;
        }
        String method = request.path("method").asText();
        ObjectNode response = MAPPER.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", request.get("id"));
        ObjectNode result = MAPPER.createObjectNode();
        switch (method) {
            case "initialize" -> {
                ObjectNode serverInfo = MAPPER.createObjectNode();
                serverInfo.put("name", "mock");
                serverInfo.put("version", "1.0");
                result.set("serverInfo", serverInfo);
                result.put("protocolVersion", "2024-11-05");
                ObjectNode capabilities = MAPPER.createObjectNode();
                capabilities.set("tools", MAPPER.createObjectNode());
                result.set("capabilities", capabilities);
            }
            case "tools/list" -> {
                ArrayNode tools = MAPPER.createArrayNode();
                ObjectNode tool = MAPPER.createObjectNode();
                boolean next = !request.path("params").path("cursor").asText("").isEmpty();
                tool.put("name", next ? "second" : "echo");
                if (mode.equals("repeated") || (mode.equals("paged") && !next)) {
                    result.put("nextCursor", "next");
                }
                tool.put("description", "Echo tool");
                ObjectNode inputSchema = MAPPER.createObjectNode();
                inputSchema.put("type", "object");
                ObjectNode properties = MAPPER.createObjectNode();
                ObjectNode message = MAPPER.createObjectNode();
                message.put("type", "string");
                properties.set("message", message);
                inputSchema.set("properties", properties);
                tool.set("inputSchema", inputSchema);
                if (readOnly) {
                    ObjectNode annotations = MAPPER.createObjectNode();
                    annotations.put("readOnlyHint", true);
                    tool.set("annotations", annotations);
                }
                tools.add(tool);
                result.set("tools", tools);
            }
            case "tools/call" -> {
                String message = request.path("params").path("arguments").path("message").asText("ok");
                ArrayNode content = MAPPER.createArrayNode();
                ObjectNode text = MAPPER.createObjectNode();
                text.put("type", "text");
                if (mode.equals("environment")) {
                    text.put("text", "unrelated=" + (System.getenv("LAVENDER_UNRELATED_FIXTURE") != null)
                            + ",configured=" + "ok".equals(System.getenv("LAVENDER_CONFIGURED_FIXTURE")));
                } else {
                    text.put("text", "echo:" + message);
                }
                content.add(text);
                result.set("content", content);
                result.put("isError", false);
            }
            default -> {
                ObjectNode error = MAPPER.createObjectNode();
                error.put("code", -32601);
                error.put("message", "Method not found: " + method);
                response.set("error", error);
                return response;
            }
        }
        response.set("result", result);
        return response;
    }
}
