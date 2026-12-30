package com.lavendercode.core.tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Per run. No call IDs, model prose or wall time in the comparison. */
public final class ToolProgressGuard {
    public enum Stop { NONE, REPEATED_FAILURE, NO_PROGRESS }

    private static final Set<String> READS = Set.of("read_file", "search_file", "search_content");
    private static final int MAX_PERIOD = 3;
    private static final int CYCLES = 3;
    private record Observation(String name, Map<String, Object> parameters, String parseError, ToolResult result) {}
    private final List<List<Observation>> history = new ArrayList<>();
    private List<Observation> previousFailure = List.of();
    private int failures;

    public Stop observe(List<ToolCall> calls, List<ToolResult> results) {
        var batch = new ArrayList<Observation>(calls.size());
        boolean allFailed = !calls.isEmpty();
        boolean onlyQueries = !calls.isEmpty();
        for (int i = 0; i < calls.size(); i++) {
            var call = calls.get(i);
            var result = results.get(i);
            batch.add(new Observation(call.name(), call.parameters(), call.parseError(), result));
            allFailed &= !result.success();
            // Never treat external polling, writes, child tasks or a running command as a duplicate file read.
            onlyQueries &= READS.contains(call.name());
        }
        failures = allFailed ? (batch.equals(previousFailure) ? failures + 1 : 1) : 0;
        previousFailure = allFailed ? batch : List.of();
        if (failures >= 3) return Stop.REPEATED_FAILURE;
        if (!onlyQueries) {
            history.clear();
            return Stop.NONE;
        }
        history.add(batch);
        if (history.size() > MAX_PERIOD * CYCLES) history.removeFirst();
        if (repeats(1, 4) || repeats(2, CYCLES) || repeats(3, CYCLES)) return Stop.NO_PROGRESS;
        return Stop.NONE;
    }

    private boolean repeats(int period, int times) {
        int start = history.size() - period * times;
        if (start < 0) return false;
        for (int i = start + period; i < history.size(); i++) {
            if (!history.get(i).equals(history.get(i - period))) return false;
        }
        return true;
    }
}
