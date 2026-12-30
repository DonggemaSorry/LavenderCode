package com.lavendercode.core.mcp;

import com.lavendercode.core.tool.ToolRegistry;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class McpContractTest {
    private final McpSessionManager sessions = mock(McpSessionManager.class);
    private static final String NAME = "mcp__fixture__lookup";
    private static final Map<String, Object> ITEM = Map.of("type", "array", "minItems", 1,
        "items", Map.of("type", "integer", "minimum", 1));

    private McpToolAdapter adapter(Map<String, Object> property) {
        var schema = new McpSchema.JsonSchema("object", Map.of("ids", property), List.of("ids"), false, null, null);
        var remote = new McpSchema.Tool("lookup", null, "fixture", schema, null, null, null);
        return new McpToolAdapter(NAME, "fixture", remote, false, sessions);
    }

    @AfterEach void cleanup() { ToolRegistry.unregister(NAME); }

    @Test void nestedConstraintsReachTheModelInStableOrder() {
        ToolRegistry.register(adapter(ITEM));
        var exported = ToolRegistry.export().stream().filter(d -> NAME.equals(d.name())).findFirst().orElseThrow();
        assertThat(exported.parameters()).containsEntry("additionalProperties", false)
            .containsEntry("properties", Map.of("ids", ITEM));
    }

    @Test void invalidInputsNeverLeaveTheClientButValidInputsAreDispatchedOnce() {
        var tool = adapter(ITEM);
        for (Map<String, Object> input : List.<Map<String, Object>>of(Map.of(), Map.of("ids", 1),
                Map.of("ids", List.of()), Map.of("ids", List.of(0)), Map.of("ids", List.of("1")),
                Map.of("ids", List.of(1), "extra", "value"))) {
            assertThat(tool.execute(input).errorCategory()).as(input.toString()).isEqualTo("INVALID_PARAMETER");
        }
        verifyNoInteractions(sessions);
        var valid = Map.<String, Object>of("ids", List.of(1, 2));
        when(sessions.callTool(NAME, valid)).thenReturn(new McpSchema.CallToolResult(
                List.of(new McpSchema.TextContent("ok")), false, null, null));
        assertThat(tool.execute(valid).content()).isEqualTo("ok");
        verify(sessions).callTool(NAME, valid);
    }

    @Test void rejectsExternalReferencesWhileRegisteringWithoutFetchingThem() {
        assertThatThrownBy(() -> adapter(Map.of("items", Map.of("$ref", "https://example.invalid/external"))))
            .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(sessions);
    }

    @Test void transportExceptionsDoNotPutCredentialLikeMessagesInTheNextPrompt() {
        var valid = Map.<String, Object>of("ids", List.of(1));
        when(sessions.callTool(NAME, valid)).thenThrow(new IllegalStateException("private-fixture-token"));
        var result = adapter(ITEM).execute(valid);
        assertThat(result.errorCategory()).isEqualTo("MCP_ERROR");
        assertThat(result.toString()).doesNotContain("private-fixture-token");
    }
}
