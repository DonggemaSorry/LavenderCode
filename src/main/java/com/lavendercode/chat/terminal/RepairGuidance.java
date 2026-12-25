package com.lavendercode.chat.terminal;

import com.lavendercode.core.provider.Message;
import com.lavendercode.core.provider.Role;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Transient progress hints. Never change the recorded tool replies or execute extra calls. */
final class RepairGuidance {
    private static final Set<String> READS = Set.of("read_file", "search_file", "search_content");
    private record Observation(String name, Map<String, Object> parameters, ToolResult result) {}

    private List<Observation> lastReads = List.of();
    private boolean wrote;
    private boolean repeated;
    private boolean editMiss;
    private boolean denied;

    void observe(List<ToolCall> calls, List<ToolResult> results) {
        List<Observation> reads = new ArrayList<>();
        editMiss = false;
        denied = false;
        for (int i = 0; i < calls.size(); i++) {
            ToolCall call = calls.get(i);
            ToolResult result = results.get(i);
            if (result.success() && READS.contains(call.name())) {
                reads.add(new Observation(call.name(), call.parameters(), result));
            } else if (result.success() && ("edit_file".equals(call.name()) || "write_file".equals(call.name()))) {
                wrote = true;
            }
            denied |= "PERMISSION_DENIED".equals(result.errorCategory());
            editMiss |= "NO_MATCH".equals(result.errorCategory()) || "MULTIPLE_MATCHES".equals(result.errorCategory());
        }
        if (reads.size() != calls.size()) reads.clear();
        repeated = !reads.isEmpty() && reads.equals(lastReads);
        lastReads = reads;
    }

    List<Message> forRequest(List<Message> history, int roundsLeft) {
        var hints = new ArrayList<String>();
        if (repeated) hints.add("连续重复读取且结果未变。请使用已有信息推进任务，避免再次发起相同查询。");
        if (denied) hints.add("请遵守已授权的文件和工具范围。不要重试被拒操作或猜测其他路径，缺少信息时说明限制。");
        if (editMiss) hints.add("请核对原文，去掉读取结果的行号和冒号，保留缩进，选择唯一的短片段再编辑。");
        if (roundsLeft == 2) hints.add("还剩两轮。优先完成必要的修改或验证，预留一轮汇报结果。");
        if (roundsLeft == 1) hints.add("这是最后一轮。请直接报告完成情况、未验证项和阻塞，不再请求工具。");
        if (hints.isEmpty()) return history;
        if (wrote) hints.add("已写入文件。请勿重复提交相同改动，也不要声称未执行的测试已通过。");
        var request = new ArrayList<>(history);
        request.add(new Message(Role.USER, "<system-reminder>" + String.join(" ", hints) + "</system-reminder>"));
        return request;
    }
}
