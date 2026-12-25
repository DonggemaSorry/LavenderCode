import com.lavendercode.core.tool.ExecuteCommandTool;
import java.util.Map;

class CommandProbe {
    public static void main(String[] args) {
        String text = "z".repeat(256);
        String command = System.getProperty("os.name").startsWith("Windows")
            ? "(for /L %i in (1,1,1024) do @echo " + text + ") 1>&2 & echo done & exit /b 7"
            : "i=0; while [ $i -lt 1024 ]; do echo " + text + " >&2; i=$((i+1)); done; echo done; exit 7";
        var result = new ExecuteCommandTool(true, 5, 120).execute(Map.of("command", command));
        if (!"COMMAND_FAILED".equals(result.errorCategory()) || !result.summary().contains("exit 7")
                || !result.errorDetail().contains("done") || !result.errorDetail().contains("zzzzz")
                || result.errorDetail().length() > 300) throw new AssertionError("output or process status");
    }
}
