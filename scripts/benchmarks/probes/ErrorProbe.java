import com.lavendercode.chat.terminal.BatchingToolExecutor;
import com.lavendercode.core.tool.*;
import com.lavendercode.core.permission.PermissionOutcome;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

class ErrorProbe {
    public static void main(String[] args) {
        var batch = new BatchingToolExecutor(5, 5, (ctx, flag) -> PermissionOutcome.allow(), Path.of("").toAbsolutePath());
        ToolRegistry.register(new ReadFileTool() {
            public ToolResult execute(ToolContext ctx, Map<String,Object> params) {
                throw switch (params.get("path").toString()) {
                    case "args" -> new IllegalArgumentException("bad range");
                    case "disk" -> new IllegalStateException("disk full");
                    default -> new ToolTimeoutException("read_file", 5);
                };
            }
        });
        var calls = List.of("args", "disk", "time").stream()
            .map(key -> new ToolCall(key, "read_file", Map.of("path", key))).toList();
        var results = batch.execute(calls, event -> {}, new AtomicBoolean());
        if (!results.stream().map(ToolResult::errorCategory).toList()
                .equals(List.of("INVALID_PARAMETER", "TOOL_ERROR", "TIMEOUT"))
                || !results.get(0).errorDetail().contains("bad range")
                || !results.get(1).errorDetail().contains("disk full")) throw new AssertionError("lost failure cause");
    }
}
