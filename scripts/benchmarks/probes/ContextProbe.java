import com.lavendercode.core.context.*;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.tool.*;
import java.util.List;
import java.util.Map;

class ContextProbe {
    public static void main(String[] args) {
        var estimator = new TokenEstimator();
        var user = new Message(Role.USER, "x".repeat(360));
        estimator.replaceAnchor(90000, 0, 0, 200);
        estimator.resetAnchor();
        estimator.syncCharCount(List.of(user));
        if (estimator.estimateMessages(List.of(user)) != 103) throw new AssertionError("lost history");
        var calls = List.of(new ToolCall("1", "read_file", Map.of("path", "a".repeat(3500))),
            new ToolCall("2", "read_file", Map.of("path", "b")));
        var history = List.of(user, user, user, user, user, user, Message.assistantWithTools(calls),
            Message.toolResult("1", ToolResult.success("ok", "x".repeat(350))),
            Message.toolResult("2", ToolResult.success("ok", "last")));
        if (estimator.estimateMessages(history) < 1700) throw new AssertionError("tool payload");
        estimator.replaceAnchor(90000, 0, 0, 200);
        if (!new RecentTailSelector(estimator).select(history).equals(history)) throw new AssertionError("tool round");
    }
}
