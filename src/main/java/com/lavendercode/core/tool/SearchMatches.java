package com.lavendercode.core.tool;

import java.util.ArrayList;
import java.util.List;

final class SearchMatches {
    private final int limit;
    private final List<String> preview = new ArrayList<>();
    private int totalCount;

    SearchMatches(int limit) {
        this.limit = limit;
    }

    int remaining() {
        return Math.max(0, limit - preview.size());
    }

    void add(String result) {
        totalCount++;
        if (remaining() > 0) {
            preview.add(result);
        }
    }

    void addFileMatches(List<String> filePreview, int fileMatchCount) {
        preview.addAll(filePreview);
        totalCount += fileMatchCount;
    }

    ToolResult toResult(String unit) {
        String summary = preview.size() + " " + unit;
        String content = preview.isEmpty() ? "" : String.join("\n", preview) + "\n";
        if (totalCount > limit) {
            return ToolResult.success(summary, content, new TruncationInfo(totalCount, preview.size(), 0, limit));
        }
        return ToolResult.success(summary, content);
    }
}
