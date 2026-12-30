package com.lavendercode.core.tool;

public record ToolResult(boolean success, String summary, String content, String errorCategory, String errorDetail, TruncationInfo truncationInfo) {
    public static ToolResult success(String summary, String content) {
        return new ToolResult(true, summary, content, null, null, null);
    }

    public static ToolResult success(String summary, String content, TruncationInfo t) {
        return new ToolResult(true, summary, content, null, null, t);
    }

    public static ToolResult error(String category, String summary, String detail) {
        return new ToolResult(false, summary, null, category, detail, null);
    }

    public static ToolResult cancelled(String toolName) {
        return new ToolResult(false, "已取消·" + toolName, null, "CANCELLED", "用户中断", null);
    }

    public boolean isVerificationFailure(ToolCall call) {
        return !success && "COMMAND_FAILED".equals(errorCategory) && "execute_command".equals(call.name())
                && call.parameters() != null && call.parameters().get("command") instanceof String command
                && VerificationCommand.isVerification(command);
    }

    public boolean requiresReview(ToolCall call) {
        if (success || errorCategory == null) return false;
        if (isVerificationFailure(call)) return false;
        return switch (errorCategory) {
            case "TIMEOUT", "CANCELLED_UNCERTAIN", "TOOL_ERROR", "SUBAGENT_ERROR", "SUBAGENT_LIMIT",
                 "SUBAGENT_TRUNCATED", "SUBAGENT_FILTERED", "SUBAGENT_INCOMPLETE", "MCP_ERROR",
                 "MCP_TOOL_ERROR", "COMMAND_FAILED" -> {
                var tool = ToolRegistry.get(call.name());
                yield tool == null || !tool.isReadOnly();
            }
            default -> false;
        };
    }

    public static boolean requiresReview(java.util.List<ToolCall> calls, java.util.List<ToolResult> results) {
        for (int i = 0; i < calls.size(); i++) {
            if (results.get(i).requiresReview(calls.get(i))) return true;
        }
        return false;
    }
}
