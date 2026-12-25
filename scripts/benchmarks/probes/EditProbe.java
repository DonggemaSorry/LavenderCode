import com.lavendercode.core.tool.EditFileTool;
import java.nio.file.*;
import java.util.Map;

class EditProbe {
    public static void main(String[] args) throws Exception {
        Path file = Path.of("example.txt").toAbsolutePath();
        var tool = new EditFileTool();
        Files.writeString(file, "a\r\nb\r\naaa");
        var edit = tool.execute(Map.of("path", file.toString(), "old_string", "a\nb", "new_string", "c\nd"));
        if (!edit.success()) throw new AssertionError("multiline");
        var ambiguous = tool.execute(Map.of("path", file.toString(), "old_string", "aa", "new_string", "y"));
        var missing = tool.execute(Map.of("path", file.toString(), "old_string", "aaa"));
        if (!"MULTIPLE_MATCHES".equals(ambiguous.errorCategory()) || !"INVALID_PARAMETER".equals(missing.errorCategory())
                || !Files.readString(file).equals("c\r\nd\r\naaa")) throw new AssertionError("unsafe replace");
    }
}
