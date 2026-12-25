import com.lavendercode.core.permission.ToolMetadata;
import com.lavendercode.core.tool.*;
import java.nio.file.Path;
import java.util.Map;

class MetadataProbe {
    static boolean rejected(ToolCall call) {
        return ToolMetadata.from(call, Path.of("").toAbsolutePath()).parseFailed();
    }

    public static void main(String[] args) {
        var list = new ToolCall("a", "TaskList", Map.of());
        if (!rejected(list)) throw new AssertionError("unregistered");
        ToolRegistry.register(new TaskListTool(null));
        if (rejected(list)) throw new AssertionError("registered listing");
        if (!rejected(list.withParseError("malformed"))
                || !rejected(new ToolCall("b", "TaskList", Map.of("extra", "x")))
                || !rejected(new ToolCall("c", "NotATool", Map.of()))
                || rejected(new ToolCall("d", "read_file", Map.of("path", "a")))) {
            throw new AssertionError("invalid input contract");
        }
    }
}
