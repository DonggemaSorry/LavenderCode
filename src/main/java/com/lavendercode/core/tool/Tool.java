package com.lavendercode.core.tool;

import java.util.Map;

public interface Tool {
    String name();
    String description();
    ToolParameterSchema parameters();

    /** External providers can supply a richer JSON Schema than the built-in property model. */
    default Map<String, Object> inputSchema() { return parameters().asMap(); }

    ToolResult execute(Map<String, Object> params);

    default ToolResult execute(ToolContext ctx, Map<String, Object> params) {
        return execute(params);
    }

    default boolean isReadOnly() { return false; }
}
