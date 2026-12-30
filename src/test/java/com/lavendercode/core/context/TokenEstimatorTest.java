package com.lavendercode.core.context;

import com.lavendercode.core.provider.Message;
import com.lavendercode.core.provider.Role;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class TokenEstimatorTest {
    @Test void chineseAndLongCountsDoNotUnderflowTheEstimate() {
        var estimator = new TokenEstimator();
        assertThat(estimator.estimateMessages(List.of(new Message(Role.USER, "用户".repeat(1750)))))
            .isGreaterThanOrEqualTo(3000);
        estimator.replaceAnchor(Integer.MAX_VALUE, 1, 1, 1);
        assertThat(estimator.estimateMessages(List.of(new Message(Role.USER, "more"))))
            .isEqualTo(Integer.MAX_VALUE);
    }

    @Test void resettingAndSyncingNonemptyHistoryDoesNotEraseIt() {
        var estimator = new TokenEstimator();
        var history = List.of(new Message(Role.USER, "x".repeat(360)));
        estimator.replaceAnchor(1000, 100, 0, 20);
        estimator.resetAnchor();
        estimator.syncCharCount(history);
        assertThat(estimator.estimateMessages(history)).isEqualTo(103);
    }

    @Test void toolArgumentsAndToolResultsArePartOfTheEstimate() {
        var call = new com.lavendercode.core.tool.ToolCall("t", "write_file",
            java.util.Map.of("content", "y".repeat(3500)));
        var history = List.of(Message.assistantWithTools(List.of(call)),
            Message.toolResult("t", com.lavendercode.core.tool.ToolResult.success("written", "z".repeat(350))));
        assertThat(new TokenEstimator().estimateMessages(history)).isGreaterThanOrEqualTo(1100);
    }
    @Test
    void replacesAnchorNotAccumulates() {
        TokenEstimator est = new TokenEstimator();
        est.replaceAnchor(1000, 0, 0, 200);
        est.replaceAnchor(500, 100, 0, 50);
        assertThat(est.getAnchorTotal()).isEqualTo(650);
    }

    @Test
    void estimatesDeltaByCharsPerToken() {
        TokenEstimator est = new TokenEstimator();
        est.replaceAnchor(1000, 0, 0, 0);
        est.setAnchoredCharCount(0);
        List<Message> history = List.of(new Message(Role.USER, "1234567890"));
        int estimate = est.estimateMessages(history);
        assertThat(estimate).isEqualTo(1000 + (int) Math.ceil(10 / ContextConstants.ESTIMATE_CHARS_PER_TOKEN));
    }
}
